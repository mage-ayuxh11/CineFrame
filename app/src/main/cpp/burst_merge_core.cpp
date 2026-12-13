#include "burst_merge_core.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <thread>
#include <vector>

namespace cineframe {
namespace {

constexpr int32_t kTileSize = 32;
constexpr int32_t kTileStep = 16;  // 50% overlap -> exact raised-cosine partition of unity
constexpr double kPi = 3.14159265358979323846;

struct PyramidLevel {
    int32_t width = 0;
    int32_t height = 0;
    const uint8_t* ptr = nullptr;
    std::vector<uint8_t> storage;
};

struct FlowField {
    int32_t cols = 0;
    int32_t rows = 0;
    std::vector<int16_t> dx;
    std::vector<int16_t> dy;
};

inline uint8_t clampU8(int32_t v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

inline int32_t clampI32(int32_t v, int32_t lo, int32_t hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float clampF(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

template <typename Fn>
void parallelForRows(int32_t startRow, int32_t endRow, int32_t maxThreads, Fn&& fn) {
    const int32_t total = endRow - startRow;
    if (total <= 0) return;
    const int32_t hw = static_cast<int32_t>(std::thread::hardware_concurrency());
    const int32_t threads = clampI32(std::min(maxThreads, hw > 0 ? hw : 4), 1, total);
    if (threads <= 1 || total < 16) {
        fn(startRow, endRow);
        return;
    }
    std::vector<std::thread> workers;
    workers.reserve(threads - 1);
    for (int32_t t = 0; t < threads - 1; ++t) {
        const int32_t r0 = startRow + (total * t) / threads;
        const int32_t r1 = startRow + (total * (t + 1)) / threads;
        workers.emplace_back([r0, r1, &fn]() { fn(r0, r1); });
    }
    const int32_t r0 = startRow + (total * (threads - 1)) / threads;
    fn(r0, endRow);
    for (auto& w : workers) {
        w.join();
    }
}

double computeCenterLaplacianVariance(const YuvFrameView& frame) {
    const int32_t w = frame.width;
    const int32_t h = frame.height;
    if (!frame.y || w < 8 || h < 8) return 0.0;

    const int32_t xStart = std::max(1, w / 4);
    const int32_t xEnd = std::min(w - 1, (3 * w) / 4);
    const int32_t yStart = std::max(1, h / 4);
    const int32_t yEnd = std::min(h - 1, (3 * h) / 4);

    double sum = 0.0;
    double sumSq = 0.0;
    int64_t count = 0;

    for (int32_t y = yStart; y < yEnd; y += 2) {
        const uint8_t* row = frame.y + static_cast<size_t>(y) * w;
        const uint8_t* rowUp = row - w;
        const uint8_t* rowDn = row + w;
        for (int32_t x = xStart; x < xEnd; x += 2) {
            const int32_t c = row[x];
            const int32_t lap = 4 * c - rowUp[x] - rowDn[x] - row[x - 1] - row[x + 1];
            sum += static_cast<double>(lap);
            sumSq += static_cast<double>(lap) * static_cast<double>(lap);
            ++count;
        }
    }
    if (count == 0) return 0.0;
    const double mean = sum / static_cast<double>(count);
    return (sumSq / static_cast<double>(count)) - mean * mean;
}

void downsampleBox2x(const uint8_t* src, int32_t sw, int32_t sh,
                     std::vector<uint8_t>& dst, int32_t& dw, int32_t& dh) {
    dw = std::max(1, sw / 2);
    dh = std::max(1, sh / 2);
    dst.resize(static_cast<size_t>(dw) * dh);
    for (int32_t y = 0; y < dh; ++y) {
        const int32_t sy = std::min(sh - 1, y * 2);
        const int32_t sy1 = std::min(sh - 1, sy + 1);
        const uint8_t* r0 = src + static_cast<size_t>(sy) * sw;
        const uint8_t* r1 = src + static_cast<size_t>(sy1) * sw;
        uint8_t* out = dst.data() + static_cast<size_t>(y) * dw;
        for (int32_t x = 0; x < dw; ++x) {
            const int32_t sx = std::min(sw - 1, x * 2);
            const int32_t sx1 = std::min(sw - 1, sx + 1);
            out[x] = static_cast<uint8_t>((r0[sx] + r0[sx1] + r1[sx] + r1[sx1] + 2) >> 2);
        }
    }
}

std::vector<PyramidLevel> buildYPyramid(const uint8_t* y, int32_t w, int32_t h) {
    std::vector<PyramidLevel> levels(4);
    levels[0].width = w;
    levels[0].height = h;
    levels[0].ptr = y;
    for (int lvl = 1; lvl < 4; ++lvl) {
        downsampleBox2x(levels[lvl - 1].ptr, levels[lvl - 1].width, levels[lvl - 1].height,
                        levels[lvl].storage, levels[lvl].width, levels[lvl].height);
        levels[lvl].ptr = levels[lvl].storage.data();
    }
    return levels;
}

uint32_t blockSad(const uint8_t* ref, const uint8_t* alt, int32_t w, int32_t h,
                  int32_t rx0, int32_t ry0, int32_t blockW, int32_t blockH,
                  int32_t dx, int32_t dy, int32_t stride, uint32_t abortLimit) {
    const int32_t ax0 = rx0 + dx;
    const int32_t ay0 = ry0 + dy;
    if (ax0 < 0 || ay0 < 0 || ax0 + blockW > w || ay0 + blockH > h) {
        return std::numeric_limits<uint32_t>::max();
    }
    uint32_t sad = 0;
    for (int32_t y = 0; y < blockH; y += stride) {
        const uint8_t* rp = ref + static_cast<size_t>(ry0 + y) * w + rx0;
        const uint8_t* ap = alt + static_cast<size_t>(ay0 + y) * w + ax0;
        for (int32_t x = 0; x < blockW; x += stride) {
            const int32_t d = static_cast<int32_t>(rp[x]) - static_cast<int32_t>(ap[x]);
            sad += static_cast<uint32_t>(d < 0 ? -d : d);
        }
        if (sad > abortLimit) return sad;
    }
    return sad;
}

// Search coarse level (level 3) then refine down through level 2 -> level 1.
FlowField alignPyramidCoarseToFine(const std::vector<PyramidLevel>& refPyr,
                                   const std::vector<PyramidLevel>& altPyr,
                                   int32_t maxThreads) {
    // Level 3: 8x downsampled. Block = 16x16, step = 8
    FlowField prev;
    for (int lvl = 3; lvl >= 1; --lvl) {
        const PyramidLevel& rLvl = refPyr[lvl];
        const PyramidLevel& aLvl = altPyr[lvl];
        const int32_t bSize = 16;
        const int32_t bStep = 8;
        const int32_t cols = std::max(1, (rLvl.width - bSize + bStep - 1) / bStep + 1);
        const int32_t rows = std::max(1, (rLvl.height - bSize + bStep - 1) / bStep + 1);

        FlowField cur;
        cur.cols = cols;
        cur.rows = rows;
        cur.dx.assign(static_cast<size_t>(cols) * rows, 0);
        cur.dy.assign(static_cast<size_t>(cols) * rows, 0);

        const int32_t radius = (lvl == 3) ? 6 : 2;
        const int32_t sadStride = (lvl == 1) ? 2 : 1;

        parallelForRows(0, rows, maxThreads, [&](int32_t rStart, int32_t rEnd) {
            for (int32_t br = rStart; br < rEnd; ++br) {
                const int32_t y0 = std::min(std::max(0, rLvl.height - bSize), br * bStep);
                for (int32_t bc = 0; bc < cols; ++bc) {
                    const int32_t x0 = std::min(std::max(0, rLvl.width - bSize), bc * bStep);
                    const int32_t idx = br * cols + bc;

                    int32_t baseDx = 0;
                    int32_t baseDy = 0;
                    if (lvl < 3) {
                        const int32_t pc = clampI32(bc / 2, 0, prev.cols - 1);
                        const int32_t pr = clampI32(br / 2, 0, prev.rows - 1);
                        const int32_t pidx = pr * prev.cols + pc;
                        baseDx = prev.dx[pidx] * 2;
                        baseDy = prev.dy[pidx] * 2;
                    }

                    int32_t bestDx = baseDx;
                    int32_t bestDy = baseDy;
                    uint32_t bestSad = blockSad(rLvl.ptr, aLvl.ptr, rLvl.width, rLvl.height,
                                                x0, y0, std::min(bSize, rLvl.width - x0),
                                                std::min(bSize, rLvl.height - y0),
                                                baseDx, baseDy, sadStride,
                                                std::numeric_limits<uint32_t>::max());

                    const int32_t bw = std::min(bSize, rLvl.width - x0);
                    const int32_t bh = std::min(bSize, rLvl.height - y0);

                    if (lvl == 3) {
                        // Coarse 2px step then 1px neighborhood
                        for (int32_t oy = -radius; oy <= radius; oy += 2) {
                            for (int32_t ox = -radius; ox <= radius; ox += 2) {
                                if (ox == 0 && oy == 0) continue;
                                const uint32_t s = blockSad(rLvl.ptr, aLvl.ptr, rLvl.width, rLvl.height,
                                                            x0, y0, bw, bh, baseDx + ox, baseDy + oy,
                                                            sadStride, bestSad);
                                if (s < bestSad) {
                                    bestSad = s;
                                    bestDx = baseDx + ox;
                                    bestDy = baseDy + oy;
                                }
                            }
                        }
                        const int32_t cx = bestDx;
                        const int32_t cy = bestDy;
                        for (int32_t oy = -1; oy <= 1; ++oy) {
                            for (int32_t ox = -1; ox <= 1; ++ox) {
                                const uint32_t s = blockSad(rLvl.ptr, aLvl.ptr, rLvl.width, rLvl.height,
                                                            x0, y0, bw, bh, cx + ox, cy + oy,
                                                            sadStride, bestSad);
                                if (s < bestSad) {
                                    bestSad = s;
                                    bestDx = cx + ox;
                                    bestDy = cy + oy;
                                }
                            }
                        }
                    } else {
                        // 2-step diamond + 3x3 fine check within +-2
                        static constexpr int32_t kOffsets[12][2] = {
                            {0, -2}, {0, 2}, {-2, 0}, {2, 0},
                            {-1, -1}, {0, -1}, {1, -1},
                            {-1, 0},           {1, 0},
                            {-1, 1},  {0, 1},  {1, 1}
                        };
                        for (const auto& off : kOffsets) {
                            const int32_t tx = baseDx + off[0];
                            const int32_t ty = baseDy + off[1];
                            const uint32_t s = blockSad(rLvl.ptr, aLvl.ptr, rLvl.width, rLvl.height,
                                                        x0, y0, bw, bh, tx, ty, sadStride, bestSad);
                            if (s < bestSad) {
                                bestSad = s;
                                bestDx = tx;
                                bestDy = ty;
                            }
                        }
                    }

                    cur.dx[idx] = static_cast<int16_t>(bestDx);
                    cur.dy[idx] = static_cast<int16_t>(bestDy);
                }
            }
        });

        prev = std::move(cur);
    }
    return prev;
}

inline uint8_t sampleChromaAtFullRes(const uint8_t* plane, int32_t cw, int32_t ch,
                                     int32_t fullX, int32_t fullY) {
    const int32_t hx = clampI32(fullX, 0, cw * 2 - 1);
    const int32_t hy = clampI32(fullY, 0, ch * 2 - 1);
    const int32_t cx0 = clampI32(hx >> 1, 0, cw - 1);
    const int32_t cy0 = clampI32(hy >> 1, 0, ch - 1);
    if ((hx & 1) == 0 && (hy & 1) == 0) {
        return plane[static_cast<size_t>(cy0) * cw + cx0];
    }
    const int32_t cx1 = std::min(cw - 1, cx0 + (hx & 1));
    const int32_t cy1 = std::min(ch - 1, cy0 + (hy & 1));
    const uint32_t p00 = plane[static_cast<size_t>(cy0) * cw + cx0];
    const uint32_t p10 = plane[static_cast<size_t>(cy0) * cw + cx1];
    const uint32_t p01 = plane[static_cast<size_t>(cy1) * cw + cx0];
    const uint32_t p11 = plane[static_cast<size_t>(cy1) * cw + cx1];
    return static_cast<uint8_t>((p00 + p10 + p01 + p11 + 2) >> 2);
}

}  // namespace

int32_t selectReferenceFrame(const std::vector<YuvFrameView>& frames,
                             std::vector<double>* outScores) {
    if (frames.empty()) return -1;
    const int32_t checkCount = std::min<int32_t>(3, static_cast<int32_t>(frames.size()));
    int32_t bestIdx = 0;
    double bestScore = -1.0;
    if (outScores) outScores->clear();

    for (int32_t i = 0; i < checkCount; ++i) {
        const double score = computeCenterLaplacianVariance(frames[i]);
        if (outScores) outScores->push_back(score);
        if (score > bestScore) {
            bestScore = score;
            bestIdx = i;
        }
    }
    return bestIdx;
}

bool mergeBurstToRgb(const std::vector<YuvFrameView>& frames,
                     const BurstMergeParams& params,
                     uint8_t* outRgb,
                     int32_t outChannels,
                     BurstMergeStats* outStats) {
    if (frames.empty() || !outRgb || (outChannels != 3 && outChannels != 4)) {
        return false;
    }

    const int32_t w = frames[0].width;
    const int32_t h = frames[0].height;
    if (w < 8 || h < 8) return false;
    for (const auto& f : frames) {
        if (!f.y || !f.u || !f.v || f.width != w || f.height != h) return false;
    }

    std::vector<double> scores;
    const int32_t refIdx = selectReferenceFrame(frames, &scores);
    const YuvFrameView& ref = frames[refIdx];

    const int32_t cw = (w + 1) / 2;
    const int32_t ch = (h + 1) / 2;
    const size_t yCount = static_cast<size_t>(w) * h;
    const size_t uvCount = static_cast<size_t>(cw) * ch;

    // Accumulate deltas relative to reference:
    // merged = ref + delta / (1.0 + extraWeight)
    // Where motion is rejected (extraWeight == 0), output matches reference identically.
    std::vector<float> deltaY(yCount, 0.0f);
    std::vector<float> weightY(yCount, 0.0f);
    std::vector<float> deltaU(uvCount, 0.0f);
    std::vector<float> deltaV(uvCount, 0.0f);
    std::vector<float> weightUV(uvCount, 0.0f);

    // Precompute 1D & 2D raised-cosine tile window for 32x32 tiles at 50% overlap (step 16)
    float hann1d[kTileSize];
    for (int32_t i = 0; i < kTileSize; ++i) {
        const float s = static_cast<float>(std::sin(kPi * (i + 0.5) / static_cast<double>(kTileSize)));
        hann1d[i] = s * s;
    }
    float hann2d[kTileSize][kTileSize];
    for (int32_t ty = 0; ty < kTileSize; ++ty) {
        for (int32_t tx = 0; tx < kTileSize; ++tx) {
            hann2d[ty][tx] = hann1d[ty] * hann1d[tx];
        }
    }

    const float isoScale = std::sqrt(static_cast<float>(std::max(50, params.iso)) / 100.0f);
    const float expectedNoise = 2.2f + 1.8f * isoScale;
    const float invExpectedNoise = 1.0f / expectedNoise;
    const float motionRejectRatio = 2.6f;
    const float quadRejectRatio = 3.4f;
    const float pixelRejectThresh = expectedNoise * 3.2f;
    const float invPixThresh = 1.0f / pixelRejectThresh;

    int64_t totalTilesEvaluated = 0;
    int64_t totalTilesRejected = 0;
    double sumTileWeights = 0.0;

    if (frames.size() > 1) {
        const std::vector<PyramidLevel> refPyr = buildYPyramid(ref.y, w, h);

        // Tile grid covers full image with 32x32 tiles stepping by 16
        const int32_t tileCols = std::max(1, (w - kTileSize + kTileStep - 1) / kTileStep + 1);
        const int32_t tileRows = std::max(1, (h - kTileSize + kTileStep - 1) / kTileStep + 1);

        // Precompute tile origins (clamped inside frame)
        std::vector<int32_t> tileXs(tileCols);
        for (int32_t tc = 0; tc < tileCols; ++tc) {
            tileXs[tc] = std::min(std::max(0, w - kTileSize), tc * kTileStep);
        }
        std::vector<int32_t> tileYs(tileRows);
        for (int32_t tr = 0; tr < tileRows; ++tr) {
            tileYs[tr] = std::min(std::max(0, h - kTileSize), tr * kTileStep);
        }

        const int32_t numTiles = tileCols * tileRows;
        std::vector<int16_t> fineDx(numTiles, 0);
        std::vector<int16_t> fineDy(numTiles, 0);
        std::vector<float> tileWeights(numTiles, 0.0f);

        for (size_t fIdx = 0; fIdx < frames.size(); ++fIdx) {
            if (static_cast<int32_t>(fIdx) == refIdx) continue;
            const YuvFrameView& alt = frames[fIdx];
            const std::vector<PyramidLevel> altPyr = buildYPyramid(alt.y, w, h);
            const FlowField coarseL1 = alignPyramidCoarseToFine(refPyr, altPyr, params.maxThreads);

            // Stage A: Parallel fine 32x32 alignment (+-1 px) & ISO-scaled tile weighting
            parallelForRows(0, tileRows, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
                for (int32_t tr = rStart; tr < rEnd; ++tr) {
                    const int32_t y0 = tileYs[tr];
                    const int32_t th = std::min(kTileSize, h - y0);
                    const int32_t l1Row = clampI32(tr, 0, coarseL1.rows - 1);

                    for (int32_t tc = 0; tc < tileCols; ++tc) {
                        const int32_t x0 = tileXs[tc];
                        const int32_t tw = std::min(kTileSize, w - x0);
                        const int32_t l1Col = clampI32(tc, 0, coarseL1.cols - 1);
                        const int32_t l1Idx = l1Row * coarseL1.cols + l1Col;

                        const int32_t baseDx = coarseL1.dx[l1Idx] * 2;
                        const int32_t baseDy = coarseL1.dy[l1Idx] * 2;

                        int32_t bestDx = baseDx;
                        int32_t bestDy = baseDy;
                        uint32_t bestSad = blockSad(ref.y, alt.y, w, h, x0, y0, tw, th,
                                                    baseDx, baseDy, 2,
                                                    std::numeric_limits<uint32_t>::max());

                        for (int32_t oy = -1; oy <= 1; ++oy) {
                            for (int32_t ox = -1; ox <= 1; ++ox) {
                                if (ox == 0 && oy == 0) continue;
                                const uint32_t s = blockSad(ref.y, alt.y, w, h, x0, y0, tw, th,
                                                            baseDx + ox, baseDy + oy, 2, bestSad);
                                if (s < bestSad) {
                                    bestSad = s;
                                    bestDx = baseDx + ox;
                                    bestDy = baseDy + oy;
                                }
                            }
                        }

                        const int32_t tIdx = tr * tileCols + tc;
                        fineDx[tIdx] = static_cast<int16_t>(bestDx);
                        fineDy[tIdx] = static_cast<int16_t>(bestDy);

                        // Out-of-bounds shifted tile -> reject to reference
                        if (x0 + bestDx < 0 || y0 + bestDy < 0 ||
                            x0 + bestDx + tw > w || y0 + bestDy + th > h) {
                            tileWeights[tIdx] = 0.0f;
                            continue;
                        }

                        // Compute full Y MAD + 4-quadrant max MAD (catches partial moving objects)
                        uint32_t qSum[4] = {0, 0, 0, 0};
                        uint32_t qCnt[4] = {0, 0, 0, 0};
                        for (int32_t py = 0; py < th; ++py) {
                            const uint8_t* rp = ref.y + static_cast<size_t>(y0 + py) * w + x0;
                            const uint8_t* ap = alt.y + static_cast<size_t>(y0 + py + bestDy) * w + (x0 + bestDx);
                            const int32_t qy = (py >= th / 2) ? 2 : 0;
                            for (int32_t px = 0; px < tw; ++px) {
                                const int32_t d = static_cast<int32_t>(ap[px]) - static_cast<int32_t>(rp[px]);
                                const uint32_t ad = static_cast<uint32_t>(d < 0 ? -d : d);
                                const int32_t q = qy + ((px >= tw / 2) ? 1 : 0);
                                qSum[q] += ad;
                                ++qCnt[q];
                            }
                        }
                        const uint32_t totalSumY = qSum[0] + qSum[1] + qSum[2] + qSum[3];
                        const uint32_t totalCntY = qCnt[0] + qCnt[1] + qCnt[2] + qCnt[3];
                        const float madY = static_cast<float>(totalSumY) / static_cast<float>(std::max(1u, totalCntY));

                        float maxQuadMad = 0.0f;
                        for (int q = 0; q < 4; ++q) {
                            if (qCnt[q] > 0) {
                                maxQuadMad = std::max(maxQuadMad,
                                                      static_cast<float>(qSum[q]) / static_cast<float>(qCnt[q]));
                            }
                        }

                        // Include U/V MAD so color motion at matching luma is also rejected
                        uint32_t sumUV = 0;
                        uint32_t cntUV = 0;
                        for (int32_t py = 0; py < th; py += 2) {
                            for (int32_t px = 0; px < tw; px += 2) {
                                const int32_t rx = x0 + px;
                                const int32_t ry = y0 + py;
                                const int32_t cIdx = (ry >> 1) * cw + (rx >> 1);
                                const uint8_t au = sampleChromaAtFullRes(alt.u, cw, ch, rx + bestDx, ry + bestDy);
                                const uint8_t av = sampleChromaAtFullRes(alt.v, cw, ch, rx + bestDx, ry + bestDy);
                                sumUV += static_cast<uint32_t>(std::abs(static_cast<int32_t>(au) - ref.u[cIdx]) +
                                                               std::abs(static_cast<int32_t>(av) - ref.v[cIdx]));
                                cntUV += 2;
                            }
                        }
                        const float madUV = static_cast<float>(sumUV) / static_cast<float>(std::max(1u, cntUV));
                        const float combinedMad = madY + 0.5f * madUV;

                        const float ratio = combinedMad * invExpectedNoise;
                        const float qRatio = maxQuadMad * invExpectedNoise;
                        if (ratio >= motionRejectRatio || qRatio >= quadRejectRatio) {
                            tileWeights[tIdx] = 0.0f;
                        } else {
                            // Smooth Wiener-like weight scaled by ISO noise expectation + smooth cutoff taper
                            const float wiener = 1.0f / (1.0f + ratio * ratio * 0.45f);
                            float taper = 1.0f;
                            if (ratio > 1.6f) {
                                taper = (motionRejectRatio - ratio) / (motionRejectRatio - 1.6f);
                                taper = clampF(taper, 0.0f, 1.0f);
                                taper = taper * taper * (3.0f - 2.0f * taper);
                            }
                            tileWeights[tIdx] = wiener * taper;
                        }
                    }
                }
            });

            // Stats accounting
            for (int32_t i = 0; i < numTiles; ++i) {
                ++totalTilesEvaluated;
                if (tileWeights[i] <= 0.001f) {
                    ++totalTilesRejected;
                } else {
                    sumTileWeights += static_cast<double>(tileWeights[i]);
                }
            }

            // Stage B: Accumulate Y, U, V per pixel using overlapping raised-cosine windows
            // Disjoint row-stripe pass (3-stripe mod 3 guarantees disjoint rows even on clamped bottom tile)
            for (int32_t parity = 0; parity < 3; ++parity) {
                const int32_t numBands = (tileRows - parity + 2) / 3;
                parallelForRows(0, numBands, params.maxThreads, [&](int32_t bStart, int32_t bEnd) {
                    for (int32_t b = bStart; b < bEnd; ++b) {
                        const int32_t tr = parity + b * 3;
                        const int32_t y0 = tileYs[tr];
                        const int32_t th = std::min(kTileSize, h - y0);

                        for (int32_t tc = 0; tc < tileCols; ++tc) {
                            const int32_t tIdx = tr * tileCols + tc;
                            const float twVal = tileWeights[tIdx];
                            if (twVal <= 0.001f) continue;

                            const int32_t x0 = tileXs[tc];
                            const int32_t tw = std::min(kTileSize, w - x0);
                            const int32_t dx = fineDx[tIdx];
                            const int32_t dy = fineDy[tIdx];

                            // Accumulate Y
                            for (int32_t py = 0; py < th; ++py) {
                                const size_t refRow = static_cast<size_t>(y0 + py) * w + x0;
                                const size_t altRow = static_cast<size_t>(y0 + py + dy) * w + (x0 + dx);
                                const uint8_t* rp = ref.y + refRow;
                                const uint8_t* ap = alt.y + altRow;
                                float* dOut = deltaY.data() + refRow;
                                float* wOut = weightY.data() + refRow;
                                const float* hRow = hann2d[py];

                                for (int32_t px = 0; px < tw; ++px) {
                                    const float diff = static_cast<float>(ap[px]) - static_cast<float>(rp[px]);
                                    const float adNorm = std::abs(diff) * invPixThresh;
                                    const float ad2 = adNorm * adNorm;
                                    // Smooth per-pixel motion guard suppresses sub-tile moving edges
                                    const float pixGuard = 1.0f / (1.0f + ad2 * ad2);
                                    const float wFinal = twVal * hRow[px] * pixGuard;
                                    dOut[px] += diff * wFinal;
                                    wOut[px] += wFinal;
                                }
                            }

                            // Accumulate U and V at half resolution using even coordinates in tile
                            const int32_t uStartX = (x0 + 1) / 2;
                            const int32_t uEndX = std::min(cw, (x0 + tw) / 2);
                            const int32_t uStartY = (y0 + 1) / 2;
                            const int32_t uEndY = std::min(ch, (y0 + th) / 2);
                            for (int32_t uy = uStartY; uy < uEndY; ++uy) {
                                const int32_t fullY = uy * 2;
                                const int32_t py = clampI32(fullY - y0, 0, kTileSize - 1);
                                const size_t cRow = static_cast<size_t>(uy) * cw;
                                for (int32_t ux = uStartX; ux < uEndX; ++ux) {
                                    const int32_t fullX = ux * 2;
                                    const int32_t px = clampI32(fullX - x0, 0, kTileSize - 1);
                                    const size_t cIdx = cRow + ux;

                                    const uint8_t au = sampleChromaAtFullRes(alt.u, cw, ch, fullX + dx, fullY + dy);
                                    const uint8_t av = sampleChromaAtFullRes(alt.v, cw, ch, fullX + dx, fullY + dy);
                                    const float du = static_cast<float>(au) - static_cast<float>(ref.u[cIdx]);
                                    const float dv = static_cast<float>(av) - static_cast<float>(ref.v[cIdx]);
                                    const float dChroma = std::max(std::abs(du), std::abs(dv)) * invPixThresh;
                                    const float c2 = dChroma * dChroma;
                                    const float pixGuard = 1.0f / (1.0f + c2 * c2);
                                    const float wFinal = twVal * hann2d[py][px] * pixGuard;

                                    deltaU[cIdx] += du * wFinal;
                                    deltaV[cIdx] += dv * wFinal;
                                    weightUV[cIdx] += wFinal;
                                }
                            }
                        }
                    }
                });
            }
        }
    }

    // Stage C: Build 16-bit highlight-protecting shadow-lift LUT [0..65535]
    // Curve: t_out = t + gain * sqrt(t) * (1 - t)^2.2 (anchors black at 0 and protects highlights near 1)
    float liftGain = clampF(params.shadowLiftStrength, 0.0f, 1.0f) * 0.55f;
    if (params.evOffset < -0.25f) {
        // Gentle additional shadow recovery when burst intentionally shot under-exposed (-1 EV)
        liftGain = std::min(0.45f, liftGain + std::min(0.15f, -params.evOffset * 0.12f));
    }

    std::vector<uint16_t> shadowLut16(65536);
    for (int32_t i = 0; i < 65536; ++i) {
        const float t = static_cast<float>(i) / 65535.0f;
        const float lifted = t + liftGain * std::sqrt(t) * std::pow(1.0f - t, 2.2f);
        const int32_t v16 = static_cast<int32_t>(clampF(lifted, 0.0f, 1.0f) * 65535.0f + 0.5f);
        shadowLut16[i] = static_cast<uint16_t>(v16);
    }

    // Materialize 16-bit merged U and V planes [0..65535] (bilinear upsampling reads directly from these)
    std::vector<uint16_t> mergedU16(uvCount);
    std::vector<uint16_t> mergedV16(uvCount);
    const float kScale8To16 = 65535.0f / 255.0f;

    parallelForRows(0, ch, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t uy = rStart; uy < rEnd; ++uy) {
            const size_t rowOff = static_cast<size_t>(uy) * cw;
            for (int32_t ux = 0; ux < cw; ++ux) {
                const size_t idx = rowOff + ux;
                const float invW = 1.0f / (1.0f + weightUV[idx]);
                const float uMerged = static_cast<float>(ref.u[idx]) + deltaU[idx] * invW;
                const float vMerged = static_cast<float>(ref.v[idx]) + deltaV[idx] * invW;
                mergedU16[idx] = static_cast<uint16_t>(clampF(uMerged * kScale8To16 + 0.5f, 0.0f, 65535.0f));
                mergedV16[idx] = static_cast<uint16_t>(clampF(vMerged * kScale8To16 + 0.5f, 0.0f, 65535.0f));
            }
        }
    });

    // Stage D: 16-bit shadow lift + bilinear chroma upsampling + full-range BT.601 YUV->RGB
    constexpr float kChromaMid16 = 128.0f * (65535.0f / 255.0f);  // 32896.0
    constexpr float kInv65535 = 1.0f / 65535.0f;

    parallelForRows(0, h, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t y = rStart; y < rEnd; ++y) {
            const size_t yRow = static_cast<size_t>(y) * w;
            uint8_t* dst = outRgb + yRow * outChannels;

            const float fy = static_cast<float>(y) * 0.5f - 0.25f;
            const int32_t uy0 = clampI32(static_cast<int32_t>(std::floor(fy)), 0, ch - 1);
            const int32_t uy1 = std::min(ch - 1, uy0 + 1);
            const float wy1 = clampF(fy - static_cast<float>(uy0), 0.0f, 1.0f);
            const float wy0 = 1.0f - wy1;
            const size_t uvRow0 = static_cast<size_t>(uy0) * cw;
            const size_t uvRow1 = static_cast<size_t>(uy1) * cw;

            for (int32_t x = 0; x < w; ++x) {
                const size_t idx = yRow + x;
                const float yMerged = static_cast<float>(ref.y[idx]) + deltaY[idx] / (1.0f + weightY[idx]);
                const int32_t y16Raw = clampI32(static_cast<int32_t>(yMerged * kScale8To16 + 0.5f), 0, 65535);
                const float yVal = static_cast<float>(shadowLut16[y16Raw]) * kInv65535;

                const float fx = static_cast<float>(x) * 0.5f - 0.25f;
                const int32_t ux0 = clampI32(static_cast<int32_t>(std::floor(fx)), 0, cw - 1);
                const int32_t ux1 = std::min(cw - 1, ux0 + 1);
                const float wx1 = clampF(fx - static_cast<float>(ux0), 0.0f, 1.0f);
                const float wx0 = 1.0f - wx1;

                const float w00 = wx0 * wy0;
                const float w10 = wx1 * wy0;
                const float w01 = wx0 * wy1;
                const float w11 = wx1 * wy1;

                const float u16 = w00 * mergedU16[uvRow0 + ux0] + w10 * mergedU16[uvRow0 + ux1] +
                                  w01 * mergedU16[uvRow1 + ux0] + w11 * mergedU16[uvRow1 + ux1];
                const float v16 = w00 * mergedV16[uvRow0 + ux0] + w10 * mergedV16[uvRow0 + ux1] +
                                  w01 * mergedV16[uvRow1 + ux0] + w11 * mergedV16[uvRow1 + ux1];

                const float cb = (u16 - kChromaMid16) * kInv65535;
                const float cr = (v16 - kChromaMid16) * kInv65535;

                // Full-range BT.601 YUV -> RGB
                const float rf = yVal + 1.402f * cr;
                const float gf = yVal - 0.344136f * cb - 0.714136f * cr;
                const float bf = yVal + 1.772f * cb;

                const size_t dOff = static_cast<size_t>(x) * outChannels;
                dst[dOff + 0] = clampU8(static_cast<int32_t>(rf * 255.0f + 0.5f));
                dst[dOff + 1] = clampU8(static_cast<int32_t>(gf * 255.0f + 0.5f));
                dst[dOff + 2] = clampU8(static_cast<int32_t>(bf * 255.0f + 0.5f));
                if (outChannels == 4) {
                    dst[dOff + 3] = 255;
                }
            }
        }
    });

    if (outStats) {
        outStats->refIndex = refIdx;
        outStats->usedFrames = static_cast<int32_t>(frames.size());
        outStats->sharpnessScores = std::move(scores);
        outStats->meanTileWeight = totalTilesEvaluated > 0
            ? sumTileWeights / static_cast<double>(totalTilesEvaluated)
            : 0.0;
        outStats->rejectedTileFraction = totalTilesEvaluated > 0
            ? static_cast<double>(totalTilesRejected) / static_cast<double>(totalTilesEvaluated)
            : 0.0;
    }
    return true;
}

}  // namespace cineframe
