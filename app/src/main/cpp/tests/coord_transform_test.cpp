#include "../coord_transform.h"

#include <cmath>
#include <cstdlib>
#include <iostream>
#include <string>

using touchmux::AxisBounds;
using touchmux::logicalToRawCoords;
using touchmux::rawToLogicalCoords;

namespace {

int gFailures = 0;

void expectNearFloat(float actual, float expected, float eps, const std::string& label) {
    if (std::fabs(actual - expected) > eps) {
        std::cerr << "[FAIL] " << label << ": expected=" << expected << ", actual=" << actual
                  << " (eps=" << eps << ")\n";
        ++gFailures;
    }
}

void expectNearInt(int32_t actual, int32_t expected, int32_t eps, const std::string& label) {
    if (std::abs(actual - expected) > eps) {
        std::cerr << "[FAIL] " << label << ": expected=" << expected << ", actual=" << actual
                  << " (eps=" << eps << ")\n";
        ++gFailures;
    }
}

void testAllRotationsRoundTrip(const AxisBounds& absX,
                               const AxisBounds& absY,
                               int portraitW,
                               int portraitH,
                               const std::string& tag) {
    const float sampleUs[] = {0.0f, 0.15f, 0.5f, 0.78f, 1.0f};
    const float sampleVs[] = {0.0f, 0.25f, 0.5f, 0.85f, 1.0f};

    for (int rot = 0; rot <= 3; ++rot) {
        const int dispW = (rot == 1 || rot == 3) ? portraitH : portraitW;
        const int dispH = (rot == 1 || rot == 3) ? portraitW : portraitH;
        for (float u : sampleUs) {
            for (float v : sampleVs) {
                const float lx = u * static_cast<float>(dispW - 1);
                const float ly = v * static_cast<float>(dispH - 1);
                int32_t rx = 0;
                int32_t ry = 0;
                logicalToRawCoords(absX, absY, dispW, dispH, rot, lx, ly, rx, ry);

                if (rx < absX.minimum || rx > absX.maximum || ry < absY.minimum || ry > absY.maximum) {
                    std::cerr << "[FAIL] " << tag << " rot=" << rot << " out of raw bounds\n";
                    ++gFailures;
                }

                float backLx = 0.0f;
                float backLy = 0.0f;
                rawToLogicalCoords(absX, absY, dispW, dispH, rot, rx, ry, backLx, backLy);
                expectNearFloat(backLx, lx, 1.0f, tag + " rot=" + std::to_string(rot) + " roundTripX");
                expectNearFloat(backLy, ly, 1.0f, tag + " rot=" + std::to_string(rot) + " roundTripY");
            }
        }
    }
}

void testExactRotationCorners() {
    const AxisBounds absX{0, 1000};
    const AxisBounds absY{0, 2000};
    int32_t rx = 0;
    int32_t ry = 0;

    // ROTATION_0: (0,0) -> (0,0), (maxX,0) -> (1000,0)
    logicalToRawCoords(absX, absY, 1080, 2400, 0, 0.0f, 0.0f, rx, ry);
    expectNearInt(rx, 0, 0, "rot0 top-left rx");
    expectNearInt(ry, 0, 0, "rot0 top-left ry");

    // ROTATION_90: uRaw = 1 - v, vRaw = u
    // Logical top-left (u=0, v=0) -> uRaw=1, vRaw=0 -> (1000, 0)
    logicalToRawCoords(absX, absY, 2400, 1080, 1, 0.0f, 0.0f, rx, ry);
    expectNearInt(rx, 1000, 0, "rot90 top-left rx");
    expectNearInt(ry, 0, 0, "rot90 top-left ry");

    // Logical top-right (u=1, v=0) -> uRaw=1, vRaw=1 -> (1000, 2000)
    logicalToRawCoords(absX, absY, 2400, 1080, 1, 2399.0f, 0.0f, rx, ry);
    expectNearInt(rx, 1000, 0, "rot90 top-right rx");
    expectNearInt(ry, 2000, 0, "rot90 top-right ry");

    // ROTATION_180: (0,0) -> (1000, 2000)
    logicalToRawCoords(absX, absY, 1080, 2400, 2, 0.0f, 0.0f, rx, ry);
    expectNearInt(rx, 1000, 0, "rot180 top-left rx");
    expectNearInt(ry, 2000, 0, "rot180 top-left ry");

    // ROTATION_270: uRaw = v, vRaw = 1 - u
    // Logical top-left (u=0, v=0) -> uRaw=0, vRaw=1 -> (0, 2000)
    logicalToRawCoords(absX, absY, 2400, 1080, 3, 0.0f, 0.0f, rx, ry);
    expectNearInt(rx, 0, 0, "rot270 top-left rx");
    expectNearInt(ry, 2000, 0, "rot270 top-left ry");
}

void testClampingOutOfBoundsInputs() {
    const AxisBounds absX{100, 4100};
    const AxisBounds absY{50, 8050};
    int32_t rx = 0;
    int32_t ry = 0;

    logicalToRawCoords(absX, absY, 1080, 2400, 0, -500.0f, 99999.0f, rx, ry);
    expectNearInt(rx, 100, 0, "clamp min rx");
    expectNearInt(ry, 8050, 0, "clamp max ry");

    float lx = 0.0f;
    float ly = 0.0f;
    rawToLogicalCoords(absX, absY, 1080, 2400, 0, -999, 999999, lx, ly);
    expectNearFloat(lx, 0.0f, 1e-4f, "clamp min lx");
    expectNearFloat(ly, 2399.0f, 1e-4f, "clamp max ly");
}

}  // namespace

int main() {
    testExactRotationCorners();
    testClampingOutOfBoundsInputs();
    testAllRotationsRoundTrip(AxisBounds{0, 10799}, AxisBounds{0, 23999}, 1080, 2400, "phone_10x");
    testAllRotationsRoundTrip(AxisBounds{0, 32767}, AxisBounds{0, 32767}, 2136, 3200, "tablet_15bit");
    testAllRotationsRoundTrip(AxisBounds{120, 4215}, AxisBounds{64, 8255}, 1440, 3120, "offset_panel");

    if (gFailures > 0) {
        std::cerr << "coord_transform_test FAILED with " << gFailures << " failure(s).\n";
        return 1;
    }
    std::cout << "coord_transform_test PASSED (all rotation, offset, clamping, and round-trip assertions).\n";
    return 0;
}
