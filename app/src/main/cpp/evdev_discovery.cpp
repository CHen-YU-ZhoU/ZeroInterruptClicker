#include "touch_mux_internal.h"

namespace touchmux {

bool TouchMuxEngine::findBestTouchscreen(DeviceDesc& outDesc, int& outErrno) {
    outErrno = ENODEV;
    DIR* dir = opendir("/dev/input");
    if (!dir) {
        outErrno = errno;
        return false;
    }

    int bestScore = -1;
    DeviceDesc best{};

    struct dirent* ent = nullptr;
    while ((ent = readdir(dir)) != nullptr) {
        if (std::strncmp(ent->d_name, "event", 5) != 0) {
            continue;
        }
        std::string path = std::string("/dev/input/") + ent->d_name;
        int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) {
            if (errno == EACCES || errno == EPERM) {
                outErrno = errno;
            }
            continue;
        }

        char nameBuf[256] = {};
        if (ioctl(fd, EVIOCGNAME(sizeof(nameBuf) - 1), nameBuf) < 0) {
            std::strncpy(nameBuf, "unknown", sizeof(nameBuf) - 1);
        }

        // Ignore virtual devices created by our own engine (both uinput and uhid)
        if (std::strstr(nameBuf, "ZeroInterrupt_TouchMux") != nullptr) {
            close(fd);
            continue;
        }

        std::array<uint8_t, kBitFieldBytes(EV_MAX)> evBits{};
        std::array<uint8_t, kBitFieldBytes(ABS_MAX)> absBits{};
        std::array<uint8_t, kBitFieldBytes(KEY_MAX)> keyBits{};
        std::array<uint8_t, kBitFieldBytes(INPUT_PROP_MAX)> propBits{};

        if (ioctl(fd, EVIOCGBIT(0, evBits.size()), evBits.data()) < 0) {
            close(fd);
            continue;
        }
        if (!testBit(evBits, EV_ABS)) {
            close(fd);
            continue;
        }

        ioctl(fd, EVIOCGBIT(EV_ABS, absBits.size()), absBits.data());
        if (!testBit(absBits, ABS_MT_POSITION_X) || !testBit(absBits, ABS_MT_POSITION_Y)) {
            close(fd);
            continue;
        }

        if (testBit(evBits, EV_KEY)) {
            ioctl(fd, EVIOCGBIT(EV_KEY, keyBits.size()), keyBits.data());
        }
        ioctl(fd, EVIOCGPROP(propBits.size()), propBits.data());

        int score = 10;
        if (testBit(propBits, INPUT_PROP_DIRECT)) score += 100;
        if (testBit(keyBits, BTN_TOUCH)) score += 50;
        if (testBit(absBits, ABS_MT_SLOT)) score += 30;
        if (testBit(absBits, ABS_MT_TRACKING_ID)) score += 20;
        if (testBit(absBits, ABS_MT_TOUCH_MAJOR)) score += 5;
        if (testBit(absBits, ABS_MT_PRESSURE)) score += 5;

        auto isPreferredPath = [](const std::string& a, const std::string& b) -> bool {
            if (b.empty()) return true;
            if (a.size() != b.size()) return a.size() < b.size();
            return a < b;
        };
        if (score > bestScore || (score == bestScore && isPreferredPath(path, best.path))) {
            DeviceDesc candidate;
            candidate.path = path;
            candidate.name = nameBuf;
            struct input_id idInfo {};
            if (ioctl(fd, EVIOCGID, &idInfo) == 0) {
                candidate.bustype = idInfo.bustype;
                candidate.vendor = idInfo.vendor;
                candidate.product = idInfo.product;
                candidate.version = idInfo.version;
            }
            ioctl(fd, EVIOCGABS(ABS_MT_POSITION_X), &candidate.absX);
            ioctl(fd, EVIOCGABS(ABS_MT_POSITION_Y), &candidate.absY);

            candidate.isTypeB = testBit(absBits, ABS_MT_SLOT);
            if (candidate.isTypeB) {
                ioctl(fd, EVIOCGABS(ABS_MT_SLOT), &candidate.absSlot);
                int maxSlot = candidate.absSlot.maximum;
                candidate.slotCount = std::clamp(maxSlot + 1, 1, kMaxPhysSlots);
            } else {
                candidate.slotCount = 10;
            }
            if (testBit(absBits, ABS_MT_TRACKING_ID)) {
                ioctl(fd, EVIOCGABS(ABS_MT_TRACKING_ID), &candidate.absTracking);
            }
            candidate.hasTouchMajor = testBit(absBits, ABS_MT_TOUCH_MAJOR);
            if (candidate.hasTouchMajor) {
                ioctl(fd, EVIOCGABS(ABS_MT_TOUCH_MAJOR), &candidate.absTouchMajor);
            }
            candidate.hasWidthMajor = testBit(absBits, ABS_MT_WIDTH_MAJOR);
            if (candidate.hasWidthMajor) {
                ioctl(fd, EVIOCGABS(ABS_MT_WIDTH_MAJOR), &candidate.absWidthMajor);
            }
            candidate.hasPressure = testBit(absBits, ABS_MT_PRESSURE);
            if (candidate.hasPressure) {
                ioctl(fd, EVIOCGABS(ABS_MT_PRESSURE), &candidate.absPressure);
            }
            candidate.hasBtnToolFinger = testBit(keyBits, BTN_TOOL_FINGER);

            if (candidate.absX.maximum > candidate.absX.minimum &&
                candidate.absY.maximum > candidate.absY.minimum) {
                bestScore = score;
                best = std::move(candidate);
            }
        }
        close(fd);
    }
    closedir(dir);

    if (bestScore < 0) {
        return false;
    }
    outDesc = std::move(best);
    outErrno = 0;
    return true;
}

std::vector<std::string> TouchMuxEngine::findVolumeDownKeyDevices() {
    std::vector<std::string> paths;
    DIR* dir = opendir("/dev/input");
    if (!dir) {
        return paths;
    }

    struct dirent* ent = nullptr;
    while ((ent = readdir(dir)) != nullptr) {
        if (std::strncmp(ent->d_name, "event", 5) != 0) {
            continue;
        }
        std::string path = std::string("/dev/input/") + ent->d_name;
        int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) {
            continue;
        }
        std::array<uint8_t, kBitFieldBytes(EV_MAX)> evBits{};
        std::array<uint8_t, kBitFieldBytes(KEY_MAX)> keyBits{};
        if (ioctl(fd, EVIOCGBIT(0, evBits.size()), evBits.data()) >= 0 &&
            testBit(evBits, EV_KEY) &&
            ioctl(fd, EVIOCGBIT(EV_KEY, keyBits.size()), keyBits.data()) >= 0 &&
            testBit(keyBits, KEY_VOLUMEDOWN)) {
            paths.push_back(path);
        }
        close(fd);
    }
    closedir(dir);
    return paths;
}

bool TouchMuxEngine::hasActivePhysicalTouch(int fd, const DeviceDesc& desc) {
    std::array<uint8_t, kBitFieldBytes(KEY_MAX)> keyState {};
    if (ioctl(fd, EVIOCGKEY(keyState.size()), keyState.data()) >= 0) {
        if (testBit(keyState, BTN_TOUCH) || testBit(keyState, BTN_TOOL_FINGER)) {
            return true;
        }
#ifdef BTN_TOOL_DOUBLETAP
        if (testBit(keyState, BTN_TOOL_DOUBLETAP)) return true;
#endif
#ifdef BTN_TOOL_TRIPLETAP
        if (testBit(keyState, BTN_TOOL_TRIPLETAP)) return true;
#endif
#ifdef BTN_TOOL_QUADTAP
        if (testBit(keyState, BTN_TOOL_QUADTAP)) return true;
#endif
#ifdef BTN_TOOL_QUINTTAP
        if (testBit(keyState, BTN_TOOL_QUINTTAP)) return true;
#endif
    }
    if (desc.isTypeB) {
        const int slots = std::clamp(desc.slotCount, 1, kMaxPhysSlots);
        struct {
            uint32_t code;
            int32_t values[kMaxPhysSlots];
        } req {};
        req.code = ABS_MT_TRACKING_ID;
        std::fill(std::begin(req.values), std::end(req.values), -1);
        const size_t reqBytes = sizeof(uint32_t) + static_cast<size_t>(slots) * sizeof(int32_t);
        if (ioctl(fd, EVIOCGMTSLOTS(reqBytes), &req) >= 0) {
            for (int i = 0; i < slots; ++i) {
                if (req.values[i] >= 0) {
                    return true;
                }
            }
        } else {
            struct input_absinfo absTrack {};
            if (ioctl(fd, EVIOCGABS(ABS_MT_TRACKING_ID), &absTrack) == 0 && absTrack.value >= 0) {
                return true;
            }
        }
    }
    return false;
}

bool TouchMuxEngine::waitForPhysicalTouchIdle(int fd,
                                              const DeviceDesc& desc,
                                              int maxWaitMs,
                                              int quietWindowMs) {
    if (fd < 0 || maxWaitMs <= 0) {
        return true;
    }
    const int safeQuietMs = std::clamp(quietWindowMs, 10, maxWaitMs);
    const int64_t quietNs = static_cast<int64_t>(safeQuietMs) * 1000000LL;
    const int64_t deadlineNs =
        nowMonotonicNs() + static_cast<int64_t>(maxWaitMs) * 1000000LL;

    bool sawActiveOrEvents = false;
    int64_t quietStartNs = 0;
    struct input_event drainBuf[64];

    for (;;) {
        bool drainedAny = false;
        while (read(fd, drainBuf, sizeof(drainBuf)) > 0) {
            drainedAny = true;
        }

        const bool activeNow = hasActivePhysicalTouch(fd, desc);
        const int64_t nowNs = nowMonotonicNs();

        if (activeNow || drainedAny) {
            sawActiveOrEvents = true;
            quietStartNs = 0;
        } else {
            if (quietStartNs == 0) {
                quietStartNs = nowNs;
            }
            const int64_t elapsedQuietNs = nowNs - quietStartNs;
            if (elapsedQuietNs >= quietNs) {
                if (sawActiveOrEvents) {
                    LOGI("Physical touchscreen %s reached idle (%dms quiet) before EVIOCGRAB.",
                         desc.path.c_str(), safeQuietMs);
                }
                return true;
            }
        }

        if (nowNs >= deadlineNs) {
            LOGW("Timed out waiting %dms for physical touchscreen %s to become idle (active=%d) before EVIOCGRAB.",
                 maxWaitMs, desc.path.c_str(), activeNow ? 1 : 0);
            return !activeNow;
        }

        int64_t waitNs = deadlineNs - nowNs;
        if (quietStartNs > 0) {
            const int64_t remQuietNs = quietNs - (nowNs - quietStartNs);
            if (remQuietNs > 0 && remQuietNs < waitNs) {
                waitNs = remQuietNs;
            }
        } else {
            waitNs = std::min<int64_t>(waitNs, 20000000LL);
        }
        const int pollMs = static_cast<int>(std::max<int64_t>(1LL, (waitNs + 999999LL) / 1000000LL));
        struct pollfd pfd {};
        pfd.fd = fd;
        pfd.events = POLLIN;
        poll(&pfd, 1, pollMs);
    }
}

ProbeResult TouchMuxEngine::probeDevices() {
    ProbeResult result;
    int ufd = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (ufd >= 0) {
        result.uinputWritable = true;
        result.uinputErrno = 0;
        close(ufd);
    } else {
        result.uinputWritable = false;
        result.uinputErrno = errno;
    }

    int hfd = open("/dev/uhid", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (hfd >= 0) {
        result.uhidWritable = true;
        result.uhidErrno = 0;
        close(hfd);
    } else {
        result.uhidWritable = false;
        result.uhidErrno = errno;
    }

    DeviceDesc desc;
    int touchErr = 0;
    if (findBestTouchscreen(desc, touchErr)) {
        result.touchDevicePath = desc.path;
        result.touchDeviceName = desc.name;
        result.touchDeviceReadable = true;
        result.touchDeviceErrno = 0;
        result.physSlotCount = desc.slotCount;
        result.isTypeB = desc.isTypeB;
        result.absMinX = desc.absX.minimum;
        result.absMaxX = desc.absX.maximum;
        result.absMinY = desc.absY.minimum;
        result.absMaxY = desc.absY.maximum;
    } else {
        result.touchDeviceReadable = false;
        result.touchDeviceErrno = touchErr;
    }
    return result;
}

int TouchMuxEngine::cleanupOrphanProcesses(const std::string& processName) {
    std::lock_guard<std::mutex> lock(cleanupMutex());

    std::string targetName = processName;
    if (targetName.empty()) {
        targetName = readProcCmdline("/proc/self/cmdline");
    }
    if (targetName.empty()) {
        targetName = "com.zerointerrupt.clicker:touchmux";
    }
    if (targetName.find(":touchmux") == std::string::npos) {
        LOGW("cleanupOrphanProcesses skipped unsafe target '%s'", targetName.c_str());
        return 0;
    }

    const pid_t selfPid = getpid();
    DIR* procDir = opendir("/proc");
    if (!procDir) {
        LOGW("cleanupOrphanProcesses opendir(/proc) failed: %s", std::strerror(errno));
        return 0;
    }

    std::vector<pid_t> stalePids;
    struct dirent* ent = nullptr;
    while ((ent = readdir(procDir)) != nullptr) {
        if (ent->d_name[0] < '0' || ent->d_name[0] > '9') {
            continue;
        }
        char* endPtr = nullptr;
        long parsed = std::strtol(ent->d_name, &endPtr, 10);
        if (endPtr == ent->d_name || *endPtr != '\0' || parsed <= 1) {
            continue;
        }
        pid_t pid = static_cast<pid_t>(parsed);
        if (pid == selfPid) {
            continue;
        }
        std::string cmdPath = std::string("/proc/") + ent->d_name + "/cmdline";
        if (readProcCmdline(cmdPath.c_str()) == targetName) {
            stalePids.push_back(pid);
        }
    }
    closedir(procDir);

    if (stalePids.empty()) {
        return 0;
    }

    LOGI("Reclaiming %zu orphan '%s' process(es)...", stalePids.size(), targetName.c_str());
    int signaled = 0;
    for (pid_t pid : stalePids) {
        if (kill(pid, SIGTERM) == 0) {
            ++signaled;
        } else if (errno != ESRCH) {
            LOGW("kill(%d, SIGTERM) failed: %s", static_cast<int>(pid), std::strerror(errno));
        }
    }

    auto anyStillActive = [&stalePids, &targetName]() -> bool {
        for (pid_t pid : stalePids) {
            if (kill(pid, 0) != 0) {
                continue;
            }
            std::string cmdPath = "/proc/" + std::to_string(static_cast<int>(pid)) + "/cmdline";
            if (readProcCmdline(cmdPath.c_str()) == targetName) {
                return true;
            }
        }
        return false;
    };

    for (int i = 0; i < 18 && anyStillActive(); ++i) {
        usleep(20000);
    }
    if (anyStillActive()) {
        for (pid_t pid : stalePids) {
            if (kill(pid, 0) == 0) {
                if (kill(pid, SIGKILL) == 0) {
                    LOGW("Sent SIGKILL to lingering orphan pid %d", static_cast<int>(pid));
                }
            }
        }
        for (int i = 0; i < 15 && anyStillActive(); ++i) {
            usleep(20000);
        }
    }

    usleep(120000);
    return signaled;
}
}  // namespace touchmux
