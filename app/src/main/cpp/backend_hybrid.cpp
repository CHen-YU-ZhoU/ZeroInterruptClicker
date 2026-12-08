#include "touch_mux_internal.h"

namespace touchmux {

void TouchMuxEngine::emitHybridAction(int64_t downTimeMs, int64_t eventTimeMs, int32_t action) {
    const int32_t count = static_cast<int32_t>(std::min<size_t>(hybridReported_.size(), kMaxUinputSlots));
    if (count <= 0) return;

    for (int32_t i = 0; i < count; ++i) {
        const auto& p = hybridReported_[i];
        hybridTmpIds_[i] = p.pointerId;
        hybridTmpXs_[i] = p.x;
        hybridTmpYs_[i] = p.y;
        hybridTmpPressures_[i] = p.pressure;
        hybridTmpSizes_[i] = p.size;
    }

    std::lock_guard<std::mutex> lock(callbackMutex_);
    if (callbacks_.onHybridMotionFrame) {
        callbacks_.onHybridMotionFrame(
            downTimeMs,
            eventTimeMs,
            action,
            count,
            hybridTmpIds_,
            hybridTmpXs_,
            hybridTmpYs_,
            hybridTmpPressures_,
            hybridTmpSizes_
        );
    }
}

void TouchMuxEngine::flushHybridFrame() {
    if (!hybridDirty_) return;
    hybridDirty_ = false;

    const int64_t eventTimeMs = nowMonotonicNs() / 1000000LL;

    auto calcNormalizedPressure = [this](int slot) -> float {
        if (!deviceDesc_.hasPressure) return 0.16f;
        int64_t span = static_cast<int64_t>(deviceDesc_.absPressure.maximum) - deviceDesc_.absPressure.minimum;
        if (span <= 0) return 0.16f;
        double v = static_cast<double>(muxSlots_[slot].pressure - deviceDesc_.absPressure.minimum) /
                   static_cast<double>(span);
        return static_cast<float>(std::clamp(v, 0.05, 1.0));
    };

    auto calcNormalizedSize = [this](int slot) -> float {
        if (!deviceDesc_.hasTouchMajor) return 0.16f;
        int64_t span = static_cast<int64_t>(deviceDesc_.absTouchMajor.maximum) - deviceDesc_.absTouchMajor.minimum;
        if (span <= 0) return 0.16f;
        double v = static_cast<double>(muxSlots_[slot].major - deviceDesc_.absTouchMajor.minimum) /
                   static_cast<double>(span);
        return static_cast<float>(std::clamp(v, 0.04, 1.0));
    };

    auto slotToCoords = [this](int slot, float& outLx, float& outLy) {
        if (muxSlots_[slot].hasExactLogical) {
            outLx = muxSlots_[slot].exactLogicalX;
            outLy = muxSlots_[slot].exactLogicalY;
        } else {
            rawToLogical(muxSlots_[slot].rawX, muxSlots_[slot].rawY, outLx, outLy);
        }
    };

    // Step 1: Lift any previously reported slot that is now FREE or changed trackingId
    for (size_t idx = 0; idx < hybridReported_.size();) {
        const int s = hybridReported_[idx].muxSlot;
        const bool stillSame = (s >= 0 && s < kMaxUinputSlots &&
                                muxSlots_[s].owner != SlotOwner::FREE &&
                                muxSlots_[s].trackingId == hybridReported_[idx].trackingId);
        if (!stillSame) {
            if (hybridReported_.size() == 1) {
                emitHybridAction(hybridDownTimeMs_, eventTimeMs, kAndroidActionUp);
                hybridReported_.clear();
                hybridDownTimeMs_ = 0;
            } else {
                const int32_t ptrIdx = static_cast<int32_t>(idx);
                const int32_t action = kAndroidActionPointerUp | (ptrIdx << kAndroidActionPointerIndexShift);
                emitHybridAction(hybridDownTimeMs_, eventTimeMs, action);
                hybridReported_.erase(hybridReported_.begin() + static_cast<std::ptrdiff_t>(idx));
            }
        } else {
            ++idx;
        }
    }

    // Step 2: Detect newly active slots not yet in hybridReported_
    for (int s = 0; s < kMaxUinputSlots; ++s) {
        if (muxSlots_[s].owner == SlotOwner::FREE) continue;
        bool alreadyDown = false;
        for (const auto& rp : hybridReported_) {
            if (rp.muxSlot == s) {
                alreadyDown = true;
                break;
            }
        }
        if (alreadyDown) continue;
        if (hybridReported_.size() >= static_cast<size_t>(kMaxUinputSlots)) continue;

        // Allocate lowest free Android pointerId (0..9 first, matching InputReader TouchInputMapper)
        // so game engines with 10-touch caps (e.g. UE4 Touch1..Touch10) never drop high virtual muxSlots.
        int32_t allocatedPid = 0;
        for (int32_t candidate = 0; candidate < kMaxUinputSlots; ++candidate) {
            bool inUse = false;
            for (const auto& rp : hybridReported_) {
                if (rp.pointerId == candidate) {
                    inUse = true;
                    break;
                }
            }
            if (!inUse) {
                allocatedPid = candidate;
                break;
            }
        }

        HybridPointerTrack track;
        track.muxSlot = s;
        track.pointerId = allocatedPid;
        track.trackingId = muxSlots_[s].trackingId;
        slotToCoords(s, track.x, track.y);
        track.pressure = calcNormalizedPressure(s);
        track.size = calcNormalizedSize(s);
        hybridReported_.push_back(track);

        if (hybridReported_.size() == 1) {
            hybridDownTimeMs_ = eventTimeMs;
            emitHybridAction(hybridDownTimeMs_, eventTimeMs, kAndroidActionDown);
        } else {
            const int32_t ptrIdx = static_cast<int32_t>(hybridReported_.size()) - 1;
            const int32_t action = kAndroidActionPointerDown | (ptrIdx << kAndroidActionPointerIndexShift);
            emitHybridAction(hybridDownTimeMs_, eventTimeMs, action);
        }
    }

    // Step 3: Emit MOVE if any currently reported active pointer moved
    if (!hybridReported_.empty()) {
        bool anyMoved = false;
        for (auto& rp : hybridReported_) {
            float nx = 0.0f;
            float ny = 0.0f;
            slotToCoords(rp.muxSlot, nx, ny);
            float np = calcNormalizedPressure(rp.muxSlot);
            float ns = calcNormalizedSize(rp.muxSlot);
            if (std::fabs(nx - rp.x) > 0.05f || std::fabs(ny - rp.y) > 0.05f ||
                std::fabs(np - rp.pressure) > 0.02f) {
                rp.x = nx;
                rp.y = ny;
                rp.pressure = np;
                rp.size = ns;
                anyMoved = true;
            }
        }
        if (anyMoved) {
            emitHybridAction(hybridDownTimeMs_, eventTimeMs, kAndroidActionMove);
        }
    }
}
}  // namespace touchmux
