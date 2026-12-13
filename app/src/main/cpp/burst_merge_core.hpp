#pragma once

#include <cstdint>
#include <vector>

namespace cineframe {

struct YuvFrameView {
    const uint8_t* y = nullptr;  // Tightly packed width * height
    const uint8_t* u = nullptr;  // Tightly packed ((width + 1) / 2) * ((height + 1) / 2)
    const uint8_t* v = nullptr;  // Tightly packed ((width + 1) / 2) * ((height + 1) / 2)
    int32_t width = 0;
    int32_t height = 0;
};

struct BurstMergeParams {
    int32_t iso = 100;
    float shadowLiftStrength = 0.25f;  // 0..1 soft 16-bit shadow lift on Base layer (highlights protected)
    float detailBoost = 0.45f;         // 0..1 halo-free micro-contrast & unsharp boost on Detail layer
    float evOffset = 0.0f;             // Negative if burst captured under-exposed (e.g. -1 EV)
    int32_t maxThreads = 4;
};

struct BurstMergeStats {
    int32_t refIndex = 0;
    int32_t usedFrames = 1;
    std::vector<double> sharpnessScores;
    double meanTileWeight = 0.0;
    double rejectedTileFraction = 0.0;
};

// Minimal Step 1 JNI round-trip self-test
inline int32_t selfTestAdd(int32_t a, int32_t b) {
    return a + b;
}

// Picks the sharpest frame among the first min(3, frames.size()) via Y Laplacian variance.
int32_t selectReferenceFrame(const std::vector<YuvFrameView>& frames,
                             std::vector<double>* outScores = nullptr);

// Pure C++17 burst merge:
// 1. Sharpest reference from first 3 frames (Y Laplacian variance)
// 2. 4-level image pyramid + 32x32 overlapping tile alignment
// 3. ISO-scaled tile weighting, raised-cosine blend, and motion rejection to reference
// 4. 16-bit highlight-protecting shadow lift
// 5. Full-range BT.601 YUV -> RGB/RGBA conversion (outChannels must be 3 or 4)
bool mergeBurstToRgb(const std::vector<YuvFrameView>& frames,
                     const BurstMergeParams& params,
                     uint8_t* outRgb,
                     int32_t outChannels,
                     BurstMergeStats* outStats = nullptr);

}  // namespace cineframe
