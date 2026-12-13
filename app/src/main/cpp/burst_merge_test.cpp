#include "burst_merge_core.hpp"

#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>
#include <vector>

namespace {

struct BurstMetadata {
    int width = 0;
    int height = 0;
    int iso = 100;
    int frameCount = 0;
    int burstEvIndex = 0;
    float evStep = 0.1f;
    int refIdx = 0;
};

bool parseMetadata(const std::string& path, BurstMetadata& meta) {
    std::ifstream in(path);
    if (!in) return false;
    std::string line;
    while (std::getline(in, line)) {
        const size_t eq = line.find('=');
        if (eq == std::string::npos) continue;
        const std::string k = line.substr(0, eq);
        const std::string v = line.substr(eq + 1);
        if (k == "width") meta.width = std::stoi(v);
        else if (k == "height") meta.height = std::stoi(v);
        else if (k == "frameCount") meta.frameCount = std::stoi(v);
        else if (k == "burstEvIndex") meta.burstEvIndex = std::stoi(v);
        else if (k == "evStep") meta.evStep = std::stof(v);
        else if (k == "refIdx") meta.refIdx = std::stoi(v);
        else if (k.rfind("frame_0 ", 0) == 0 || k == "frame_0") {
            // Line format: frame_0 ts=... iso=301 expNs=... lapVar=...
        }
        if (line.rfind("frame_0 ", 0) == 0) {
            const size_t isoPos = line.find("iso=");
            if (isoPos != std::string::npos) {
                meta.iso = std::stoi(line.substr(isoPos + 4));
            }
        }
    }
    return meta.width > 0 && meta.height > 0 && meta.frameCount > 0;
}

bool loadRawYuv(const std::string& path, size_t expectedBytes, std::vector<uint8_t>& out) {
    std::ifstream in(path, std::ios::binary);
    if (!in) return false;
    out.resize(expectedBytes);
    in.read(reinterpret_cast<char*>(out.data()), static_cast<std::streamsize>(expectedBytes));
    return static_cast<size_t>(in.gcount()) == expectedBytes;
}

bool writePpm(const std::string& path, const uint8_t* rgb, int w, int h) {
    std::ofstream out(path, std::ios::binary);
    if (!out) return false;
    out << "P6\n" << w << " " << h << "\n255\n";
    out.write(reinterpret_cast<const char*>(rgb), static_cast<std::streamsize>(w) * h * 3);
    return out.good();
}

double computeRgbNoiseProxy(const uint8_t* rgb, int w, int h) {
    // High-pass residual MAD on center patch luma (measures pixel-level noise + micro-detail)
    const int x0 = w / 4;
    const int x1 = (3 * w) / 4;
    const int y0 = h / 4;
    const int y1 = (3 * h) / 4;
    double sum = 0.0;
    int64_t cnt = 0;
    auto lumaAt = [&](int x, int y) -> double {
        const size_t i = (static_cast<size_t>(y) * w + x) * 3;
        return 0.299 * rgb[i] + 0.587 * rgb[i + 1] + 0.114 * rgb[i + 2];
    };
    for (int y = y0; y < y1; y += 2) {
        for (int x = x0; x < x1; x += 2) {
            const double c = lumaAt(x, y);
            const double avg4 = 0.25 * (lumaAt(x - 1, y) + lumaAt(x + 1, y) + lumaAt(x, y - 1) + lumaAt(x, y + 1));
            sum += std::abs(c - avg4);
            ++cnt;
        }
    }
    return cnt > 0 ? sum / static_cast<double>(cnt) : 0.0;
}

double computeColorTintDelta(const uint8_t* rgb, int w, int h) {
    double sumR = 0.0, sumG = 0.0, sumB = 0.0;
    int64_t cnt = 0;
    for (int y = 0; y < h; y += 4) {
        for (int x = 0; x < w; x += 4) {
            const size_t i = (static_cast<size_t>(y) * w + x) * 3;
            sumR += rgb[i];
            sumG += rgb[i + 1];
            sumB += rgb[i + 2];
            ++cnt;
        }
    }
    const double mr = sumR / cnt;
    const double mg = sumG / cnt;
    const double mb = sumB / cnt;
    return std::abs(mg - 0.5 * (mr + mb));
}

bool runSyntheticSelfTests() {
    const int w = 128;
    const int h = 128;
    const int cw = w / 2;
    const int ch = h / 2;
    const size_t ySz = w * h;
    const size_t uvSz = cw * ch;

    // 1. Neutral grey tint check (Y=128, U=128, V=128 -> R == G == B)
    std::vector<uint8_t> gy(ySz, 128), gu(uvSz, 128), gv(uvSz, 128);
    std::vector<cineframe::YuvFrameView> greyFrames = {{gy.data(), gu.data(), gv.data(), w, h}};
    std::vector<uint8_t> greyRgb(w * h * 3);
    cineframe::BurstMergeParams gp;
    gp.iso = 100;
    gp.shadowLiftStrength = 0.25f;
    gp.detailBoost = 0.45f;
    assert(cineframe::mergeBurstToRgb(greyFrames, gp, greyRgb.data(), 3, nullptr));
    for (size_t i = 0; i < greyRgb.size(); i += 3) {
        if (greyRgb[i] != greyRgb[i + 1] || greyRgb[i + 1] != greyRgb[i + 2]) {
            std::cerr << "FAIL: neutral grey produced tint\n";
            return false;
        }
    }

    // 2. Shifted static alignment + moving object ghost rejection check
    std::vector<std::vector<uint8_t>> ys(4, std::vector<uint8_t>(ySz, 60));
    std::vector<std::vector<uint8_t>> us(4, std::vector<uint8_t>(uvSz, 128));
    std::vector<std::vector<uint8_t>> vs(4, std::vector<uint8_t>(uvSz, 128));
    for (int f = 0; f < 4; ++f) {
        // Global camera shake shift on alternate frames (up to +-12 px) to test pyramid alignment
        const int shiftX = (f == 0) ? 0 : (f * 3 - 5);
        const int shiftY = (f == 0) ? 0 : (2 - f * 2);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                const int sx = x - shiftX;
                const int sy = y - shiftY;
                // High-contrast static vertical stripe texture in center-right so f=0 is sharpest
                int base = (sx >= 64 && sx < 104 && ((sx / 2) & 1)) ? 160 : 50;
                if (f > 0 && sx >= 64 && sx < 104) {
                    // Slightly softer alternate frames so f=0 deterministically wins ref selection
                    base = (base == 160) ? 130 : 60;
                }
                const int noise = (((sx * 37 + sy * 91 + f * 53) & 7) - 3);
                ys[f][y * w + x] = static_cast<uint8_t>(std::max(0, std::min(255, base + noise)));
            }
        }
        // Moving bright "hand" only in frames 1..3 inside left dark area [8..44, 12..44]
        if (f > 0) {
            for (int y = 12; y < 44; ++y) {
                for (int x = 8 + f * 3; x < 36 + f * 3; ++x) {
                    ys[f][y * w + x] = 220;
                }
            }
        }
    }
    std::vector<cineframe::YuvFrameView> synFrames;
    for (int f = 0; f < 4; ++f) {
        synFrames.push_back({ys[f].data(), us[f].data(), vs[f].data(), w, h});
    }
    std::vector<uint8_t> synOut(w * h * 3);
    cineframe::BurstMergeParams sp;
    sp.iso = 400;
    sp.shadowLiftStrength = 0.0f;
    sp.detailBoost = 0.0f;
    cineframe::BurstMergeStats stats;
    assert(cineframe::mergeBurstToRgb(synFrames, sp, synOut.data(), 3, &stats));
    assert(stats.refIndex == 0);
    // Inside ref dark region [12..40, 12..44], output must stay dark (~50), zero bright ghost (>90)
    for (int y = 12; y < 44; ++y) {
        for (int x = 12; x < 40; ++x) {
            const uint8_t r = synOut[(y * w + x) * 3];
            if (r > 90) {
                std::cerr << "FAIL: ghost leaked at (" << x << "," << y << ") val=" << static_cast<int>(r) << "\n";
                return false;
            }
        }
    }
    std::cout << "Self-tests PASS: neutral tint=0, refIndex=0, motion rejected="
              << (stats.rejectedTileFraction * 100.0) << "%\n";

    // 3. Dark black surface hot RGB dot suppression + Y<28 chroma desaturation
    std::vector<uint8_t> dkY(ySz, 10), dkU(uvSz, 128), dkV(uvSz, 128);
    // Inject isolated hot Y spike + saturated RGB chroma spikes on black background
    dkY[64 * w + 64] = 180;
    dkU[32 * cw + 32] = 240;
    dkV[32 * cw + 32] = 20;
    dkU[16 * cw + 16] = 200;
    dkV[16 * cw + 16] = 210;
    std::vector<cineframe::YuvFrameView> dkFrames = {{dkY.data(), dkU.data(), dkV.data(), w, h}};
    std::vector<uint8_t> dkRgb(w * h * 3);
    cineframe::BurstMergeParams dp;
    dp.iso = 1600;
    dp.shadowLiftStrength = 0.0f;
    dp.detailBoost = 0.45f;
    assert(cineframe::mergeBurstToRgb(dkFrames, dp, dkRgb.data(), 3, nullptr));
    for (int y = 4; y < h - 4; ++y) {
        for (int x = 4; x < w - 4; ++x) {
            const size_t i = (static_cast<size_t>(y) * w + x) * 3;
            const int maxC = std::max({dkRgb[i], dkRgb[i + 1], dkRgb[i + 2]});
            const int minC = std::min({dkRgb[i], dkRgb[i + 1], dkRgb[i + 2]});
            if (maxC > 22 || (maxC - minC) > 3) {
                std::cerr << "FAIL: RGB dot survived on black at (" << x << "," << y
                          << ") rgb=(" << int(dkRgb[i]) << "," << int(dkRgb[i + 1]) << "," << int(dkRgb[i + 2]) << ")\n";
                return false;
            }
        }
    }

    // 4. Dark-room edge sharpness at Y=24..50 (vertical edge at x=64 must remain sharp, not blurred)
    std::vector<uint8_t> edY(ySz, 24), edU(uvSz, 128), edV(uvSz, 128);
    for (int y = 0; y < h; ++y) {
        for (int x = 64; x < w; ++x) {
            edY[y * w + x] = 48;
        }
    }
    std::vector<cineframe::YuvFrameView> edFrames = {{edY.data(), edU.data(), edV.data(), w, h}};
    std::vector<uint8_t> edRgb(w * h * 3);
    assert(cineframe::mergeBurstToRgb(edFrames, dp, edRgb.data(), 3, nullptr));
    const int leftEdge = edRgb[(64 * w + 63) * 3];
    const int rightEdge = edRgb[(64 * w + 64) * 3];
    if (rightEdge - leftEdge < 20) {
        std::cerr << "FAIL: dark edge blurred at Y=24..48 delta=" << (rightEdge - leftEdge) << "\n";
        return false;
    }
    std::cout << "Dark-room self-tests PASS: black dots killed, dark edge delta="
              << (rightEdge - leftEdge) << "\n";
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    if (!runSyntheticSelfTests()) return 1;

    if (argc < 2) {
        std::cout << "Usage: " << argv[0] << " <burst_dir>\n";
        return 0;
    }

    const std::string dir = argv[1];
    BurstMetadata meta;
    if (!parseMetadata(dir + "/metadata.txt", meta)) {
        std::cerr << "Failed to parse " << dir << "/metadata.txt\n";
        return 1;
    }

    const size_t yLen = static_cast<size_t>(meta.width) * meta.height;
    const size_t cw = (meta.width + 1) / 2;
    const size_t ch = (meta.height + 1) / 2;
    const size_t uvLen = cw * ch;
    const size_t frameBytes = yLen + 2 * uvLen;

    std::vector<std::vector<uint8_t>> rawFrames(meta.frameCount);
    std::vector<cineframe::YuvFrameView> views(meta.frameCount);
    for (int i = 0; i < meta.frameCount; ++i) {
        const std::string fpath = dir + "/frame_" + std::to_string(i) + ".yuv";
        if (!loadRawYuv(fpath, frameBytes, rawFrames[i])) {
            std::cerr << "Failed to load " << fpath << "\n";
            return 1;
        }
        const uint8_t* base = rawFrames[i].data();
        views[i] = {base, base + yLen, base + yLen + uvLen, meta.width, meta.height};
    }

    std::vector<uint8_t> mergedRgb(static_cast<size_t>(meta.width) * meta.height * 3);
    cineframe::BurstMergeParams params;
    params.iso = meta.iso;
    params.shadowLiftStrength = 0.25f;
    params.evOffset = static_cast<float>(meta.burstEvIndex) * meta.evStep;
    params.maxThreads = 4;

    cineframe::BurstMergeStats stats;
    const auto t0 = std::chrono::steady_clock::now();
    const bool ok = cineframe::mergeBurstToRgb(views, params, mergedRgb.data(), 3, &stats);
    const auto t1 = std::chrono::steady_clock::now();
    if (!ok) {
        std::cerr << "mergeBurstToRgb failed\n";
        return 1;
    }
    const double mergeMs = std::chrono::duration<double, std::milli>(t1 - t0).count();

    // Also export unmerged reference RGB (same 16-bit curve off/on comparison) for A/B inspection
    std::vector<uint8_t> singleRefRgb(static_cast<size_t>(meta.width) * meta.height * 3);
    cineframe::BurstMergeParams refParams = params;
    refParams.shadowLiftStrength = 0.0f;
    refParams.detailBoost = 0.0f;
    refParams.evOffset = 0.0f;
    cineframe::mergeBurstToRgb({views[stats.refIndex]}, refParams, singleRefRgb.data(), 3, nullptr);

    const double singleNoise = computeRgbNoiseProxy(singleRefRgb.data(), meta.width, meta.height);
    const double mergedNoise = computeRgbNoiseProxy(mergedRgb.data(), meta.width, meta.height);
    const double singleTint = computeColorTintDelta(singleRefRgb.data(), meta.width, meta.height);
    const double mergedTint = computeColorTintDelta(mergedRgb.data(), meta.width, meta.height);

    const std::string refPpm = dir + "/ref_single.ppm";
    const std::string mergedPpm = dir + "/merged.ppm";
    if (!writePpm(refPpm, singleRefRgb.data(), meta.width, meta.height) ||
        !writePpm(mergedPpm, mergedRgb.data(), meta.width, meta.height)) {
        std::cerr << "Failed writing output PPMs\n";
        return 1;
    }

    std::cout << "Burst: " << meta.width << "x" << meta.height
              << " frames=" << stats.usedFrames
              << " iso=" << meta.iso
              << " ev=" << params.evOffset << "\n";
    std::cout << "Ref index: " << stats.refIndex << " (sharpness=";
    for (size_t i = 0; i < stats.sharpnessScores.size(); ++i) {
        if (i > 0) std::cout << ",";
        std::cout << stats.sharpnessScores[i];
    }
    std::cout << ")\n";
    std::cout << "Merge time: " << mergeMs << " ms\n";
    std::cout << "Tile stats: meanWeight=" << stats.meanTileWeight
              << " rejectedPct=" << (stats.rejectedTileFraction * 100.0) << "%\n";
    std::cout << "Noise proxy (lower=cleaner): single=" << singleNoise
              << " merged=" << mergedNoise << "\n";
    std::cout << "Green/purple tint delta: single=" << singleTint
              << " merged=" << mergedTint << "\n";
    std::cout << "Outputs: " << refPpm << " , " << mergedPpm << "\n";
    return 0;
}
