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

inline void casU16(uint16_t& a, uint16_t& b) {
    const uint16_t lo = a < b ? a : b;
    const uint16_t hi = a < b ? b : a;
    a = lo;
    b = hi;
}

// Optimal 19-CAS median-of-9 network for 3x3 chroma despeckling
inline uint16_t median9U16(uint16_t p0, uint16_t p1, uint16_t p2,
                           uint16_t p3, uint16_t p4, uint16_t p5,
                           uint16_t p6, uint16_t p7, uint16_t p8) {
    casU16(p1, p2); casU16(p4, p5); casU16(p7, p8);
    casU16(p0, p1); casU16(p3, p4); casU16(p6, p7);
    casU16(p1, p2); casU16(p4, p5); casU16(p7, p8);
    casU16(p0, p3); casU16(p5, p8);
    casU16(p4, p7); casU16(p1, p4); casU16(p4, p7);
    casU16(p3, p6); casU16(p2, p5);
    casU16(p4, p2); casU16(p6, p4); casU16(p4, p2);
    return p4;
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

FlowField alignPyramidCoarseToFine(const std::vector<PyramidLevel>& refPyr,
                                   const std::vector<PyramidLevel>& altPyr,
                                   int32_t maxThreads) {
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

                    const int32_t bw = std::min(bSize, rLvl.width - x0);
                    const int32_t bh = std::min(bSize, rLvl.height - y0);
                    int32_t bestDx = baseDx;
                    int32_t bestDy = baseDy;
                    uint32_t bestSad = blockSad(rLvl.ptr, aLvl.ptr, rLvl.width, rLvl.height,
                                                x0, y0, bw, bh, baseDx, baseDy, sadStride,
                                                std::numeric_limits<uint32_t>::max());

                    if (lvl == 3) {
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

// Smooth 8x-downsampled Base illumination map for local tone mapping in 16-bit
std::vector<uint16_t> buildSmoothMacroBase16(const std::vector<uint16_t>& y16,
                                             int32_t w, int32_t h,
                                             int32_t& gw, int32_t& gh) {
    gw = std::max(2, (w + 7) / 8);
    gh = std::max(2, (h + 7) / 8);
    std::vector<uint16_t> grid(static_cast<size_t>(gw) * gh, 0);
    std::vector<uint16_t> tmp(static_cast<size_t>(gw) * gh, 0);

    for (int32_t gy = 0; gy < gh; ++gy) {
        const int32_t y0 = gy * 8;
        const int32_t y1 = std::min(h, y0 + 8);
        for (int32_t gx = 0; gx < gw; ++gx) {
            const int32_t x0 = gx * 8;
            const int32_t x1 = std::min(w, x0 + 8);
            uint64_t sum = 0;
            uint32_t cnt = 0;
            for (int32_t y = y0; y < y1; y += 2) {
                const uint16_t* row = y16.data() + static_cast<size_t>(y) * w;
                for (int32_t x = x0; x < x1; x += 2) {
                    sum += row[x];
                    ++cnt;
                }
            }
            grid[static_cast<size_t>(gy) * gw + gx] =
                static_cast<uint16_t>(cnt > 0 ? (sum / cnt) : 0);
        }
    }

    // Two separable [1, 4, 6, 4, 1]/16 passes -> ~32-64px full-res smooth local illumination
    for (int pass = 0; pass < 2; ++pass) {
        for (int32_t gy = 0; gy < gh; ++gy) {
            const uint16_t* src = grid.data() + static_cast<size_t>(gy) * gw;
            uint16_t* dst = tmp.data() + static_cast<size_t>(gy) * gw;
            for (int32_t gx = 0; gx < gw; ++gx) {
                const int32_t xm2 = std::max(0, gx - 2);
                const int32_t xm1 = std::max(0, gx - 1);
                const int32_t xp1 = std::min(gw - 1, gx + 1);
                const int32_t xp2 = std::min(gw - 1, gx + 2);
                const uint32_t s = src[xm2] + 4u * src[xm1] + 6u * src[gx] + 4u * src[xp1] + src[xp2] + 8u;
                dst[gx] = static_cast<uint16_t>(s >> 4);
            }
        }
        for (int32_t gy = 0; gy < gh; ++gy) {
            const int32_t ym2 = std::max(0, gy - 2) * gw;
            const int32_t ym1 = std::max(0, gy - 1) * gw;
            const int32_t y0 = gy * gw;
            const int32_t yp1 = std::min(gh - 1, gy + 1) * gw;
            const int32_t yp2 = std::min(gh - 1, gy + 2) * gw;
            uint16_t* dst = grid.data() + y0;
            for (int32_t gx = 0; gx < gw; ++gx) {
                const uint32_t s = tmp[ym2 + gx] + 4u * tmp[ym1 + gx] + 6u * tmp[y0 + gx] +
                                   4u * tmp[yp1 + gx] + tmp[yp2 + gx] + 8u;
                dst[gx] = static_cast<uint16_t>(s >> 4);
            }
        }
    }
    return grid;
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

    // Pass A: Separate Y (strict structure) vs UV (strong chroma merge)
    std::vector<float> deltaY(yCount, 0.0f);
    std::vector<float> weightY(yCount, 0.0f);
    std::vector<float> deltaU(uvCount, 0.0f);
    std::vector<float> deltaV(uvCount, 0.0f);
    std::vector<float> weightUV(uvCount, 0.0f);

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
    // Relaxed raw Y noise expectation so all 6 frames average together in flat dark areas
    const float expectedNoiseY = 4.0f + 3.2f * isoScale;
    const float invExpectedNoiseY = 1.0f / expectedNoiseY;
    const float motionRejectRatioY = 2.4f;
    const float quadRejectRatioY = 3.0f;
    const float invPixThreshY = 1.0f / (expectedNoiseY * 2.5f);

    // Stronger chroma thresholds (suppress color noise aggressively without softening Y edges)
    const float expectedNoiseUV = 2.8f + 2.2f * isoScale;
    const float invExpectedNoiseUV = 1.0f / expectedNoiseUV;
    const float motionRejectRatioUV = 3.2f;
    const float invPixThreshUV = 1.0f / (expectedNoiseUV * 3.2f);

    int64_t totalTilesEvaluated = 0;
    int64_t totalTilesRejected = 0;
    double sumTileWeights = 0.0;

    if (frames.size() > 1) {
        const std::vector<PyramidLevel> refPyr = buildYPyramid(ref.y, w, h);

        const int32_t tileCols = std::max(1, (w - kTileSize + kTileStep - 1) / kTileStep + 1);
        const int32_t tileRows = std::max(1, (h - kTileSize + kTileStep - 1) / kTileStep + 1);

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
        std::vector<float> tileWeightsY(numTiles, 0.0f);
        std::vector<float> tileWeightsUV(numTiles, 0.0f);

        for (size_t fIdx = 0; fIdx < frames.size(); ++fIdx) {
            if (static_cast<int32_t>(fIdx) == refIdx) continue;
            const YuvFrameView& alt = frames[fIdx];
            const std::vector<PyramidLevel> altPyr = buildYPyramid(alt.y, w, h);
            const FlowField coarseL1 = alignPyramidCoarseToFine(refPyr, altPyr, params.maxThreads);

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

                        if (x0 + bestDx < 0 || y0 + bestDy < 0 ||
                            x0 + bestDx + tw > w || y0 + bestDy + th > h) {
                            tileWeightsY[tIdx] = 0.0f;
                            tileWeightsUV[tIdx] = 0.0f;
                            continue;
                        }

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
                        const float madY = static_cast<float>(qSum[0] + qSum[1] + qSum[2] + qSum[3]) /
                                           static_cast<float>(std::max(1u, qCnt[0] + qCnt[1] + qCnt[2] + qCnt[3]));
                        float maxQuadMad = 0.0f;
                        for (int q = 0; q < 4; ++q) {
                            if (qCnt[q] > 0) {
                                maxQuadMad = std::max(maxQuadMad,
                                                      static_cast<float>(qSum[q]) / static_cast<float>(qCnt[q]));
                            }
                        }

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

                        // Strict Y tile weight
                        const float ratioY = (madY + 0.25f * madUV) * invExpectedNoiseY;
                        const float qRatioY = maxQuadMad * invExpectedNoiseY;
                        if (ratioY >= motionRejectRatioY || qRatioY >= quadRejectRatioY) {
                            tileWeightsY[tIdx] = 0.0f;
                        } else {
                            const float wiener = 1.0f / (1.0f + ratioY * ratioY * 0.55f);
                            float taper = 1.0f;
                            if (ratioY > 1.35f) {
                                taper = clampF((motionRejectRatioY - ratioY) / (motionRejectRatioY - 1.35f), 0.0f, 1.0f);
                                taper = taper * taper * (3.0f - 2.0f * taper);
                            }
                            tileWeightsY[tIdx] = wiener * taper;
                        }

                        // Separate stronger UV tile weight (rejects true object motion via both Y & UV)
                        const float ratioUV = madUV * invExpectedNoiseUV;
                        const float motionGateY = madY * invExpectedNoiseY;
                        if (ratioUV >= motionRejectRatioUV || motionGateY >= 2.6f || qRatioY >= 3.2f) {
                            tileWeightsUV[tIdx] = 0.0f;
                        } else {
                            const float wienerUv = 1.0f / (1.0f + ratioUV * ratioUV * 0.20f);
                            float taperUv = 1.0f;
                            if (ratioUV > 2.0f) {
                                taperUv = clampF((motionRejectRatioUV - ratioUV) / (motionRejectRatioUV - 2.0f), 0.0f, 1.0f);
                                taperUv = taperUv * taperUv * (3.0f - 2.0f * taperUv);
                            }
                            tileWeightsUV[tIdx] = wienerUv * taperUv;
                        }
                    }
                }
            });

            for (int32_t i = 0; i < numTiles; ++i) {
                ++totalTilesEvaluated;
                if (tileWeightsY[i] <= 0.001f) {
                    ++totalTilesRejected;
                } else {
                    sumTileWeights += static_cast<double>(tileWeightsY[i]);
                }
            }

            // 3-stripe mod-3 pass guarantees disjoint tile rows across parallel workers
            for (int32_t parity = 0; parity < 3; ++parity) {
                const int32_t numBands = (tileRows - parity + 2) / 3;
                parallelForRows(0, numBands, params.maxThreads, [&](int32_t bStart, int32_t bEnd) {
                    for (int32_t b = bStart; b < bEnd; ++b) {
                        const int32_t tr = parity + b * 3;
                        const int32_t y0 = tileYs[tr];
                        const int32_t th = std::min(kTileSize, h - y0);

                        for (int32_t tc = 0; tc < tileCols; ++tc) {
                            const int32_t tIdx = tr * tileCols + tc;
                            const float twY = tileWeightsY[tIdx];
                            const float twUV = tileWeightsUV[tIdx];
                            if (twY <= 0.001f && twUV <= 0.001f) continue;

                            const int32_t x0 = tileXs[tc];
                            const int32_t tw = std::min(kTileSize, w - x0);
                            const int32_t dx = fineDx[tIdx];
                            const int32_t dy = fineDy[tIdx];

                            if (twY > 0.001f) {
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
                                        const float adNorm = std::abs(diff) * invPixThreshY;
                                        const float ad2 = adNorm * adNorm;
                                        const float pixGuard = 1.0f / (1.0f + ad2 * ad2);
                                        const float wFinal = twY * hRow[px] * pixGuard;
                                        dOut[px] += diff * wFinal;
                                        wOut[px] += wFinal;
                                    }
                                }
                            }

                            if (twUV > 0.001f) {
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
                                        const float dChroma = std::max(std::abs(du), std::abs(dv)) * invPixThreshUV;
                                        const float c2 = dChroma * dChroma;
                                        const float pixGuard = 1.0f / (1.0f + c2 * c2);
                                        const float wFinal = twUV * hann2d[py][px] * pixGuard;

                                        deltaU[cIdx] += du * wFinal;
                                        deltaV[cIdx] += dv * wFinal;
                                        weightUV[cIdx] += wFinal;
                                    }
                                }
                            }
                        }
                    }
                });
            }
        }
    }

    // Materialize 16-bit merged Y [0..65535] and merged + edge-guided cleaned U/V [0..65535]
    constexpr float kScale8To16 = 65535.0f / 255.0f;
    std::vector<uint16_t> y16Buf(yCount);
    std::vector<uint16_t> rawU16(uvCount);
    std::vector<uint16_t> rawV16(uvCount);

    parallelForRows(0, h, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t y = rStart; y < rEnd; ++y) {
            const size_t row = static_cast<size_t>(y) * w;
            for (int32_t x = 0; x < w; ++x) {
                const size_t idx = row + x;
                const float yMerged = static_cast<float>(ref.y[idx]) + deltaY[idx] / (1.0f + weightY[idx]);
                y16Buf[idx] = static_cast<uint16_t>(clampF(yMerged * kScale8To16 + 0.5f, 0.0f, 65535.0f));
            }
        }
    });

    parallelForRows(0, ch, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t uy = rStart; uy < rEnd; ++uy) {
            const size_t rowOff = static_cast<size_t>(uy) * cw;
            for (int32_t ux = 0; ux < cw; ++ux) {
                const size_t idx = rowOff + ux;
                const float invW = 1.0f / (1.0f + weightUV[idx]);
                const float uMerged = static_cast<float>(ref.u[idx]) + deltaU[idx] * invW;
                const float vMerged = static_cast<float>(ref.v[idx]) + deltaV[idx] * invW;
                rawU16[idx] = static_cast<uint16_t>(clampF(uMerged * kScale8To16 + 0.5f, 0.0f, 65535.0f));
                rawV16[idx] = static_cast<uint16_t>(clampF(vMerged * kScale8To16 + 0.5f, 0.0f, 65535.0f));
            }
        }
    });

    // 3x3 median despeckle on merged U/V chroma planes (kills isolated RGB chroma dots)
    std::vector<uint16_t> despeckledU16(uvCount);
    std::vector<uint16_t> despeckledV16(uvCount);
    parallelForRows(0, ch, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t uy = rStart; uy < rEnd; ++uy) {
            const size_t rm1 = static_cast<size_t>(std::max(0, uy - 1)) * cw;
            const size_t r0  = static_cast<size_t>(uy) * cw;
            const size_t rp1 = static_cast<size_t>(std::min(ch - 1, uy + 1)) * cw;
            for (int32_t ux = 0; ux < cw; ++ux) {
                const int32_t xm1 = std::max(0, ux - 1);
                const int32_t xp1 = std::min(cw - 1, ux + 1);
                const size_t cIdx = r0 + ux;
                despeckledU16[cIdx] = median9U16(
                    rawU16[rm1 + xm1], rawU16[rm1 + ux], rawU16[rm1 + xp1],
                    rawU16[r0  + xm1], rawU16[r0  + ux], rawU16[r0  + xp1],
                    rawU16[rp1 + xm1], rawU16[rp1 + ux], rawU16[rp1 + xp1]);
                despeckledV16[cIdx] = median9U16(
                    rawV16[rm1 + xm1], rawV16[rm1 + ux], rawV16[rm1 + xp1],
                    rawV16[r0  + xm1], rawV16[r0  + ux], rawV16[r0  + xp1],
                    rawV16[rp1 + xm1], rawV16[rp1 + ux], rawV16[rp1 + xp1]);
            }
        }
    });

    // Edge-guided spatial chroma cleanup in 16-bit (kills residual color blotches without softening Y edges)
    std::vector<uint16_t> mergedU16(uvCount);
    std::vector<uint16_t> mergedV16(uvCount);
    const int32_t chromaYGate = static_cast<int32_t>((10.0f + 5.0f * isoScale) * kScale8To16);

    parallelForRows(0, ch, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t uy = rStart; uy < rEnd; ++uy) {
            const size_t row = static_cast<size_t>(uy) * cw;
            const size_t ym1 = static_cast<size_t>(std::max(0, uy - 1)) * cw;
            const size_t yp1 = static_cast<size_t>(std::min(ch - 1, uy + 1)) * cw;
            const int32_t fy = std::min(h - 1, uy * 2);
            const int32_t fym = std::max(0, fy - 2);
            const int32_t fyp = std::min(h - 1, fy + 2);

            for (int32_t ux = 0; ux < cw; ++ux) {
                const int32_t xm1 = std::max(0, ux - 1);
                const int32_t xp1 = std::min(cw - 1, ux + 1);
                const int32_t fx = std::min(w - 1, ux * 2);
                const int32_t fxm = std::max(0, fx - 2);
                const int32_t fxp = std::min(w - 1, fx + 2);

                const int32_t yc = y16Buf[static_cast<size_t>(fy) * w + fx];
                const int32_t yN = y16Buf[static_cast<size_t>(fym) * w + fx];
                const int32_t yS = y16Buf[static_cast<size_t>(fyp) * w + fx];
                const int32_t yW = y16Buf[static_cast<size_t>(fy) * w + fxm];
                const int32_t yE = y16Buf[static_cast<size_t>(fy) * w + fxp];

                const size_t cIdx = row + ux;
                int64_t sumU = static_cast<int64_t>(despeckledU16[cIdx]) * chromaYGate;
                int64_t sumV = static_cast<int64_t>(despeckledV16[cIdx]) * chromaYGate;
                int64_t sumW = chromaYGate;

                auto accumTap = [&](size_t nIdx, int32_t yTap) {
                    const int32_t dy = std::abs(yTap - yc);
                    if (dy < chromaYGate) {
                        const int64_t wt = chromaYGate - dy;
                        sumU += static_cast<int64_t>(despeckledU16[nIdx]) * wt;
                        sumV += static_cast<int64_t>(despeckledV16[nIdx]) * wt;
                        sumW += wt;
                    }
                };
                accumTap(ym1 + ux, yN);
                accumTap(yp1 + ux, yS);
                accumTap(row + xm1, yW);
                accumTap(row + xp1, yE);

                mergedU16[cIdx] = static_cast<uint16_t>((sumU + (sumW >> 1)) / sumW);
                mergedV16[cIdx] = static_cast<uint16_t>((sumV + (sumW >> 1)) / sumW);
            }
        }
    });

    // Suppress isolated 1-pixel hot spikes on Y before spatial denoise (preserves thin edges/lines)
    std::vector<uint16_t> ySpikeClean16(yCount);
    const int32_t darkSpikeKnee16 = static_cast<int32_t>(48.0f * kScale8To16);
    const int32_t hotThreshDark16 = static_cast<int32_t>((5.0f + 1.5f * isoScale) * kScale8To16);
    const int32_t hotThreshNorm16 = static_cast<int32_t>((8.0f + 3.0f * isoScale) * kScale8To16);

    parallelForRows(0, h, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t y = rStart; y < rEnd; ++y) {
            const uint16_t* rM1 = y16Buf.data() + static_cast<size_t>(std::max(0, y - 1)) * w;
            const uint16_t* r0  = y16Buf.data() + static_cast<size_t>(y) * w;
            const uint16_t* rP1 = y16Buf.data() + static_cast<size_t>(std::min(h - 1, y + 1)) * w;
            uint16_t* dstRow = ySpikeClean16.data() + static_cast<size_t>(y) * w;

            for (int32_t x = 0; x < w; ++x) {
                const int32_t xm1 = std::max(0, x - 1);
                const int32_t xp1 = std::min(w - 1, x + 1);
                const int32_t yc = r0[x];
                const int32_t nMax8 = std::max({
                    rM1[xm1], rM1[x], rM1[xp1],
                    r0[xm1],            r0[xp1],
                    rP1[xm1], rP1[x], rP1[xp1]
                });
                const int32_t thresh16 = (nMax8 < darkSpikeKnee16) ? hotThreshDark16 : hotThreshNorm16;
                dstRow[x] = static_cast<uint16_t>((yc > nMax8 + thresh16) ? nMax8 : yc);
            }
        }
    });

    // Edge-aware bilateral denoise on Y: cleans flat dark grain while shrinking radius/strength on real edges
    std::vector<uint16_t> yDenoised16(yCount);
    const float yBaseSigma8 = 2.0f + 1.5f * isoScale;
    const int32_t ySpatialBaseSigma16 = static_cast<int32_t>(yBaseSigma8 * kScale8To16);
    const int32_t darkKnee16 = static_cast<int32_t>(44.0f * kScale8To16);
    const int32_t brightKnee16 = static_cast<int32_t>(140.0f * kScale8To16);

    parallelForRows(0, h, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t y = rStart; y < rEnd; ++y) {
            const uint16_t* rM1 = ySpikeClean16.data() + static_cast<size_t>(std::max(0, y - 1)) * w;
            const uint16_t* r0  = ySpikeClean16.data() + static_cast<size_t>(y) * w;
            const uint16_t* rP1 = ySpikeClean16.data() + static_cast<size_t>(std::min(h - 1, y + 1)) * w;
            uint16_t* dstRow = yDenoised16.data() + static_cast<size_t>(y) * w;

            for (int32_t x = 0; x < w; ++x) {
                const int32_t xm1 = std::max(0, x - 1);
                const int32_t xp1 = std::min(w - 1, x + 1);
                const int32_t yc = r0[x];
                const int32_t yN = rM1[x];
                const int32_t yS = rP1[x];
                const int32_t yW = r0[xm1];
                const int32_t yE = r0[xp1];

                int32_t sigma16 = ySpatialBaseSigma16;
                if (yc < darkKnee16) {
                    sigma16 = (ySpatialBaseSigma16 * 23) / 20;
                } else if (yc > brightKnee16) {
                    sigma16 = (ySpatialBaseSigma16 * 7) / 10;
                }

                // Local directional gradient shrinks bilateral radius & strength on real edges
                const int32_t gradH = std::abs(yE - yW);
                const int32_t gradV = std::abs(yS - yN);
                const int32_t maxGrad = std::max(gradH, gradV);
                const float edgeLo = static_cast<float>(sigma16) * 1.05f;
                const float edgeHi = static_cast<float>(sigma16) * 2.50f;
                const float edgeConf = clampF((static_cast<float>(maxGrad) - edgeLo) / (edgeHi - edgeLo), 0.0f, 1.0f);

                const int32_t effSigma16 = std::max<int32_t>(
                    static_cast<int32_t>(kScale8To16),
                    static_cast<int32_t>(static_cast<float>(sigma16) * (1.0f - 0.55f * edgeConf)));
                const int32_t centerSw = 4 + static_cast<int32_t>(edgeConf * 12.0f + 0.5f);

                int64_t sum = static_cast<int64_t>(yc) * effSigma16 * centerSw;
                int64_t sumW = static_cast<int64_t>(effSigma16) * centerSw;
                auto tap = [&](int32_t v, int32_t sw) {
                    const int32_t d = std::abs(v - yc);
                    if (d < effSigma16) {
                        const int64_t rem = effSigma16 - d;
                        const int64_t wt = ((rem * rem) / effSigma16) * sw;
                        sum += static_cast<int64_t>(v) * wt;
                        sumW += wt;
                    }
                };
                tap(yN, 2);
                tap(yS, 2);
                tap(yW, 2);
                tap(yE, 2);
                // Drop wider diagonal radius on edges so edges remain razor sharp
                if (edgeConf < 0.35f) {
                    tap(rM1[xm1], 1);
                    tap(rM1[xp1], 1);
                    tap(rP1[xm1], 1);
                    tap(rP1[xp1], 1);
                }

                const int32_t filtered = static_cast<int32_t>((sum + (sumW >> 1)) / sumW);
                dstRow[x] = static_cast<uint16_t>(
                    filtered + static_cast<int32_t>(static_cast<float>(yc - filtered) * (0.85f * edgeConf)));
            }
        }
    });

    // Pass B: Base + Detail Decomposition on denoised 16-bit Y
    // 1. Macro illumination Base for highlight-protecting local tone mapping / shadow lift
    int32_t gw = 0;
    int32_t gh = 0;
    const std::vector<uint16_t> macroBase16 = buildSmoothMacroBase16(yDenoised16, w, h, gw, gh);

    float liftGain = clampF(params.shadowLiftStrength, 0.0f, 1.0f) * 0.50f;
    if (params.evOffset < -0.25f) {
        liftGain = std::min(0.45f, liftGain + std::min(0.14f, -params.evOffset * 0.11f));
    }

    std::vector<uint16_t> shadowLut16(65536);
    for (int32_t i = 0; i < 65536; ++i) {
        const float t = static_cast<float>(i) / 65535.0f;
        const float lifted = t + liftGain * std::sqrt(t) * std::pow(1.0f - t, 2.3f);
        shadowLut16[i] = static_cast<uint16_t>(clampF(lifted, 0.0f, 1.0f) * 65535.0f + 0.5f);
    }

    // 2. Halo-free micro-contrast + luma unsharp mask parameters in 16-bit
    const float detailGain = clampF(params.detailBoost, 0.0f, 1.0f);
    const int32_t edgeStop16 = static_cast<int32_t>(18.0f * kScale8To16);
    const int32_t coring16 = static_cast<int32_t>((2.2f + 1.8f * isoScale) * kScale8To16);
    const int32_t overshootCap16 = static_cast<int32_t>(6.0f * kScale8To16);
    const int32_t fineGainQ8 = static_cast<int32_t>(detailGain * 256.0f * 0.95f);
    const int32_t medGainQ8 = static_cast<int32_t>(detailGain * 256.0f * 0.55f);
    const int32_t shadowDetailFloor16 = static_cast<int32_t>(14.0f * kScale8To16);
    const int32_t shadowDetail24_16 = static_cast<int32_t>(24.0f * kScale8To16);
    const int32_t shadowDetailFull16 = static_cast<int32_t>(60.0f * kScale8To16);
    const int32_t edgeNoiseDark16 = static_cast<int32_t>((3.0f + 1.8f * isoScale) * kScale8To16);
    const int32_t edgeNoiseNorm16 = static_cast<int32_t>((2.2f + 1.4f * isoScale) * kScale8To16);
    const int32_t edgeRampSpan16 = static_cast<int32_t>((7.0f + 2.5f * isoScale) * kScale8To16);

    constexpr float kChromaMid16 = 128.0f * (65535.0f / 255.0f);
    constexpr float kInv65535 = 1.0f / 65535.0f;

    parallelForRows(0, h, params.maxThreads, [&](int32_t rStart, int32_t rEnd) {
        for (int32_t y = rStart; y < rEnd; ++y) {
            const int32_t ym2 = std::max(0, y - 2);
            const int32_t ym1 = std::max(0, y - 1);
            const int32_t yp1 = std::min(h - 1, y + 1);
            const int32_t yp2 = std::min(h - 1, y + 2);

            const uint16_t* rM2 = yDenoised16.data() + static_cast<size_t>(ym2) * w;
            const uint16_t* rM1 = yDenoised16.data() + static_cast<size_t>(ym1) * w;
            const uint16_t* r0  = yDenoised16.data() + static_cast<size_t>(y) * w;
            const uint16_t* rP1 = yDenoised16.data() + static_cast<size_t>(yp1) * w;
            const uint16_t* rP2 = yDenoised16.data() + static_cast<size_t>(yp2) * w;

            // Macro base bilinear row indices
            const float gfy = static_cast<float>(y) * 0.125f - 0.5f;
            const int32_t gy0 = clampI32(static_cast<int32_t>(std::floor(gfy)), 0, gh - 1);
            const int32_t gy1 = std::min(gh - 1, gy0 + 1);
            const float gwy1 = clampF(gfy - static_cast<float>(gy0), 0.0f, 1.0f);
            const float gwy0 = 1.0f - gwy1;
            const uint16_t* mgRow0 = macroBase16.data() + static_cast<size_t>(gy0) * gw;
            const uint16_t* mgRow1 = macroBase16.data() + static_cast<size_t>(gy1) * gw;

            // Chroma bilinear row indices
            const float cfy = static_cast<float>(y) * 0.5f - 0.25f;
            const int32_t uy0 = clampI32(static_cast<int32_t>(std::floor(cfy)), 0, ch - 1);
            const int32_t uy1 = std::min(ch - 1, uy0 + 1);
            const float cwy1 = clampF(cfy - static_cast<float>(uy0), 0.0f, 1.0f);
            const float cwy0 = 1.0f - cwy1;
            const size_t uvRow0 = static_cast<size_t>(uy0) * cw;
            const size_t uvRow1 = static_cast<size_t>(uy1) * cw;

            uint8_t* dst = outRgb + static_cast<size_t>(y) * w * outChannels;

            for (int32_t x = 0; x < w; ++x) {
                const int32_t xm2 = std::max(0, x - 2);
                const int32_t xm1 = std::max(0, x - 1);
                const int32_t xp1 = std::min(w - 1, x + 1);
                const int32_t xp2 = std::min(w - 1, x + 2);

                const int32_t yc = r0[x];
                const int32_t yN = rM1[x];
                const int32_t yS = rP1[x];
                const int32_t yW = r0[xm1];
                const int32_t yE = r0[xp1];
                const int32_t yNW = rM1[xm1];
                const int32_t yNE = rM1[xp1];
                const int32_t ySW = rP1[xm1];
                const int32_t ySE = rP1[xp1];

                // Bilateral Base layer (5-tap fine + 5x5 star taps): keeps sharp edges out of Base
                int64_t bSum = static_cast<int64_t>(yc) * edgeStop16;
                int64_t bW = edgeStop16;
                auto addBaseTap = [&](int32_t val, int32_t spatialWeight) {
                    const int32_t diff = std::abs(val - yc);
                    if (diff < edgeStop16) {
                        const int64_t wt = static_cast<int64_t>(edgeStop16 - diff) * spatialWeight;
                        bSum += static_cast<int64_t>(val) * wt;
                        bW += wt;
                    }
                };
                addBaseTap(yN, 2);
                addBaseTap(yS, 2);
                addBaseTap(yW, 2);
                addBaseTap(yE, 2);
                addBaseTap(yNW, 1);
                addBaseTap(yNE, 1);
                addBaseTap(ySW, 1);
                addBaseTap(ySE, 1);
                addBaseTap(rM2[x], 1);
                addBaseTap(rP2[x], 1);
                addBaseTap(r0[xm2], 1);
                addBaseTap(r0[xp2], 1);

                const int32_t baseBilateral = static_cast<int32_t>((bSum + (bW >> 1)) / bW);

                // Fine 3x3 Gaussian detail + edge-aware 5x5 micro-contrast detail
                const int32_t blur3 = (yc * 4 + (yN + yS + yW + yE) * 2 + (yNW + yNE + ySW + ySE) + 8) >> 4;
                const int32_t fineDetail = yc - blur3;
                const int32_t medDetail = yc - baseBilateral;

                // Local illumination Base tone-map: lift Base softly in dark regions while protecting highlights
                const float gfx = static_cast<float>(x) * 0.125f - 0.5f;
                const int32_t gx0 = clampI32(static_cast<int32_t>(std::floor(gfx)), 0, gw - 1);
                const int32_t gx1 = std::min(gw - 1, gx0 + 1);
                const float gwx1 = clampF(gfx - static_cast<float>(gx0), 0.0f, 1.0f);
                const float gwx0 = 1.0f - gwx1;
                const float localIllum16 =
                    (gwx0 * gwy0) * mgRow0[gx0] + (gwx1 * gwy0) * mgRow0[gx1] +
                    (gwx0 * gwy1) * mgRow1[gx0] + (gwx1 * gwy1) * mgRow1[gx1];

                // Blend 70% global tone-mapped base + 30% local-illumination gain (gentle local shadow lift)
                const int32_t globalLifted = shadowLut16[baseBilateral];
                const int32_t localIdx = clampI32(static_cast<int32_t>(localIllum16 + 0.5f), 0, 65535);
                const int32_t localGainNum = shadowLut16[localIdx];
                int32_t liftedBase = globalLifted;
                if (localIdx > 256 && localGainNum > localIdx) {
                    const int64_t scaled = (static_cast<int64_t>(baseBilateral) * localGainNum) / localIdx;
                    const int32_t localLifted = clampI32(static_cast<int32_t>(scaled), 0, 65535);
                    liftedBase = (globalLifted * 7 + localLifted * 3 + 5) / 10;
                }

                // Keep subtle edge sharpening active down to Y=24 with gradient/edge gating (no flat-noise boost)
                int32_t toneScaleQ8 = 256;
                if (yc <= shadowDetailFloor16) {
                    toneScaleQ8 = 0;
                } else if (yc < shadowDetail24_16) {
                    toneScaleQ8 = ((yc - shadowDetailFloor16) * 112) / (shadowDetail24_16 - shadowDetailFloor16);
                } else if (yc < shadowDetailFull16) {
                    toneScaleQ8 = 112 + ((yc - shadowDetail24_16) * 144) / (shadowDetailFull16 - shadowDetail24_16);
                } else if (yc > 58000) {
                    toneScaleQ8 = std::max(0, ((65535 - yc) * 256) / 7535);
                }

                const int32_t gradH = std::abs(yE - yW);
                const int32_t gradV = std::abs(yS - yN);
                const int32_t gradD1 = std::abs(ySE - yNW);
                const int32_t gradD2 = std::abs(ySW - yNE);
                const int32_t edgeMag16 = std::max({gradH, gradV, (gradD1 * 3) >> 2, (gradD2 * 3) >> 2});
                const int32_t edgeNoiseFloor16 = (yc < shadowDetailFull16) ? edgeNoiseDark16 : edgeNoiseNorm16;
                int32_t edgeGateQ8 = 0;
                if (edgeMag16 > edgeNoiseFloor16) {
                    edgeGateQ8 = std::min(256, ((edgeMag16 - edgeNoiseFloor16) * 256) / edgeRampSpan16);
                }
                if (yc >= shadowDetailFull16 && edgeMag16 > (edgeNoiseFloor16 >> 1)) {
                    edgeGateQ8 = std::max(edgeGateQ8, 64);
                }
                const int32_t effCoring16 = (coring16 * (256 - (edgeGateQ8 >> 1))) >> 8;

                int32_t detailBoost16 = 0;
                const int32_t absFine = std::abs(fineDetail);
                if (absFine > effCoring16) {
                    const int32_t cored = (fineDetail > 0) ? (fineDetail - effCoring16) : (fineDetail + effCoring16);
                    detailBoost16 += ((cored * fineGainQ8) >> 8);
                }
                const int32_t absMed = std::abs(medDetail);
                if (absMed > effCoring16) {
                    const int32_t cored = (medDetail > 0) ? (medDetail - effCoring16) : (medDetail + effCoring16);
                    detailBoost16 += ((cored * medGainQ8) >> 8);
                }
                detailBoost16 = (((detailBoost16 * toneScaleQ8) >> 8) * edgeGateQ8) >> 8;

                // Recombine lifted Base + boosted Detail, clamped to local neighborhood min/max (zero ringing)
                const int32_t baseShift = liftedBase - baseBilateral;
                int32_t nMin = std::min({yc, yN, yS, yW, yE, yNW, yNE, ySW, ySE});
                int32_t nMax = std::max({yc, yN, yS, yW, yE, yNW, yNE, ySW, ySE});
                const int32_t clampLo = std::max(0, nMin + baseShift - overshootCap16);
                const int32_t clampHi = std::min(65535, nMax + baseShift + overshootCap16);

                const int32_t finalY16 = clampI32(liftedBase + medDetail + detailBoost16, clampLo, clampHi);
                const float yVal = static_cast<float>(finalY16) * kInv65535;

                // Bilinear upsample of edge-cleaned 16-bit chroma
                const float cfx = static_cast<float>(x) * 0.5f - 0.25f;
                const int32_t ux0 = clampI32(static_cast<int32_t>(std::floor(cfx)), 0, cw - 1);
                const int32_t ux1 = std::min(cw - 1, ux0 + 1);
                const float cwx1 = clampF(cfx - static_cast<float>(ux0), 0.0f, 1.0f);
                const float cwx0 = 1.0f - cwx1;

                const float w00 = cwx0 * cwy0;
                const float w10 = cwx1 * cwy0;
                const float w01 = cwx0 * cwy1;
                const float w11 = cwx1 * cwy1;

                const float u16 = w00 * mergedU16[uvRow0 + ux0] + w10 * mergedU16[uvRow0 + ux1] +
                                  w01 * mergedU16[uvRow1 + ux0] + w11 * mergedU16[uvRow1 + ux1];
                const float v16 = w00 * mergedV16[uvRow0 + ux0] + w10 * mergedV16[uvRow0 + ux1] +
                                  w01 * mergedV16[uvRow1 + ux0] + w11 * mergedV16[uvRow1 + ux1];

                // Smooth shadow chroma desaturation: gently fade U/V toward neutral 128 when Y < 28
                const float yOut255 = yVal * 255.0f;
                const float tChroma = clampF((yOut255 - 4.0f) / 24.0f, 0.0f, 1.0f);
                const float shadowChromaScale = tChroma * tChroma * (3.0f - 2.0f * tChroma);

                const float cb = (u16 - kChromaMid16) * kInv65535 * shadowChromaScale;
                const float cr = (v16 - kChromaMid16) * kInv65535 * shadowChromaScale;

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
