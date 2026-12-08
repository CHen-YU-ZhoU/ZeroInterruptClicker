#include "touch_mux_internal.h"

namespace touchmux {

void TouchMuxEngine::setTargetTriggerConfig(int32_t mode,
                                            const std::vector<TargetTriggerZone>& zones,
                                            int displayW,
                                            int displayH,
                                            int rotation,
                                            int excludeLeft,
                                            int excludeTop,
                                            int excludeRight,
                                            int excludeBottom,
                                            float touchSlopPx) {
    TargetTriggerMode safeMode = TargetTriggerMode::OFF;
    if (mode == static_cast<int32_t>(TargetTriggerMode::TAP)) {
        safeMode = TargetTriggerMode::TAP;
    } else if (mode == static_cast<int32_t>(TargetTriggerMode::LONG_PRESS)) {
        safeMode = TargetTriggerMode::LONG_PRESS;
    }
    {
        std::lock_guard<std::mutex> lock(targetTriggerMutex_);
        cfgTtMode_ = safeMode;
        cfgTtZones_ = zones;
        cfgTtDisplayW_ = std::max(1, displayW);
        cfgTtDisplayH_ = std::max(1, displayH);
        cfgTtRotation_ = rotation;
        cfgTtExL_ = excludeLeft;
        cfgTtExT_ = excludeTop;
        cfgTtExR_ = excludeRight;
        cfgTtExB_ = excludeBottom;
        cfgTtSlopPx_ = std::clamp(touchSlopPx, 12.0f, 160.0f);
        ++cfgTtVersion_;
    }
    if (threadRunning_.load()) {
        signalWake();
    }
    syncTouchTriggerWatcherState();
}

void TouchMuxEngine::emitTargetTriggerEvent(TargetTriggerEvent ev) {
    std::function<void(int32_t)> cb;
    {
        std::lock_guard<std::mutex> lock(callbackMutex_);
        cb = callbacks_.onTargetTriggerEvent;
    }
    if (cb) {
        cb(static_cast<int32_t>(ev));
    }
}

void TouchMuxEngine::resetEngineTriggerSlots(bool emitHoldEnd) {
    const int64_t nowNs = nowMonotonicNs();
    for (int s = 0; s < kMaxPhysSlots; ++s) {
        if (emitHoldEnd && engTriggerSlots_[s].holdFired) {
            if (triggerInstantStop(nowNs)) {
                emitTargetTriggerEvent(TargetTriggerEvent::NATIVE_HOLD_STOPPED);
            } else {
                emitTargetTriggerEvent(TargetTriggerEvent::HOLD_END);
            }
        }
        engTriggerSlots_[s] = TriggerSlotTrack{};
        engPhysPendingDown_[s] = false;
        engPhysPendingUp_[s] = false;
    }
}


void TouchMuxEngine::syncEngineTargetTriggerConfig() {
    TargetTriggerMode nextMode = TargetTriggerMode::OFF;
    std::vector<TargetTriggerZone> nextZones;
    int nextExL = 0, nextExT = 0, nextExR = 0, nextExB = 0;
    float nextSlop = 48.0f;
    uint64_t nextVer = 0;
    {
        std::lock_guard<std::mutex> lock(targetTriggerMutex_);
        if (cfgTtVersion_ == activeTtVersion_) {
            return;
        }
        nextMode = cfgTtMode_;
        nextZones = cfgTtZones_;
        nextExL = cfgTtExL_;
        nextExT = cfgTtExT_;
        nextExR = cfgTtExR_;
        nextExB = cfgTtExB_;
        nextSlop = cfgTtSlopPx_;
        nextVer = cfgTtVersion_;
    }

    const bool modeChanged = (nextMode != activeTtMode_);
    activeTtMode_ = nextMode;
    activeTtZones_ = std::move(nextZones);
    activeTtExL_ = nextExL;
    activeTtExT_ = nextExT;
    activeTtExR_ = nextExR;
    activeTtExB_ = nextExB;
    activeTtSlopPx_ = nextSlop;
    activeTtVersion_ = nextVer;

    if (activeTtMode_ == TargetTriggerMode::OFF || activeTtZones_.empty() || modeChanged) {
        resetEngineTriggerSlots(true);
    }
}

void TouchMuxEngine::processEngineTriggerSynFrame(int64_t nowNs) {
    if (activeTtMode_ == TargetTriggerMode::OFF || activeTtZones_.empty()) {
        for (int s = 0; s < kMaxPhysSlots; ++s) {
            engPhysPendingDown_[s] = false;
            engPhysPendingUp_[s] = false;
        }
        return;
    }

    auto insideExclude = [&](float x, float y) -> bool {
        if (activeTtExR_ <= activeTtExL_ || activeTtExB_ <= activeTtExT_) return false;
        return x >= static_cast<float>(activeTtExL_ - 8) &&
               x <= static_cast<float>(activeTtExR_ + 8) &&
               y >= static_cast<float>(activeTtExT_ - 8) &&
               y <= static_cast<float>(activeTtExB_ + 8);
    };
    auto insideAnyZone = [&](float x, float y) -> bool {
        for (const auto& z : activeTtZones_) {
            const float dx = x - z.x;
            const float dy = y - z.y;
            if ((dx * dx + dy * dy) <= (z.radiusPx * z.radiusPx)) {
                return true;
            }
        }
        return false;
    };
    auto anyHoldActive = [&]() -> bool {
        for (int k = 0; k < kMaxPhysSlots; ++k) {
            if (engTriggerSlots_[k].active && engTriggerSlots_[k].holdFired) {
                return true;
            }
        }
        return false;
    };

    for (int s = 0; s < kMaxPhysSlots; ++s) {
        auto& tr = engTriggerSlots_[s];
        float lx = 0.0f;
        float ly = 0.0f;
        rawToLogical(engPhysRawX_[s], engPhysRawY_[s], lx, ly);

        if (engPhysPendingDown_[s]) {
            engPhysPendingDown_[s] = false;
            if (tr.holdFired) {
                if (triggerInstantStop(nowNs)) {
                    emitTargetTriggerEvent(TargetTriggerEvent::NATIVE_HOLD_STOPPED);
                } else {
                    emitTargetTriggerEvent(TargetTriggerEvent::HOLD_END);
                }
            }
            tr = TriggerSlotTrack{};
            tr.active = true;
            tr.downX = lx;
            tr.downY = ly;
            tr.curX = lx;
            tr.curY = ly;
            tr.downNs = nowNs;
            if (!insideExclude(lx, ly) && insideAnyZone(lx, ly)) {
                if (activeTtMode_ == TargetTriggerMode::LONG_PRESS) {
                    if (!anyHoldActive() && !activeClickingRunning_ && !activeRawMacroRunning_) {
                        tr.candidate = true;
                        tr.holdFired = true;
                        tr.suppressed = true;
                        int u = physToMuxSlot_[s];
                        if (u >= 0) {
                            emitSlotUp(u);
                            physToMuxSlot_[s] = -1;
                        }
                        emitSyncAndFlush();
                        if (triggerInstantStart(nowNs)) {
                            emitTargetTriggerEvent(TargetTriggerEvent::NATIVE_HOLD_STARTED);
                        } else {
                            emitTargetTriggerEvent(TargetTriggerEvent::HOLD_START);
                        }
                    }
                } else {
                    tr.candidate = true;
                }
            }
        } else if (tr.active && !engPhysPendingUp_[s]) {
            tr.curX = lx;
            tr.curY = ly;
            if (activeTtMode_ == TargetTriggerMode::TAP && tr.candidate && !tr.movedTooFar) {
                if (std::hypot(tr.curX - tr.downX, tr.curY - tr.downY) > activeTtSlopPx_) {
                    tr.movedTooFar = true;
                }
            }
        }

        if (engPhysPendingUp_[s]) {
            engPhysPendingUp_[s] = false;
            if (tr.active) {
                if (activeTtMode_ == TargetTriggerMode::TAP && tr.candidate && !tr.movedTooFar) {
                    if (std::hypot(lx - tr.downX, ly - tr.downY) <= activeTtSlopPx_ &&
                        (nowNs - engLastTapTriggerNs_) >= kTargetTapDebounceNs) {
                        engLastTapTriggerNs_ = nowNs;
                        emitSyncAndFlush();
                        if (activeClickingRunning_ || activeRawMacroRunning_) {
                            if (triggerInstantStop(nowNs)) {
                                emitTargetTriggerEvent(TargetTriggerEvent::NATIVE_TAP_STOPPED);
                            } else {
                                emitTargetTriggerEvent(TargetTriggerEvent::TAP);
                            }
                        } else {
                            if (triggerInstantStart(nowNs)) {
                                emitTargetTriggerEvent(TargetTriggerEvent::NATIVE_TAP_STARTED);
                            } else {
                                emitTargetTriggerEvent(TargetTriggerEvent::TAP);
                            }
                        }
                    }
                }
                if (tr.holdFired) {
                    if (triggerInstantStop(nowNs)) {
                        emitTargetTriggerEvent(TargetTriggerEvent::NATIVE_HOLD_STOPPED);
                    } else {
                        emitTargetTriggerEvent(TargetTriggerEvent::HOLD_END);
                    }
                }
            }
            tr = TriggerSlotTrack{};
        }
    }
}

void TouchMuxEngine::stopTouchTriggerWatchThread() {
    std::lock_guard<std::mutex> lifeLock(ttWatchLifecycleMutex_);
    if (ttWatchRunning_.exchange(false)) {
        if (ttWatchWakeFd_ >= 0) {
            uint64_t val = 1;
            ssize_t ignored = write(ttWatchWakeFd_, &val, sizeof(val));
            (void)ignored;
        }
    }
    if (ttWatchThread_.joinable()) {
        ttWatchThread_.join();
    }
    if (ttWatchWakeFd_ >= 0) {
        close(ttWatchWakeFd_);
        ttWatchWakeFd_ = -1;
    }
}

void TouchMuxEngine::syncTouchTriggerWatcherState() {
    std::lock_guard<std::mutex> lifeLock(ttWatchLifecycleMutex_);
    bool shouldRun = false;
    {
        std::lock_guard<std::mutex> cfgLock(targetTriggerMutex_);
        shouldRun = (cfgTtMode_ != TargetTriggerMode::OFF) &&
                    !cfgTtZones_.empty() &&
                    !threadRunning_.load() &&
                    !recRunning_.load();
    }

    if (!shouldRun) {
        if (ttWatchRunning_.exchange(false)) {
            if (ttWatchWakeFd_ >= 0) {
                uint64_t val = 1;
                ssize_t ignored = write(ttWatchWakeFd_, &val, sizeof(val));
                (void)ignored;
            }
        }
        if (ttWatchThread_.joinable()) {
            ttWatchThread_.join();
        }
        if (ttWatchWakeFd_ >= 0) {
            close(ttWatchWakeFd_);
            ttWatchWakeFd_ = -1;
        }
        return;
    }

    if (ttWatchRunning_.load()) {
        if (ttWatchWakeFd_ >= 0) {
            uint64_t val = 1;
            ssize_t ignored = write(ttWatchWakeFd_, &val, sizeof(val));
            (void)ignored;
        }
        return;
    }

    if (ttWatchThread_.joinable()) {
        ttWatchThread_.join();
    }
    if (ttWatchWakeFd_ >= 0) {
        close(ttWatchWakeFd_);
        ttWatchWakeFd_ = -1;
    }
    ttWatchWakeFd_ = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (ttWatchWakeFd_ < 0) {
        return;
    }
    ttWatchRunning_.store(true);
    ttWatchThread_ = std::thread(&TouchMuxEngine::touchTriggerWatchLoop, this);
}

void TouchMuxEngine::touchTriggerWatchLoop() {
    DeviceDesc desc{};
    int err = 0;
    if (!findBestTouchscreen(desc, err)) {
        ttWatchRunning_.store(false);
        return;
    }
    int fd = open(desc.path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) {
        ttWatchRunning_.store(false);
        return;
    }

    struct input_event drainBuf[64];
    while (read(fd, drainBuf, sizeof(drainBuf)) > 0) {
    }

    int curSlot = 0;
    if (desc.isTypeB) {
        struct input_absinfo absSlotNow {};
        if (ioctl(fd, EVIOCGABS(ABS_MT_SLOT), &absSlotNow) == 0) {
            curSlot = std::clamp(absSlotNow.value, 0, kMaxPhysSlots - 1);
        }
    }

    TriggerSlotTrack slots[kMaxPhysSlots]{};
    bool pendingDown[kMaxPhysSlots]{};
    bool pendingUp[kMaxPhysSlots]{};
    int32_t rawX[kMaxPhysSlots]{};
    int32_t rawY[kMaxPhysSlots]{};
    const int32_t midX = (desc.absX.minimum + desc.absX.maximum) / 2;
    const int32_t midY = (desc.absY.minimum + desc.absY.maximum) / 2;
    for (int s = 0; s < kMaxPhysSlots; ++s) {
        rawX[s] = midX;
        rawY[s] = midY;
    }

    TargetTriggerMode mode = TargetTriggerMode::OFF;
    std::vector<TargetTriggerZone> zones;
    int dispW = 1080, dispH = 2400, rot = 0;
    int exL = 0, exT = 0, exR = 0, exB = 0;
    float slopPx = 48.0f;
    uint64_t loadedVer = 0;
    int64_t lastTapNs = 0;

    auto reloadCfg = [&]() {
        std::lock_guard<std::mutex> lock(targetTriggerMutex_);
        if (cfgTtVersion_ == loadedVer) return;
        const bool modeChanged = (cfgTtMode_ != mode);
        mode = cfgTtMode_;
        zones = cfgTtZones_;
        dispW = cfgTtDisplayW_;
        dispH = cfgTtDisplayH_;
        rot = cfgTtRotation_;
        exL = cfgTtExL_;
        exT = cfgTtExT_;
        exR = cfgTtExR_;
        exB = cfgTtExB_;
        slopPx = cfgTtSlopPx_;
        loadedVer = cfgTtVersion_;
        if (mode == TargetTriggerMode::OFF || zones.empty() || modeChanged) {
            for (int s = 0; s < kMaxPhysSlots; ++s) {
                if (slots[s].holdFired) {
                    emitTargetTriggerEvent(TargetTriggerEvent::HOLD_END);
                }
                slots[s] = TriggerSlotTrack{};
                pendingDown[s] = false;
                pendingUp[s] = false;
            }
        }
    };
    reloadCfg();

    auto insideExclude = [&](float x, float y) -> bool {
        if (exR <= exL || exB <= exT) return false;
        return x >= static_cast<float>(exL - 8) &&
               x <= static_cast<float>(exR + 8) &&
               y >= static_cast<float>(exT - 8) &&
               y <= static_cast<float>(exB + 8);
    };
    auto insideAnyZone = [&](float x, float y) -> bool {
        for (const auto& z : zones) {
            const float dx = x - z.x;
            const float dy = y - z.y;
            if ((dx * dx + dy * dy) <= (z.radiusPx * z.radiusPx)) {
                return true;
            }
        }
        return false;
    };
    auto anyHoldActive = [&]() -> bool {
        for (int k = 0; k < kMaxPhysSlots; ++k) {
            if (slots[k].active && slots[k].holdFired) return true;
        }
        return false;
    };

    auto commitSyn = [&](int64_t nowNs) {
        if (mode == TargetTriggerMode::OFF || zones.empty()) {
            for (int s = 0; s < kMaxPhysSlots; ++s) {
                pendingDown[s] = false;
                pendingUp[s] = false;
            }
            return;
        }
        for (int s = 0; s < kMaxPhysSlots; ++s) {
            auto& tr = slots[s];
            float lx = 0.0f, ly = 0.0f;
            rawToLogicalDesc(desc, dispW, dispH, rot, rawX[s], rawY[s], lx, ly);

            if (pendingDown[s]) {
                pendingDown[s] = false;
                if (tr.holdFired) {
                    emitTargetTriggerEvent(TargetTriggerEvent::HOLD_END);
                }
                tr = TriggerSlotTrack{};
                tr.active = true;
                tr.downX = lx;
                tr.downY = ly;
                tr.curX = lx;
                tr.curY = ly;
                tr.downNs = nowNs;
                if (!insideExclude(lx, ly) && insideAnyZone(lx, ly)) {
                    if (mode == TargetTriggerMode::LONG_PRESS) {
                        if (!anyHoldActive()) {
                            tr.candidate = true;
                            tr.holdFired = true;
                            emitTargetTriggerEvent(TargetTriggerEvent::HOLD_START);
                        }
                    } else {
                        tr.candidate = true;
                    }
                }
            } else if (tr.active && !pendingUp[s]) {
                tr.curX = lx;
                tr.curY = ly;
                if (mode == TargetTriggerMode::TAP && tr.candidate && !tr.movedTooFar) {
                    if (std::hypot(tr.curX - tr.downX, tr.curY - tr.downY) > slopPx) {
                        tr.movedTooFar = true;
                    }
                }
            }

            if (pendingUp[s]) {
                pendingUp[s] = false;
                if (tr.active) {
                    if (mode == TargetTriggerMode::TAP && tr.candidate && !tr.movedTooFar) {
                        if (std::hypot(lx - tr.downX, ly - tr.downY) <= slopPx &&
                            (nowNs - lastTapNs) >= kTargetTapDebounceNs) {
                            lastTapNs = nowNs;
                            emitTargetTriggerEvent(TargetTriggerEvent::TAP);
                        }
                    }
                    if (tr.holdFired) {
                        emitTargetTriggerEvent(TargetTriggerEvent::HOLD_END);
                    }
                }
                tr = TriggerSlotTrack{};
            }
        }
    };

    TypeAContact taCur{};
    std::vector<TypeAContact> taContacts;
    auto commitTypeA = [&](int64_t nowNs) {
        bool usedSlot[kMaxPhysSlots]{};
        int assigned[16]{};
        const size_t cnt = std::min<size_t>(taContacts.size(), 16);
        for (size_t c = 0; c < cnt; ++c) {
            assigned[c] = -1;
            int bestS = -1;
            int64_t bestD2 = std::numeric_limits<int64_t>::max();
            for (int s = 0; s < kMaxPhysSlots; ++s) {
                if (usedSlot[s] || !slots[s].active) continue;
                int64_t dx = static_cast<int64_t>(taContacts[c].x) - rawX[s];
                int64_t dy = static_cast<int64_t>(taContacts[c].y) - rawY[s];
                int64_t d2 = dx * dx + dy * dy;
                if (d2 < bestD2) {
                    bestD2 = d2;
                    bestS = s;
                }
            }
            if (bestS >= 0) {
                usedSlot[bestS] = true;
                assigned[c] = bestS;
            }
        }
        for (int s = 0; s < kMaxPhysSlots; ++s) {
            if (slots[s].active && !usedSlot[s]) pendingUp[s] = true;
        }
        for (size_t c = 0; c < cnt; ++c) {
            int s = assigned[c];
            if (s < 0) {
                for (int k = 0; k < kMaxPhysSlots; ++k) {
                    if (!slots[k].active && !usedSlot[k]) {
                        s = k;
                        usedSlot[k] = true;
                        pendingDown[s] = true;
                        break;
                    }
                }
            }
            if (s >= 0) {
                rawX[s] = taContacts[c].x;
                rawY[s] = taContacts[c].y;
            }
        }
        taContacts.clear();
        taCur = TypeAContact{};
        commitSyn(nowNs);
    };

    struct pollfd pfds[2] = {
        {ttWatchWakeFd_, POLLIN, 0},
        {fd, POLLIN, 0}
    };
    struct input_event evBuf[64];

    LOGI("touchTriggerWatchLoop started on %s (non-grabbed)", desc.path.c_str());

    while (ttWatchRunning_.load()) {
        int rc = poll(pfds, 2, -1);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }

        if (pfds[0].revents & POLLIN) {
            uint64_t drained = 0;
            while (read(ttWatchWakeFd_, &drained, sizeof(drained)) > 0) {}
            if (!ttWatchRunning_.load()) break;
            reloadCfg();
            if (mode == TargetTriggerMode::OFF || zones.empty()) break;
        }

        if (pfds[1].revents & POLLIN) {
            while (ttWatchRunning_.load()) {
                ssize_t n = read(fd, evBuf, sizeof(evBuf));
                if (n < 0) {
                    if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                    if (errno == EINTR) continue;
                    ttWatchRunning_.store(false);
                    break;
                }
                if (n == 0) break;

                const size_t count = static_cast<size_t>(n) / sizeof(struct input_event);
                for (size_t i = 0; i < count; ++i) {
                    const auto& ev = evBuf[i];
                    if (!desc.isTypeB) {
                        if (ev.type == EV_ABS) {
                            if (ev.code == ABS_MT_POSITION_X) {
                                taCur.hasX = true;
                                taCur.x = ev.value;
                            } else if (ev.code == ABS_MT_POSITION_Y) {
                                taCur.hasY = true;
                                taCur.y = ev.value;
                            }
                        } else if (ev.type == EV_SYN && ev.code == SYN_MT_REPORT) {
                            if (taCur.hasX || taCur.hasY) taContacts.push_back(taCur);
                            taCur = TypeAContact{};
                        } else if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                            commitTypeA(nowMonotonicNs());
                        } else if (ev.type == EV_SYN && ev.code == SYN_DROPPED) {
                            taContacts.clear();
                            taCur = TypeAContact{};
                            commitTypeA(nowMonotonicNs());
                        }
                        continue;
                    }

                    if (ev.type == EV_SYN) {
                        if (ev.code == SYN_REPORT) {
                            commitSyn(nowMonotonicNs());
                        } else if (ev.code == SYN_DROPPED) {
                            for (int s = 0; s < kMaxPhysSlots; ++s) {
                                if (slots[s].active) pendingUp[s] = true;
                            }
                            commitSyn(nowMonotonicNs());
                        }
                    } else if (ev.type == EV_ABS) {
                        if (ev.code == ABS_MT_SLOT) {
                            curSlot = std::clamp(ev.value, 0, kMaxPhysSlots - 1);
                        } else if (ev.code == ABS_MT_TRACKING_ID) {
                            if (ev.value >= 0) {
                                pendingDown[curSlot] = true;
                                pendingUp[curSlot] = false;
                            } else if (slots[curSlot].active || pendingDown[curSlot]) {
                                pendingUp[curSlot] = true;
                            }
                        } else if (ev.code == ABS_MT_POSITION_X) {
                            rawX[curSlot] = ev.value;
                            if (!slots[curSlot].active && !pendingDown[curSlot]) {
                                pendingDown[curSlot] = true;
                            }
                        } else if (ev.code == ABS_MT_POSITION_Y) {
                            rawY[curSlot] = ev.value;
                            if (!slots[curSlot].active && !pendingDown[curSlot]) {
                                pendingDown[curSlot] = true;
                            }
                        }
                    }
                }
            }
        }
    }

    close(fd);
    ttWatchRunning_.store(false);
    LOGI("touchTriggerWatchLoop exited.");
}

void TouchMuxEngine::ensureKeyWatchThread() {
    if (keyWatchRunning_.load()) {
        return;
    }
    if (keyWatchThread_.joinable()) {
        keyWatchThread_.join();
    }
    keyWatchWakeFd_ = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (keyWatchWakeFd_ < 0) {
        return;
    }
    keyWatchRunning_.store(true);
    keyWatchThread_ = std::thread(&TouchMuxEngine::keyWatchLoop, this);
}

void TouchMuxEngine::stopKeyWatchThread() {
    if (keyWatchRunning_.exchange(false)) {
        if (keyWatchWakeFd_ >= 0) {
            uint64_t val = 1;
            ssize_t ignored = write(keyWatchWakeFd_, &val, sizeof(val));
            (void)ignored;
        }
    }
    if (keyWatchThread_.joinable()) {
        keyWatchThread_.join();
    }
    if (keyWatchWakeFd_ >= 0) {
        close(keyWatchWakeFd_);
        keyWatchWakeFd_ = -1;
    }
}

void TouchMuxEngine::keyWatchLoop() {
    std::vector<std::string> paths = findVolumeDownKeyDevices();
    std::vector<int> fds;
    for (const auto& p : paths) {
        int fd = open(p.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd >= 0) {
            fds.push_back(fd);
        }
    }

    if (fds.empty()) {
        LOGI("keyWatchLoop: no readable KEY_VOLUMEDOWN evdev node; sleeping quietly.");
        keyWatchRunning_.store(false);
        return;
    }

    LOGI("keyWatchLoop: monitoring %zu non-grabbed KEY_VOLUMEDOWN node(s)", fds.size());

    bool volDownHeld = false;
    bool emergencyFiredForHold = false;
    int64_t holdStartNs = 0;
    int64_t prevTapDownNs = 0;

    std::vector<struct pollfd> pfds;
    pfds.reserve(fds.size() + 1);

    while (keyWatchRunning_.load()) {
        pfds.clear();
        pfds.push_back({keyWatchWakeFd_, POLLIN, 0});
        for (int fd : fds) {
            pfds.push_back({fd, POLLIN, 0});
        }

        const int timeoutMs = volDownHeld ? 150 : 1500;
        int rc = poll(pfds.data(), static_cast<nfds_t>(pfds.size()), timeoutMs);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }

        if (pfds[0].revents & POLLIN) {
            uint64_t drained = 0;
            while (read(keyWatchWakeFd_, &drained, sizeof(drained)) > 0) {}
            if (!keyWatchRunning_.load()) break;
        }

        const int64_t now = nowMonotonicNs();
        for (size_t idx = 1; idx < pfds.size(); ++idx) {
            if (!(pfds[idx].revents & POLLIN)) continue;
            struct input_event buf[16];
            while (true) {
                ssize_t n = read(pfds[idx].fd, buf, sizeof(buf));
                if (n <= 0) break;
                const size_t count = static_cast<size_t>(n) / sizeof(struct input_event);
                for (size_t i = 0; i < count; ++i) {
                    const auto& ev = buf[i];
                    if (ev.type != EV_KEY || ev.code != KEY_VOLUMEDOWN) continue;
                    const int64_t evNow = nowMonotonicNs();
                    if (ev.value == 1) {
                        volDownHeld = true;
                        emergencyFiredForHold = false;
                        holdStartNs = evNow;
                        if (prevTapDownNs > 0 && (evNow - prevTapDownNs) <= kVolDoubleTapWindowNs) {
                            prevTapDownNs = 0;
                            if (volumeKeyControlEnabled_.load()) {
                                std::function<void()> cb;
                                {
                                    std::lock_guard<std::mutex> lock(callbackMutex_);
                                    cb = callbacks_.onVolumeKeyDoubleTap;
                                }
                                if (cb) cb();
                            }
                        } else {
                            prevTapDownNs = evNow;
                        }
                    } else if (ev.value == 0) {
                        if (volDownHeld && (evNow - holdStartNs) > kVolDoubleTapWindowNs) {
                            // Long press is not a tap
                            prevTapDownNs = 0;
                        }
                        volDownHeld = false;
                        emergencyFiredForHold = false;
                    }
                }
            }
        }

        // Check mandatory 3s hold emergency EVIOCGRAB rollback even if engine loop were wedged
        if (volDownHeld && !emergencyFiredForHold && (now - holdStartNs) >= kVolEmergencyHoldNs) {
            if (threadRunning_.load()) {
                emergencyFiredForHold = true;
                LOGW("Emergency rollback triggered: KEY_VOLUMEDOWN held >= 3.0s! Releasing EVIOCGRAB.");
                {
                    std::lock_guard<std::mutex> lock(stateMutex_);
                    cfgClickingRunning_ = false;
                    cfgRawMacroRunning_ = false;
                    cfgStopThreadRequested_ = true;
                    lastError_ = "Emergency rollback triggered via 3s Volume-Down hold";
                }
                if (physFd_ >= 0) {
                    ioctl(physFd_, EVIOCGRAB, 0);
                }
                selfCheckPending_.store(false);
                signalWake();

                std::function<void()> cb;
                {
                    std::lock_guard<std::mutex> lock(callbackMutex_);
                    cb = callbacks_.onEmergencyUngrab;
                }
                if (cb) cb();
            }
        }
    }

    for (int fd : fds) {
        close(fd);
    }
}
}  // namespace touchmux
