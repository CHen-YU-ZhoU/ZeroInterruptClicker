#ifndef ZERO_INTERRUPT_COORD_TRANSFORM_H
#define ZERO_INTERRUPT_COORD_TRANSFORM_H

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace touchmux {

struct AxisBounds {
    int32_t minimum = 0;
    int32_t maximum = 0;
};

template <typename T>
inline T clampVal(T v, T lo, T hi) {
    return (v < lo) ? lo : (v > hi ? hi : v);
}

inline void logicalToRawCoords(const AxisBounds& absX,
                               const AxisBounds& absY,
                               int dispW,
                               int dispH,
                               int rotation,
                               float lx,
                               float ly,
                               int32_t& outRx,
                               int32_t& outRy) {
    const float maxDispX = static_cast<float>(std::max(1, dispW - 1));
    const float maxDispY = static_cast<float>(std::max(1, dispH - 1));
    const float u = clampVal(lx / maxDispX, 0.0f, 1.0f);
    const float v = clampVal(ly / maxDispY, 0.0f, 1.0f);

    float uRaw = u;
    float vRaw = v;
    switch (rotation) {
        case 1:  // Surface.ROTATION_90
            uRaw = 1.0f - v;
            vRaw = u;
            break;
        case 2:  // Surface.ROTATION_180
            uRaw = 1.0f - u;
            vRaw = 1.0f - v;
            break;
        case 3:  // Surface.ROTATION_270
            uRaw = v;
            vRaw = 1.0f - u;
            break;
        default: // Surface.ROTATION_0
            uRaw = u;
            vRaw = v;
            break;
    }

    const int64_t spanX = static_cast<int64_t>(absX.maximum) - absX.minimum;
    const int64_t spanY = static_cast<int64_t>(absY.maximum) - absY.minimum;
    const int32_t rx = absX.minimum + static_cast<int32_t>(std::llround(uRaw * static_cast<double>(spanX)));
    const int32_t ry = absY.minimum + static_cast<int32_t>(std::llround(vRaw * static_cast<double>(spanY)));

    outRx = clampVal(rx, absX.minimum, absX.maximum);
    outRy = clampVal(ry, absY.minimum, absY.maximum);
}

inline void rawToLogicalCoords(const AxisBounds& absX,
                               const AxisBounds& absY,
                               int dispW,
                               int dispH,
                               int rotation,
                               int32_t rx,
                               int32_t ry,
                               float& outLx,
                               float& outLy) {
    const int64_t spanX = std::max<int64_t>(1, static_cast<int64_t>(absX.maximum) - absX.minimum);
    const int64_t spanY = std::max<int64_t>(1, static_cast<int64_t>(absY.maximum) - absY.minimum);
    const float uRaw = clampVal(static_cast<float>(rx - absX.minimum) / static_cast<float>(spanX), 0.0f, 1.0f);
    const float vRaw = clampVal(static_cast<float>(ry - absY.minimum) / static_cast<float>(spanY), 0.0f, 1.0f);

    float u = uRaw;
    float v = vRaw;
    switch (rotation) {
        case 1:  // Inverse of ROTATION_90 (uRaw = 1 - v, vRaw = u)
            u = vRaw;
            v = 1.0f - uRaw;
            break;
        case 2:  // Inverse of ROTATION_180 (uRaw = 1 - u, vRaw = 1 - v)
            u = 1.0f - uRaw;
            v = 1.0f - vRaw;
            break;
        case 3:  // Inverse of ROTATION_270 (uRaw = v, vRaw = 1 - u)
            u = 1.0f - vRaw;
            v = uRaw;
            break;
        default: // ROTATION_0
            u = uRaw;
            v = vRaw;
            break;
    }

    const float maxDispX = static_cast<float>(std::max(1, dispW - 1));
    const float maxDispY = static_cast<float>(std::max(1, dispH - 1));
    outLx = clampVal(u * maxDispX, 0.0f, maxDispX);
    outLy = clampVal(v * maxDispY, 0.0f, maxDispY);
}

}  // namespace touchmux

#endif  // ZERO_INTERRUPT_COORD_TRANSFORM_H
