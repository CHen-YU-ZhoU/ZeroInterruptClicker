#include "touch_mux_internal.h"

namespace touchmux {

bool TouchMuxEngine::startRecording(int displayW,
                                    int displayH,
                                    int rotation,
                                    int excludeLeft,
                                    int excludeTop,
                                    int excludeRight,
                                    int excludeBottom) {
    stopRecording(true);
    if (threadRunning_.load()) {
        LOGW("startRecording called while active TouchMux session running; shutting down session first.");
        shutdown();
    }
    stopTouchTriggerWatchThread();

    // Reclaim any stale :touchmux daemon (e.g. after app update or Shizuku rebind) that could still
    // hold EVIOCGRAB on the physical touchscreen and starve non-grabbed O_RDONLY listeners.
    cleanupOrphanProcesses();

    DeviceDesc desc;
    int err = 0;
    if (!findBestTouchscreen(desc, err)) {
        lastError_ = formatErrno("Recording probe failed", err);
        LOGE("%s", lastError_.c_str());
        return false;
    }

    int fd = open(desc.path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) {
        int openErr = errno;
        lastError_ = formatErrno("open(touchscreen) for recording failed", openErr);
        LOGE("%s", lastError_.c_str());
        return false;
    }

    // Verify no process currently holds an exclusive EVIOCGRAB on this touchscreen node; otherwise
    // kernel evdev_events() routes all touches solely to the grab holder and fd reads nothing.
    waitForPhysicalTouchIdle(fd, desc, 800, 60);
    if (ioctl(fd, EVIOCGRAB, 1) < 0) {
        int grabErr = errno;
        if (grabErr == EBUSY) {
            LOGW("startRecording: %s returned EBUSY on grab probe; retrying orphan cleanup...",
                 desc.path.c_str());
            cleanupOrphanProcesses();
            usleep(150000);
            waitForPhysicalTouchIdle(fd, desc, 500, 60);
            if (ioctl(fd, EVIOCGRAB, 1) == 0) {
                ioctl(fd, EVIOCGRAB, 0);
                grabErr = 0;
            } else {
                grabErr = errno;
            }
        }
        if (grabErr == EBUSY) {
            close(fd);
            lastError_ = formatErrno("Touchscreen exclusively grabbed by another process (EBUSY)", grabErr);
            LOGE("%s on %s", lastError_.c_str(), desc.path.c_str());
            return false;
        }
    } else {
        ioctl(fd, EVIOCGRAB, 0);
    }

    // Drain any buffered events right after opening (such as tap-release from "Ready" button)
    struct input_event drainBuf[64];
    while (read(fd, drainBuf, sizeof(drainBuf)) > 0) {
    }

    int wakeFd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (wakeFd < 0) {
        int wErr = errno;
        close(fd);
        lastError_ = formatErrno("eventfd for recording failed", wErr);
        return false;
    }

    {
        std::lock_guard<std::mutex> lock(recMutex_);
        recDesc_ = std::move(desc);
        recPhysFd_ = fd;
        recWakeFd_ = wakeFd;
        recDisplayW_ = std::max(1, displayW);
        recDisplayH_ = std::max(1, displayH);
        recRotation_ = rotation;
        recExL_ = excludeLeft;
        recExT_ = excludeTop;
        recExR_ = excludeRight;
        recExB_ = excludeBottom;
        recArmNs_ = nowMonotonicNs();
        recFirstTouchNs_ = 0;
        recActiveFingers_ = 0;
        recStrokeSeq_ = 0;
        recStrokes_.clear();
    }
    recStarted_.store(false);
    recRunning_.store(true);
    recThread_ = std::thread(&TouchMuxEngine::recordLoop, this);
    LOGI("Touch recording started (waiting for first touch outside [%d,%d,%d,%d]) on %s",
         excludeLeft, excludeTop, excludeRight, excludeBottom, recDesc_.path.c_str());
    return true;
}

void TouchMuxEngine::updateRecordingExcludeRect(int excludeLeft,
                                                int excludeTop,
                                                int excludeRight,
                                                int excludeBottom) {
    std::lock_guard<std::mutex> lock(recMutex_);
    recExL_ = excludeLeft;
    recExT_ = excludeTop;
    recExR_ = excludeRight;
    recExB_ = excludeBottom;
}

void TouchMuxEngine::getRecordingStats(int64_t outStats[4]) const {
    if (!recRunning_.load()) {
        outStats[0] = 0;
        outStats[1] = 0;
        outStats[2] = 0;
        outStats[3] = 0;
        return;
    }
    std::lock_guard<std::mutex> lock(recMutex_);
    const bool started = recStarted_.load();
    outStats[0] = started ? 2 : 1;
    outStats[1] = started && recFirstTouchNs_ > 0
                      ? std::max<int64_t>(0, (nowMonotonicNs() - recFirstTouchNs_) / 1000000LL)
                      : 0;
    outStats[2] = static_cast<int64_t>(recStrokes_.size());
    outStats[3] = static_cast<int64_t>(recActiveFingers_);
}

std::string TouchMuxEngine::stopRecording(bool cancel) {
    if (recRunning_.exchange(false)) {
        if (recWakeFd_ >= 0) {
            uint64_t v = 1;
            ssize_t ignored = write(recWakeFd_, &v, sizeof(v));
            (void)ignored;
        }
    }
    if (recThread_.joinable()) {
        recThread_.join();
    }

    std::vector<RecordedStroke> snapshot;
    int dispW = 1080;
    int dispH = 2400;
    int64_t leadBlankMs = 0;
    int64_t tailBlankMs = 0;
    const int64_t stopNs = nowMonotonicNs();
    bool hadStart = recStarted_.exchange(false);
    {
        std::lock_guard<std::mutex> lock(recMutex_);
        if (recPhysFd_ >= 0) {
            close(recPhysFd_);
            recPhysFd_ = -1;
        }
        if (recWakeFd_ >= 0) {
            close(recWakeFd_);
            recWakeFd_ = -1;
        }
        dispW = recDisplayW_;
        dispH = recDisplayH_;
        if (!cancel && hadStart) {
            if (recArmNs_ > 0 && recFirstTouchNs_ >= recArmNs_) {
                leadBlankMs = std::max<int64_t>(0, (recFirstTouchNs_ - recArmNs_) / 1000000LL);
            }
            snapshot = std::move(recStrokes_);
            int64_t maxUpMs = 0;
            for (const auto& s : snapshot) {
                maxUpMs = std::max(maxUpMs, std::max(s.downMs + 8, s.upMs));
            }
            if (recFirstTouchNs_ > 0 && stopNs >= recFirstTouchNs_) {
                int64_t totalSinceFirstMs = (stopNs - recFirstTouchNs_) / 1000000LL;
                tailBlankMs = std::max<int64_t>(0, totalSinceFirstMs - maxUpMs);
            }
        }
        recStrokes_.clear();
        recActiveFingers_ = 0;
        recArmNs_ = 0;
        recFirstTouchNs_ = 0;
    }

    if (cancel || !hadStart || snapshot.empty()) {
        syncTouchTriggerWatcherState();
        return "";
    }

    std::sort(snapshot.begin(), snapshot.end(), [](const RecordedStroke& a, const RecordedStroke& b) {
        if (a.downMs != b.downMs) return a.downMs < b.downMs;
        return a.id < b.id;
    });

    std::ostringstream oss;
    oss << std::fixed << std::setprecision(1);
    oss << "{\"screenW\":" << dispW
        << ",\"screenH\":" << dispH
        << ",\"leadBlankMs\":" << leadBlankMs
        << ",\"tailBlankMs\":" << tailBlankMs
        << ",\"strokes\":[";
    for (size_t i = 0; i < snapshot.size(); ++i) {
        const auto& s = snapshot[i];
        if (i > 0) oss << ",";
        oss << "{\"id\":" << s.id
            << ",\"downMs\":" << s.downMs
            << ",\"upMs\":" << std::max(s.downMs + 8, s.upMs)
            << ",\"points\":[";
        for (size_t j = 0; j < s.points.size(); ++j) {
            if (j > 0) oss << ",";
            oss << "{\"t\":" << s.points[j].tMs
                << ",\"x\":" << s.points[j].x
                << ",\"y\":" << s.points[j].y << "}";
        }
        oss << "]}";
    }
    oss << "]}";
    syncTouchTriggerWatcherState();
    return oss.str();
}

void TouchMuxEngine::recordLoop() {
    struct RecSlotState {
        bool down = false;
        bool pendingDown = false;
        bool pendingUp = false;
        bool excluded = false;
        bool hasX = false;
        bool hasY = false;
        int32_t rawX = 0;
        int32_t rawY = 0;
        float lastX = 0.0f;
        float lastY = 0.0f;
        int64_t lastSampleNs = 0;
        RecordedStroke stroke{};
    };

    RecSlotState slots[kMaxPhysSlots]{};
    int curSlot = 0;
    DeviceDesc descCopy;
    int dispW = 1080;
    int dispH = 2400;
    int rot = 0;
    int pFd = -1;
    int wFd = -1;
    {
        std::lock_guard<std::mutex> lock(recMutex_);
        descCopy = recDesc_;
        dispW = recDisplayW_;
        dispH = recDisplayH_;
        rot = recRotation_;
        pFd = recPhysFd_;
        wFd = recWakeFd_;
    }

    if (pFd < 0 || wFd < 0) {
        recRunning_.store(false);
        return;
    }

    if (descCopy.isTypeB) {
        struct input_absinfo absSlotNow {};
        if (ioctl(pFd, EVIOCGABS(ABS_MT_SLOT), &absSlotNow) == 0) {
            curSlot = std::clamp(absSlotNow.value, 0, kMaxPhysSlots - 1);
        }
    }
    const int32_t midX = (descCopy.absX.minimum + descCopy.absX.maximum) / 2;
    const int32_t midY = (descCopy.absY.minimum + descCopy.absY.maximum) / 2;
    for (auto& s : slots) {
        s.rawX = midX;
        s.rawY = midY;
    }

    auto commitSynFrame = [&](int64_t frameNs) {
        int exL = 0, exT = 0, exR = 0, exB = 0;
        {
            std::lock_guard<std::mutex> lock(recMutex_);
            exL = recExL_;
            exT = recExT_;
            exR = recExR_;
            exB = recExB_;
        }
        auto insideExclude = [&](float x, float y) -> bool {
            if (exR <= exL || exB <= exT) return false;
            return x >= static_cast<float>(exL - 8) &&
                   x <= static_cast<float>(exR + 8) &&
                   y >= static_cast<float>(exT - 8) &&
                   y <= static_cast<float>(exB + 8);
        };

        int activeCnt = 0;
        for (int s = 0; s < kMaxPhysSlots; ++s) {
            auto& st = slots[s];
            float lx = 0.0f;
            float ly = 0.0f;
            rawToLogicalDesc(descCopy, dispW, dispH, rot, st.rawX, st.rawY, lx, ly);

            if (st.pendingDown) {
                st.pendingDown = false;
                if (st.down && !st.excluded) {
                    // Close previous un-ended stroke defensively
                    int64_t upMs = std::max<int64_t>(st.stroke.downMs + 8, (frameNs - recFirstTouchNs_) / 1000000LL);
                    st.stroke.upMs = upMs;
                    std::lock_guard<std::mutex> lock(recMutex_);
                    recStrokes_.push_back(std::move(st.stroke));
                }
                st.down = true;
                st.excluded = insideExclude(lx, ly);
                if (!st.excluded) {
                    std::lock_guard<std::mutex> lock(recMutex_);
                    if (!recStarted_.load()) {
                        recFirstTouchNs_ = frameNs;
                        recStarted_.store(true);
                        LOGI("Touch recording first touch captured at (%.1f, %.1f), excl=[%d,%d,%d,%d]",
                             lx, ly, exL, exT, exR, exB);
                    }
                    int64_t tMs = std::max<int64_t>(0, (frameNs - recFirstTouchNs_) / 1000000LL);
                    st.stroke = RecordedStroke{};
                    st.stroke.id = ++recStrokeSeq_;
                    st.stroke.downMs = tMs;
                    st.stroke.upMs = tMs;
                    st.stroke.points.push_back(RecordedPoint{tMs, lx, ly});
                    st.lastX = lx;
                    st.lastY = ly;
                    st.lastSampleNs = frameNs;
                }
            } else if (st.down && !st.excluded && !st.pendingUp && (st.hasX || st.hasY)) {
                float dx = lx - st.lastX;
                float dy = ly - st.lastY;
                float dist = std::hypot(dx, dy);
                if (dist >= 0.75f || (frameNs - st.lastSampleNs) >= 4000000LL) {
                    int64_t tMs = std::max<int64_t>(st.stroke.downMs, (frameNs - recFirstTouchNs_) / 1000000LL);
                    st.stroke.points.push_back(RecordedPoint{tMs, lx, ly});
                    st.lastX = lx;
                    st.lastY = ly;
                    st.lastSampleNs = frameNs;
                }
            }

            if (st.pendingUp) {
                st.pendingUp = false;
                if (st.down && !st.excluded) {
                    int64_t tMs = std::max<int64_t>(st.stroke.downMs, (frameNs - recFirstTouchNs_) / 1000000LL);
                    if (st.stroke.points.empty() ||
                        std::hypot(lx - st.lastX, ly - st.lastY) >= 0.5f ||
                        st.stroke.points.back().tMs != tMs) {
                        st.stroke.points.push_back(RecordedPoint{tMs, lx, ly});
                    }
                    st.stroke.upMs = std::max<int64_t>(st.stroke.downMs + 8, tMs);
                    std::lock_guard<std::mutex> lock(recMutex_);
                    recStrokes_.push_back(std::move(st.stroke));
                }
                st.down = false;
                st.excluded = false;
                st.stroke = RecordedStroke{};
            }

            st.hasX = false;
            st.hasY = false;
            if (st.down && !st.excluded) {
                ++activeCnt;
            }
        }
        std::lock_guard<std::mutex> lock(recMutex_);
        recActiveFingers_ = activeCnt;
    };

    // Type-A frame accumulation helpers
    TypeAContact recTypeACur{};
    std::vector<TypeAContact> recTypeAContacts;
    int recTypeASlots[kMaxPhysSlots];
    std::fill(std::begin(recTypeASlots), std::end(recTypeASlots), -1);

    auto commitTypeAFrame = [&](int64_t frameNs) {
        bool usedSlot[kMaxPhysSlots]{};
        int assignedSlots[16]{};
        const size_t contactCnt = std::min<size_t>(recTypeAContacts.size(), 16);

        for (size_t c = 0; c < contactCnt; ++c) {
            assignedSlots[c] = -1;
            const auto& ct = recTypeAContacts[c];
            int bestS = -1;
            int64_t bestDistSq = std::numeric_limits<int64_t>::max();
            for (int s = 0; s < kMaxPhysSlots; ++s) {
                if (usedSlot[s] || (!slots[s].down)) continue;
                int64_t dx = static_cast<int64_t>(ct.x) - slots[s].rawX;
                int64_t dy = static_cast<int64_t>(ct.y) - slots[s].rawY;
                int64_t d2 = dx * dx + dy * dy;
                if (d2 < bestDistSq) {
                    bestDistSq = d2;
                    bestS = s;
                }
            }
            if (bestS >= 0) {
                usedSlot[bestS] = true;
                assignedSlots[c] = bestS;
            }
        }
        for (int s = 0; s < kMaxPhysSlots; ++s) {
            if (slots[s].down && !usedSlot[s]) {
                slots[s].pendingUp = true;
            }
        }
        for (size_t c = 0; c < contactCnt; ++c) {
            const auto& ct = recTypeAContacts[c];
            int s = assignedSlots[c];
            if (s < 0) {
                for (int k = 0; k < kMaxPhysSlots; ++k) {
                    if (!slots[k].down && !usedSlot[k]) {
                        s = k;
                        usedSlot[k] = true;
                        slots[s].pendingDown = true;
                        break;
                    }
                }
            }
            if (s >= 0) {
                slots[s].rawX = ct.x;
                slots[s].rawY = ct.y;
                slots[s].hasX = true;
                slots[s].hasY = true;
            }
        }
        recTypeAContacts.clear();
        recTypeACur = TypeAContact{};
        commitSynFrame(frameNs);
    };

    struct pollfd pfds[2] = {
        {wFd, POLLIN, 0},
        {pFd, POLLIN, 0}
    };
    struct input_event evBuf[64];

    while (recRunning_.load()) {
        int rc = poll(pfds, 2, 200);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pfds[0].revents & POLLIN) {
            uint64_t drained = 0;
            while (read(wFd, &drained, sizeof(drained)) > 0) {}
            if (!recRunning_.load()) break;
        }
        if (!(pfds[1].revents & POLLIN)) {
            continue;
        }
        while (recRunning_.load()) {
            ssize_t n = read(pFd, evBuf, sizeof(evBuf));
            if (n < 0) {
                if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                if (errno == EINTR) continue;
                recRunning_.store(false);
                break;
            }
            if (n == 0) break;

            const size_t count = static_cast<size_t>(n) / sizeof(struct input_event);
            for (size_t i = 0; i < count; ++i) {
                const struct input_event& ev = evBuf[i];
                if (!descCopy.isTypeB) {
                    if (ev.type == EV_ABS) {
                        if (ev.code == ABS_MT_POSITION_X) {
                            recTypeACur.hasX = true;
                            recTypeACur.x = ev.value;
                        } else if (ev.code == ABS_MT_POSITION_Y) {
                            recTypeACur.hasY = true;
                            recTypeACur.y = ev.value;
                        }
                    } else if (ev.type == EV_SYN && ev.code == SYN_MT_REPORT) {
                        if (recTypeACur.hasX || recTypeACur.hasY) {
                            recTypeAContacts.push_back(recTypeACur);
                        }
                        recTypeACur = TypeAContact{};
                    } else if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                        commitTypeAFrame(nowMonotonicNs());
                    } else if (ev.type == EV_SYN && ev.code == SYN_DROPPED) {
                        recTypeAContacts.clear();
                        recTypeACur = TypeAContact{};
                        commitTypeAFrame(nowMonotonicNs());
                    }
                    continue;
                }

                // Type-B event parsing
                if (ev.type == EV_SYN) {
                    if (ev.code == SYN_REPORT) {
                        commitSynFrame(nowMonotonicNs());
                    } else if (ev.code == SYN_DROPPED) {
                        for (int s = 0; s < kMaxPhysSlots; ++s) {
                            if (slots[s].down) slots[s].pendingUp = true;
                        }
                        commitSynFrame(nowMonotonicNs());
                    }
                } else if (ev.type == EV_ABS) {
                    if (ev.code == ABS_MT_SLOT) {
                        curSlot = std::clamp(ev.value, 0, kMaxPhysSlots - 1);
                    } else if (ev.code == ABS_MT_TRACKING_ID) {
                        if (ev.value >= 0) {
                            slots[curSlot].pendingDown = true;
                            slots[curSlot].pendingUp = false;
                        } else if (slots[curSlot].down || slots[curSlot].pendingDown) {
                            slots[curSlot].pendingUp = true;
                        }
                    } else if (ev.code == ABS_MT_POSITION_X) {
                        slots[curSlot].rawX = ev.value;
                        slots[curSlot].hasX = true;
                        if (!slots[curSlot].down && !slots[curSlot].pendingDown) {
                            slots[curSlot].pendingDown = true;
                        }
                    } else if (ev.code == ABS_MT_POSITION_Y) {
                        slots[curSlot].rawY = ev.value;
                        slots[curSlot].hasY = true;
                        if (!slots[curSlot].down && !slots[curSlot].pendingDown) {
                            slots[curSlot].pendingDown = true;
                        }
                    }
                }
            }
        }
    }

    // Finalize any still-pressed non-excluded strokes cleanly before returning
    const int64_t endNs = nowMonotonicNs();
    if (recStarted_.load()) {
        std::lock_guard<std::mutex> lock(recMutex_);
        for (int s = 0; s < kMaxPhysSlots; ++s) {
            if (slots[s].down && !slots[s].excluded) {
                int64_t tMs = std::max<int64_t>(slots[s].stroke.downMs + 8, (endNs - recFirstTouchNs_) / 1000000LL);
                slots[s].stroke.upMs = tMs;
                if (slots[s].stroke.points.empty() || slots[s].stroke.points.back().tMs != tMs) {
                    slots[s].stroke.points.push_back(RecordedPoint{tMs, slots[s].lastX, slots[s].lastY});
                }
                recStrokes_.push_back(std::move(slots[s].stroke));
            }
        }
        recActiveFingers_ = 0;
    }
}
}  // namespace touchmux
