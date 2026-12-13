#pragma once

#include <cstdint>

namespace cineframe {

// Pure C++17 core entry point (no Android headers)
inline int32_t selfTestAdd(int32_t a, int32_t b) {
    return a + b;
}

}  // namespace cineframe
