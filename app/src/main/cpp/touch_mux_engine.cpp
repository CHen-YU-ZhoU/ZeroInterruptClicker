#include "touch_mux_internal.h"

namespace touchmux {

TouchMuxEngine::TouchMuxEngine()
    : rng_(static_cast<uint32_t>(nowMonotonicNs() & 0xFFFFFFFFu)) {
    std::fill(std::begin(physToMuxSlot_), std::end(physToMuxSlot_), -1);
    std::fill(std::begin(snapshotSlots_), std::end(snapshotSlots_), 0);
    std::fill(std::begin(lastEmittedSlotSnapshot_), std::end(lastEmittedSlotSnapshot_), 0);
}

TouchMuxEngine::~TouchMuxEngine() {
    {
        std::lock_guard<std::mutex> lock(targetTriggerMutex_);
        cfgTtMode_ = TargetTriggerMode::OFF;
        cfgTtZones_.clear();
        ++cfgTtVersion_;
    }
    stopTouchTriggerWatchThread();
    stopRecording(true);
    shutdown();
    stopKeyWatchThread();
}

int64_t TouchMuxEngine::nowMonotonicNs() {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}


void TouchMuxEngine::setCallbacks(EngineCallbacks callbacks) {
    {
        std::lock_guard<std::mutex> lock(callbackMutex_);
        callbacks_ = std::move(callbacks);
    }
    ensureKeyWatchThread();
}

void TouchMuxEngine::setVolumeKeyControlEnabled(bool enabled) {
    volumeKeyControlEnabled_.store(enabled);
}


void TouchMuxEngine::buildSequentialStages(const std::vector<NativeClickTarget>& list, int64_t startNs) {
    stages_.clear();
    activeStageIdx_ = 0;
    for (const auto& t : list) {
        if (!t.enabled) continue;
        if (stages_.empty() || stages_.back().stageIndex != t.stageIndex) {
            StageRuntime st;
            st.stageIndex = t.stageIndex;
            st.durationMs = std::max<int64_t>(0, t.stageDurationMs);
            st.gapMs = std::clamp<int64_t>(t.stageGapMs, 0, 60000);
            st.repeatCount = std::max<int32_t>(0, t.stageRepeatCount);
            st.startDelayUntilNs = startNs;
            stages_.push_back(std::move(st));
        }
        VirtualTargetRuntime rt;
        rt.config = t;
        rt.nextDeadlineNs = startNs;
        stages_.back().targets.push_back(rt);
    }
}

bool TouchMuxEngine::triggerInstantStart(int64_t nowNs) {
    if (activeClickingRunning_ || activeRawMacroRunning_) {
        return false;
    }
    std::vector<NativeClickTarget> nextTargets;
    ExecutionMode nextExecMode = ExecutionMode::CONCURRENT;
    int32_t nextPresetLoopCount = 0;
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        if (cfgTargets_.empty()) {
            return false;
        }
        bool anyEnabled = false;
        for (const auto& t : cfgTargets_) {
            if (t.enabled) {
                anyEnabled = true;
                break;
            }
        }
        if (!anyEnabled) {
            return false;
        }
        nextTargets = cfgTargets_;
        nextExecMode = cfgExecutionMode_;
        nextPresetLoopCount = cfgPresetLoopCount_;
        activeDisplayW_ = cfgDisplayW_;
        activeDisplayH_ = cfgDisplayH_;
        activeRotation_ = cfgRotation_;
        activeJitterRadiusPx_ = cfgJitterRadiusPx_;
        cfgRawMacroRunning_ = false;
        cfgClickingRunning_ = true;
    }

    activeExecutionMode_ = nextExecMode;
    activePresetLoopCount_ = nextPresetLoopCount;
    seqCompletedLoops_ = 0;
    releaseAllVirtualTargetSlots();
    virtualTargets_.clear();
    stages_.clear();
    activeStageIdx_ = 0;

    if (nextExecMode == ExecutionMode::SEQUENTIAL) {
        buildSequentialStages(nextTargets, nowNs);
    } else {
        virtualTargets_.reserve(nextTargets.size());
        for (const auto& nt : nextTargets) {
            if (!nt.enabled) continue;
            VirtualTargetRuntime fresh;
            fresh.config = nt;
            fresh.isPressed = false;
            fresh.muxSlot = -1;
            fresh.nextDeadlineNs = nowNs + static_cast<int64_t>(virtualTargets_.size()) * 500000LL;
            virtualTargets_.push_back(fresh);
        }
    }

    const bool hasPayload = (nextExecMode == ExecutionMode::SEQUENTIAL)
                                ? !stages_.empty()
                                : !virtualTargets_.empty();
    if (!hasPayload) {
        std::lock_guard<std::mutex> lock(stateMutex_);
        cfgClickingRunning_ = false;
        return false;
    }

    activeClickingRunning_ = true;
    stepVirtualTargets(nowNs);
    rearmTimerFd();
    publishSlotSnapshotIfChanged(nowNs);
    return true;
}

bool TouchMuxEngine::triggerInstantStop(int64_t nowNs) {
    if (!activeClickingRunning_ && !activeRawMacroRunning_) {
        return false;
    }
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        cfgClickingRunning_ = false;
        cfgRawMacroRunning_ = false;
    }
    activeClickingRunning_ = false;
    activeRawMacroRunning_ = false;
    seqCompletedLoops_ = 0;
    releaseAllVirtualTargetSlots();
    releaseAllRawMacroSlots();
    releaseCarriedHoldSlots();
    emitSyncAndFlush();
    rearmTimerFd();
    publishSlotSnapshotIfChanged(nowNs);
    return true;
}


void TouchMuxEngine::closeAllFds() {
    if (epollFd_ >= 0) {
        close(epollFd_);
        epollFd_ = -1;
    }
    if (timerFd_ >= 0) {
        close(timerFd_);
        timerFd_ = -1;
    }
    if (wakeFd_ >= 0) {
        close(wakeFd_);
        wakeFd_ = -1;
    }
    if (physFd_ >= 0) {
        close(physFd_);
        physFd_ = -1;
    }
    if (uinputFd_ >= 0) {
        close(uinputFd_);
        uinputFd_ = -1;
    }
    if (uhidFd_ >= 0) {
        close(uhidFd_);
        uhidFd_ = -1;
    }
}

void TouchMuxEngine::signalWake() {
    if (wakeFd_ >= 0) {
        uint64_t val = 1;
        ssize_t ignored = write(wakeFd_, &val, sizeof(val));
        (void)ignored;
    }
}

int TouchMuxEngine::initAndGrab(int displayW,
                                int displayH,
                                int rotation,
                                int selfCheckTimeoutMs,
                                int preferredBackend) {
    stopRecording(true);
    ensureKeyWatchThread();

    if (threadRunning_.load()) {
        const MuxBackendMode curBackend = static_cast<MuxBackendMode>(activeBackend_.load());
        if (preferredBackend > 0 && static_cast<int32_t>(curBackend) != preferredBackend) {
            LOGI("Backend override requested (%d -> %d); cycling engine cleanly.",
                 static_cast<int>(curBackend), preferredBackend);
            shutdown();
        } else {
            {
                std::lock_guard<std::mutex> lock(stateMutex_);
                cfgDisplayW_ = std::max(1, displayW);
                cfgDisplayH_ = std::max(1, displayH);
                cfgRotation_ = rotation;
                if (selfCheckTimeoutMs > 0) {
                    cfgSelfCheckDeadlineNs_ =
                        nowMonotonicNs() + static_cast<int64_t>(selfCheckTimeoutMs) * 1000000LL;
                    selfCheckPending_.store(true);
                    selfCheckRolledBack_.store(false);
                    engineState_.store(static_cast<int32_t>(EngineState::SELF_CHECK_PENDING));
                }
            }
            signalWake();
            return 0;
        }
    }

    stopTouchTriggerWatchThread();

    if (workerThread_.joinable()) {
        workerThread_.join();
    }

    // Reclaim any stale :touchmux UserService left over from app updates, kills, or Shizuku restarts.
    cleanupOrphanProcesses();

    DeviceDesc desc;
    int findErr = 0;
    if (!findBestTouchscreen(desc, findErr)) {
        lastError_ = formatErrno("findBestTouchscreen failed", findErr);
        engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
        activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
        return -findErr;
    }

    physFd_ = open(desc.path.c_str(), O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (physFd_ < 0) {
        int err = errno;
        lastError_ = formatErrno("open physical touchscreen failed", err);
        engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
        activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
        return -err;
    }

    MuxBackendMode chosenBackend = MuxBackendMode::NONE;
    int lastTierErr = EACCES;

    auto tryUinput = [&]() -> bool {
        int err = 0;
        if (setupUinputDevice(desc, err)) {
            chosenBackend = MuxBackendMode::UINPUT;
            return true;
        }
        lastTierErr = err;
        return false;
    };

    auto tryUhid = [&]() -> bool {
        int err = 0;
        if (setupUhidDevice(desc, err)) {
            chosenBackend = MuxBackendMode::UHID;
            return true;
        }
        lastTierErr = err;
        return false;
    };

    auto hasHybridCb = [&]() -> bool {
        std::lock_guard<std::mutex> lock(callbackMutex_);
        return static_cast<bool>(callbacks_.onHybridMotionFrame);
    };

    switch (static_cast<BackendPref>(preferredBackend)) {
        case BackendPref::UINPUT:
            if (!tryUinput()) {
                closeAllFds();
                engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
                activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
                return -lastTierErr;
            }
            break;
        case BackendPref::UHID:
            if (!tryUhid()) {
                closeAllFds();
                engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
                activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
                return -lastTierErr;
            }
            break;
        case BackendPref::HYBRID:
            if (!hasHybridCb()) {
                lastError_ = "Hybrid callback not registered";
                closeAllFds();
                engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
                activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
                return -EINVAL;
            }
            chosenBackend = MuxBackendMode::HYBRID;
            break;
        case BackendPref::AUTO:
        default:
            if (!tryUinput()) {
                LOGW("Tier 1 uinput unavailable (%s); trying Tier 2 UHID...", lastError_.c_str());
                if (!tryUhid()) {
                    LOGW("Tier 2 UHID unavailable (%s); checking Tier 3 Hybrid evdev+inject...",
                         lastError_.c_str());
                    if (hasHybridCb()) {
                        chosenBackend = MuxBackendMode::HYBRID;
                        lastError_.clear();
                    } else {
                        closeAllFds();
                        engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
                        activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
                        return -lastTierErr;
                    }
                }
            }
            break;
    }

    waitForPhysicalTouchIdle(physFd_, desc, 1500, 60);

    if (ioctl(physFd_, EVIOCGRAB, 1) < 0) {
        int err = errno;
        if (err == EBUSY) {
            LOGW("EVIOCGRAB hit EBUSY on %s; cleaning orphans and retrying once...", desc.path.c_str());
            cleanupOrphanProcesses();
            usleep(150000);
            waitForPhysicalTouchIdle(physFd_, desc, 800, 60);
            if (ioctl(physFd_, EVIOCGRAB, 1) == 0) {
                err = 0;
            } else {
                err = errno;
            }
        }
        if (err != 0) {
            lastError_ = formatErrno("ioctl(EVIOCGRAB, 1) failed", err);
            if (uinputFd_ >= 0) ioctl(uinputFd_, UI_DEV_DESTROY);
            if (uhidFd_ >= 0) {
                struct uhid_event d {};
                d.type = UHID_DESTROY;
                ssize_t ignored = write(uhidFd_, &d, sizeof(d));
                (void)ignored;
            }
            closeAllFds();
            engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
            activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
            return -err;
        }
    }

    struct input_event postGrabDrain[64];
    while (read(physFd_, postGrabDrain, sizeof(postGrabDrain)) > 0) {
    }

    epollFd_ = epoll_create1(EPOLL_CLOEXEC);
    timerFd_ = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    wakeFd_ = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
    if (epollFd_ < 0 || timerFd_ < 0 || wakeFd_ < 0) {
        int err = errno;
        lastError_ = formatErrno("epoll/timerfd/eventfd creation failed", err);
        ioctl(physFd_, EVIOCGRAB, 0);
        if (uinputFd_ >= 0) ioctl(uinputFd_, UI_DEV_DESTROY);
        closeAllFds();
        engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
        activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
        return -err;
    }

    auto addEpoll = [this](int fd) -> bool {
        struct epoll_event ev {};
        ev.events = EPOLLIN;
        ev.data.fd = fd;
        return epoll_ctl(epollFd_, EPOLL_CTL_ADD, fd, &ev) == 0;
    };

    bool epollOk = addEpoll(physFd_) && addEpoll(timerFd_) && addEpoll(wakeFd_);
    if (epollOk && uhidFd_ >= 0) {
        epollOk = addEpoll(uhidFd_);
    }
    if (!epollOk) {
        int err = errno;
        lastError_ = formatErrno("epoll_ctl ADD failed", err);
        ioctl(physFd_, EVIOCGRAB, 0);
        if (uinputFd_ >= 0) ioctl(uinputFd_, UI_DEV_DESTROY);
        closeAllFds();
        engineState_.store(static_cast<int32_t>(EngineState::ERROR_STATE));
        activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
        return -err;
    }

    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        deviceDesc_ = desc;
        lastError_.clear();
        cfgDisplayW_ = std::max(1, displayW);
        cfgDisplayH_ = std::max(1, displayH);
        cfgRotation_ = rotation;
        cfgClickingRunning_ = false;
        cfgExecutionMode_ = ExecutionMode::CONCURRENT;
        cfgPresetLoopCount_ = 0;
        cfgTargets_.clear();
        cfgRawMacroRunning_ = false;
        cfgRawMacroEvents_.clear();
        cfgRawMacroTotalDurationMs_ = 0;
        cfgRawMacroLoopCount_ = 0;
        cfgRpcCommands_.clear();
        cfgCancelSelfCheckRequested_ = false;
        cfgStopThreadRequested_ = false;
        if (selfCheckTimeoutMs > 0) {
            cfgSelfCheckDeadlineNs_ =
                nowMonotonicNs() + static_cast<int64_t>(selfCheckTimeoutMs) * 1000000LL;
            selfCheckPending_.store(true);
            selfCheckRolledBack_.store(false);
            engineState_.store(static_cast<int32_t>(EngineState::SELF_CHECK_PENDING));
        } else {
            cfgSelfCheckDeadlineNs_ = 0;
            selfCheckPending_.store(false);
            selfCheckRolledBack_.store(false);
            engineState_.store(static_cast<int32_t>(EngineState::RUNNING_GRABBED));
        }
    }

    workerBackend_ = chosenBackend;
    activeBackend_.store(static_cast<int32_t>(chosenBackend));

    physCurrentSlot_ = 0;
    if (desc.isTypeB) {
        struct input_absinfo absSlotNow {};
        if (ioctl(physFd_, EVIOCGABS(ABS_MT_SLOT), &absSlotNow) == 0) {
            physCurrentSlot_ = std::clamp(absSlotNow.value, 0, kMaxPhysSlots - 1);
        }
    }
    const int32_t initMidX = (desc.absX.minimum + desc.absX.maximum) / 2;
    const int32_t initMidY = (desc.absY.minimum + desc.absY.maximum) / 2;
    for (int s = 0; s < kMaxPhysSlots; ++s) {
        engTriggerSlots_[s] = TriggerSlotTrack{};
        engPhysPendingDown_[s] = false;
        engPhysPendingUp_[s] = false;
        engPhysRawX_[s] = initMidX;
        engPhysRawY_[s] = initMidY;
    }
    activeTtMode_ = TargetTriggerMode::OFF;
    activeTtZones_.clear();
    activeTtVersion_ = 0;
    engLastTapTriggerNs_ = 0;
    std::fill(std::begin(physToMuxSlot_), std::end(physToMuxSlot_), -1);
    for (auto& s : muxSlots_) {
        s = MuxSlotState{};
    }
    {
        std::lock_guard<std::mutex> sl(slotSnapshotMutex_);
        std::fill(std::begin(snapshotSlots_), std::end(snapshotSlots_), 0);
    }
    std::fill(std::begin(lastEmittedSlotSnapshot_), std::end(lastEmittedSlotSnapshot_), 0);
    lastSlotSnapshotNotifyNs_ = 0;

    uinputCurrentSlot_ = -1;
    btnTouchSent_ = false;
    uhidDirty_ = false;
    uhidHadActiveContacts_ = false;
    hybridDirty_ = false;
    hybridReported_.clear();
    hybridDownTimeMs_ = 0;
    typeACurrent_ = TypeAContact{};
    typeAFrameContacts_.clear();
    typeAActiveMuxSlots_.clear();
    virtualTargets_.clear();
    stages_.clear();
    rawMacroFingerSlots_.clear();
    rpcGestures_.clear();
    pendingWrites_.clear();
    activePresetLoopCount_ = 0;
    seqCompletedLoops_ = 0;
    activeStageIdx_ = 0;
    activeRawMacroRunning_ = false;
    activeRawMacroEvents_.clear();
    activeRawMacroTotalDurationMs_ = 0;
    activeRawMacroLoopCount_ = 0;
    rawMacroCursor_ = 0;
    rawMacroCompletedLoops_ = 0;
    rawMacroLoopStartNs_ = 0;
    rawMacroNextDeadlineNs_ = 0;

    threadRunning_.store(true);
    workerThread_ = std::thread(&TouchMuxEngine::engineLoop, this);
    signalWake();
    LOGI("TouchMux initialized [backend=%d] & grabbed %s (%s), selfCheck=%dms",
         static_cast<int>(chosenBackend), desc.path.c_str(), desc.name.c_str(), selfCheckTimeoutMs);
    return 0;
}

bool TouchMuxEngine::confirmSelfCheck() {
    std::lock_guard<std::mutex> lock(stateMutex_);
    if (!threadRunning_.load() || selfCheckRolledBack_.load()) {
        return false;
    }
    if (engineState_.load() == static_cast<int32_t>(EngineState::ERROR_STATE)) {
        return false;
    }
    cfgSelfCheckDeadlineNs_ = 0;
    cfgCancelSelfCheckRequested_ = true;
    selfCheckPending_.store(false);
    engineState_.store(static_cast<int32_t>(EngineState::RUNNING_GRABBED));
    signalWake();
    LOGI("TouchMux 5s self-check confirmed by user.");
    return true;
}

void TouchMuxEngine::shutdown() {
    if (threadRunning_.load()) {
        {
            std::lock_guard<std::mutex> lock(stateMutex_);
            cfgStopThreadRequested_ = true;
            cfgClickingRunning_ = false;
            cfgRawMacroRunning_ = false;
        }
        signalWake();
    }
    if (workerThread_.joinable()) {
        workerThread_.join();
    }
    selfCheckPending_.store(false);
    activeBackend_.store(static_cast<int32_t>(MuxBackendMode::NONE));
    engineState_.store(static_cast<int32_t>(EngineState::IDLE));
    syncTouchTriggerWatcherState();
}

void TouchMuxEngine::setDisplayMetrics(int displayW, int displayH, int rotation) {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        cfgDisplayW_ = std::max(1, displayW);
        cfgDisplayH_ = std::max(1, displayH);
        cfgRotation_ = rotation;
    }
    signalWake();
}

void TouchMuxEngine::setTargetsAndRunning(const std::vector<NativeClickTarget>& targets,
                                          bool running,
                                          int displayW,
                                          int displayH,
                                          int rotation,
                                          float jitterRadiusPx,
                                          int executionMode,
                                          int presetLoopCount,
                                          bool forceReset) {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        cfgRawMacroRunning_ = false;
        cfgTargets_ = targets;
        cfgClickingRunning_ = running;
        cfgDisplayW_ = std::max(1, displayW);
        cfgDisplayH_ = std::max(1, displayH);
        cfgRotation_ = rotation;
        cfgJitterRadiusPx_ = std::clamp(jitterRadiusPx, 0.0f, 20.0f);
        cfgExecutionMode_ = (executionMode == static_cast<int>(ExecutionMode::SEQUENTIAL))
                                ? ExecutionMode::SEQUENTIAL
                                : ExecutionMode::CONCURRENT;
        cfgPresetLoopCount_ = std::clamp(presetLoopCount, 0, 9999);
        if (forceReset) {
            ++cfgForceResetSeq_;
        }
    }
    signalWake();
}

void TouchMuxEngine::setRawMacroAndRunning(const std::vector<NativeRawMacroEvent>& events,
                                           int64_t totalDurationMs,
                                           int32_t loopCount,
                                           bool running,
                                           int displayW,
                                           int displayH,
                                           int rotation) {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        cfgClickingRunning_ = false;
        cfgRawMacroEvents_ = events;
        cfgRawMacroTotalDurationMs_ = std::max<int64_t>(8, totalDurationMs);
        cfgRawMacroLoopCount_ = std::clamp(loopCount, 0, 9999);
        cfgRawMacroRunning_ = running && !events.empty();
        cfgDisplayW_ = std::max(1, displayW);
        cfgDisplayH_ = std::max(1, displayH);
        cfgRotation_ = rotation;
        ++cfgRawMacroSeq_;
    }
    signalWake();
}

void TouchMuxEngine::stopClicking() {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        cfgClickingRunning_ = false;
        cfgRawMacroRunning_ = false;
        cfgRpcCommands_.push_back(RpcCommand{RpcCommand::Kind::CLEAR_ALL, 0, 0, 0, 0, 0, 0});
    }
    signalWake();
}

void TouchMuxEngine::enqueueRpcTap(float x, float y, int64_t durationMs) {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        RpcCommand cmd;
        cmd.kind = RpcCommand::Kind::TAP;
        cmd.x1 = x;
        cmd.y1 = y;
        cmd.durationMs = std::clamp<int64_t>(durationMs, 8, 10000);
        cfgRpcCommands_.push_back(cmd);
    }
    signalWake();
}

void TouchMuxEngine::enqueueRpcSwipe(float x1, float y1, float x2, float y2, int64_t durationMs) {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        RpcCommand cmd;
        cmd.kind = RpcCommand::Kind::SWIPE;
        cmd.x1 = x1;
        cmd.y1 = y1;
        cmd.x2 = x2;
        cmd.y2 = y2;
        cmd.durationMs = std::clamp<int64_t>(durationMs, 8, 15000);
        cfgRpcCommands_.push_back(cmd);
    }
    signalWake();
}

void TouchMuxEngine::setRpcHold(int32_t holdId, bool down, float x, float y) {
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        RpcCommand cmd;
        cmd.kind = down ? RpcCommand::Kind::HOLD_DOWN : RpcCommand::Kind::HOLD_UP;
        cmd.id = holdId;
        cmd.x1 = x;
        cmd.y1 = y;
        cfgRpcCommands_.push_back(cmd);
    }
    signalWake();
}

EngineState TouchMuxEngine::getState() const {
    return static_cast<EngineState>(engineState_.load());
}

MuxBackendMode TouchMuxEngine::getBackendMode() const {
    return static_cast<MuxBackendMode>(activeBackend_.load());
}

bool TouchMuxEngine::didSelfCheckRollback() const {
    return selfCheckRolledBack_.load();
}

std::string TouchMuxEngine::getLastError() const {
    std::lock_guard<std::mutex> lock(stateMutex_);
    return lastError_;
}

std::string TouchMuxEngine::getTouchDeviceInfo() const {
    std::lock_guard<std::mutex> lock(stateMutex_);
    if (deviceDesc_.path.empty()) return "";
    return deviceDesc_.path + " (" + deviceDesc_.name + ")";
}

void TouchMuxEngine::getSlotStates(int32_t outSlots[kMaxUinputSlots]) const {
    std::lock_guard<std::mutex> lock(slotSnapshotMutex_);
    std::memcpy(outSlots, snapshotSlots_, sizeof(int32_t) * kMaxUinputSlots);
}

int32_t TouchMuxEngine::nextTrackingId() {
    trackingCounter_++;
    if (trackingCounter_ > 65000) {
        trackingCounter_ = 100;
    }
    return trackingCounter_;
}

int TouchMuxEngine::countActiveSlots() const {
    int cnt = 0;
    for (const auto& s : muxSlots_) {
        if (s.owner != SlotOwner::FREE) cnt++;
    }
    return cnt;
}

int TouchMuxEngine::allocatePhysicalSlot(int physSlot) {
    const int maxSlots = (workerBackend_ == MuxBackendMode::UHID) ? kMaxUhidSlots : kMaxUinputSlots;
    if (physSlot >= 0 && physSlot < maxSlots && muxSlots_[physSlot].owner == SlotOwner::FREE) {
        muxSlots_[physSlot] = MuxSlotState{};
        muxSlots_[physSlot].owner = SlotOwner::PHYSICAL;
        muxSlots_[physSlot].trackingId = nextTrackingId();
        muxSlots_[physSlot].ownerSlotOrTargetId = physSlot;
        muxSlots_[physSlot].pressure = deviceDesc_.hasPressure ? std::max(1, deviceDesc_.absPressure.maximum / 6) : 64;
        muxSlots_[physSlot].major = deviceDesc_.hasTouchMajor ? std::max(1, deviceDesc_.absTouchMajor.maximum / 6) : 8;
        return physSlot;
    }
    for (int i = 0; i < maxSlots; ++i) {
        if (muxSlots_[i].owner == SlotOwner::FREE) {
            muxSlots_[i] = MuxSlotState{};
            muxSlots_[i].owner = SlotOwner::PHYSICAL;
            muxSlots_[i].trackingId = nextTrackingId();
            muxSlots_[i].ownerSlotOrTargetId = physSlot;
            muxSlots_[i].pressure = deviceDesc_.hasPressure ? std::max(1, deviceDesc_.absPressure.maximum / 6) : 64;
            muxSlots_[i].major = deviceDesc_.hasTouchMajor ? std::max(1, deviceDesc_.absTouchMajor.maximum / 6) : 8;
            return i;
        }
    }
    return -1;
}

int TouchMuxEngine::allocateVirtualSlot(int32_t targetId) {
    const int maxSlots = (workerBackend_ == MuxBackendMode::UHID) ? kMaxUhidSlots : kMaxUinputSlots;
    // Allocate from high slots downwards within backend limit to avoid physical slot indices (0..N)
    for (int i = maxSlots - 1; i >= 0; --i) {
        if (muxSlots_[i].owner == SlotOwner::FREE) {
            muxSlots_[i] = MuxSlotState{};
            muxSlots_[i].owner = SlotOwner::VIRTUAL;
            muxSlots_[i].trackingId = nextTrackingId();
            muxSlots_[i].ownerSlotOrTargetId = targetId;
            return i;
        }
    }
    return -1;
}

void TouchMuxEngine::releaseSlot(int slot) {
    if (slot >= 0 && slot < kMaxUinputSlots) {
        muxSlots_[slot] = MuxSlotState{};
    }
}


void TouchMuxEngine::publishSlotSnapshotIfChanged(int64_t now) {
    int32_t curr[kMaxUinputSlots];
    bool allFree = true;
    for (int i = 0; i < kMaxUinputSlots; ++i) {
        curr[i] = static_cast<int32_t>(muxSlots_[i].owner);
        if (curr[i] != 0) allFree = false;
    }
    {
        std::lock_guard<std::mutex> sl(slotSnapshotMutex_);
        std::memcpy(snapshotSlots_, curr, sizeof(curr));
    }

    if (std::memcmp(curr, lastEmittedSlotSnapshot_, sizeof(curr)) == 0) {
        return;
    }
    if (!allFree && (now - lastSlotSnapshotNotifyNs_) < 50000000LL) {
        return;
    }

    std::memcpy(lastEmittedSlotSnapshot_, curr, sizeof(curr));
    lastSlotSnapshotNotifyNs_ = now;

    std::function<void(const int32_t[kMaxUinputSlots])> cb;
    {
        std::lock_guard<std::mutex> lock(callbackMutex_);
        cb = callbacks_.onSlotStatesChanged;
    }
    if (cb) {
        cb(curr);
    }
}


void TouchMuxEngine::releaseCarriedHoldSlots() {
    bool changed = false;
    for (const auto& kv : carriedHoldSlots_) {
        int slot = kv.second;
        if (slot >= 0 && slot < kMaxUinputSlots && muxSlots_[slot].owner == SlotOwner::VIRTUAL) {
            emitSlotUp(slot);
            changed = true;
        }
    }
    carriedHoldSlots_.clear();
    if (changed) {
        emitSyncAndFlush();
    }
}

void TouchMuxEngine::releaseAllVirtualTargetSlots() {
    bool changed = false;
    for (auto& vt : virtualTargets_) {
        if (vt.isPressed && vt.muxSlot >= 0) {
            emitSlotUp(vt.muxSlot);
            vt.muxSlot = -1;
            vt.isPressed = false;
            vt.holdLockedDown = false;
            vt.swipeFinalReached = false;
            changed = true;
        }
    }
    for (auto& st : stages_) {
        for (auto& vt : st.targets) {
            if (vt.isPressed && vt.muxSlot >= 0) {
                emitSlotUp(vt.muxSlot);
                vt.muxSlot = -1;
                vt.isPressed = false;
                vt.holdLockedDown = false;
                vt.swipeFinalReached = false;
                changed = true;
            }
        }
    }
    for (const auto& kv : carriedHoldSlots_) {
        int slot = kv.second;
        if (slot >= 0 && slot < kMaxUinputSlots && muxSlots_[slot].owner == SlotOwner::VIRTUAL) {
            emitSlotUp(slot);
            changed = true;
        }
    }
    carriedHoldSlots_.clear();
    // Also release any stray VIRTUAL target slot (> -1000 targetId belongs to targets, <= -1000 is RPC)
    for (int i = 0; i < kMaxUinputSlots; ++i) {
        if (muxSlots_[i].owner == SlotOwner::VIRTUAL && muxSlots_[i].ownerSlotOrTargetId > -1000) {
            emitSlotUp(i);
            changed = true;
        }
    }
    if (changed) {
        emitSyncAndFlush();
    }
}

void TouchMuxEngine::releaseAllRawMacroSlots() {
    bool changed = false;
    for (const auto& kv : rawMacroFingerSlots_) {
        int slot = kv.second.muxSlot;
        if (slot >= 0 && slot < kMaxUinputSlots && muxSlots_[slot].owner == SlotOwner::VIRTUAL) {
            emitSlotUp(slot);
            changed = true;
        }
    }
    rawMacroFingerSlots_.clear();
    if (changed) {
        emitSyncAndFlush();
    }
}

void TouchMuxEngine::releaseAllRpcHoldSlots() {
    bool changed = false;
    for (auto& rg : rpcGestures_) {
        if (rg.muxSlot >= 0) {
            emitSlotUp(rg.muxSlot);
            changed = true;
        }
    }
    rpcGestures_.clear();
    if (changed) {
        emitSyncAndFlush();
    }
}

void TouchMuxEngine::forceReleaseAllSlotsAndSync() {
    bool changed = false;
    for (int i = 0; i < kMaxUinputSlots; ++i) {
        if (muxSlots_[i].owner != SlotOwner::FREE) {
            emitSlotUp(i);
            changed = true;
        }
    }
    std::fill(std::begin(physToMuxSlot_), std::end(physToMuxSlot_), -1);
    typeAActiveMuxSlots_.clear();
    for (auto& vt : virtualTargets_) {
        vt.isPressed = false;
        vt.holdLockedDown = false;
        vt.swipeFinalReached = false;
        vt.muxSlot = -1;
    }
    for (auto& st : stages_) {
        st.stageDeadlineNs = 0;
        st.inGap = false;
        for (auto& vt : st.targets) {
            vt.isPressed = false;
            vt.holdLockedDown = false;
            vt.swipeFinalReached = false;
            vt.muxSlot = -1;
        }
    }
    rawMacroFingerSlots_.clear();
    activeRawMacroRunning_ = false;
    rawMacroNextDeadlineNs_ = 0;
    rpcGestures_.clear();
    carriedHoldSlots_.clear();
    if (changed || btnTouchSent_ || uhidHadActiveContacts_ || !hybridReported_.empty()) {
        emitSyncAndFlush();
    }
}

void TouchMuxEngine::finishClickingRun() {
    releaseAllRawMacroSlots();
    releaseAllVirtualTargetSlots();
    activeClickingRunning_ = false;
    activeRawMacroRunning_ = false;
    activeStageIdx_ = 0;
    seqCompletedLoops_ = 0;
    rawMacroCursor_ = 0;
    rawMacroCompletedLoops_ = 0;
    rawMacroNextDeadlineNs_ = 0;
    for (auto& vt : virtualTargets_) {
        vt.completedCycles = 0;
        vt.finishedRounds = false;
    }
    for (auto& st : stages_) {
        st.completedRepeats = 0;
        st.stageDeadlineNs = 0;
        st.startDelayUntilNs = 0;
        st.inGap = false;
        st.gapDeadlineNs = 0;
        for (auto& vt : st.targets) {
            vt.completedCycles = 0;
            vt.finishedRounds = false;
        }
    }
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        cfgClickingRunning_ = false;
        cfgRawMacroRunning_ = false;
    }
    std::function<void()> cb;
    {
        std::lock_guard<std::mutex> lock(callbackMutex_);
        cb = callbacks_.onClickingCompleted;
    }
    if (cb) {
        cb();
    }
    LOGI("TouchMux preset run completed automatically.");
}


void TouchMuxEngine::logicalToRaw(float lx, float ly, int32_t& outRx, int32_t& outRy) const {
    logicalToRawCoords(
        AxisBounds{deviceDesc_.absX.minimum, deviceDesc_.absX.maximum},
        AxisBounds{deviceDesc_.absY.minimum, deviceDesc_.absY.maximum},
        activeDisplayW_,
        activeDisplayH_,
        activeRotation_,
        lx,
        ly,
        outRx,
        outRy);
}

void TouchMuxEngine::rawToLogicalDesc(const DeviceDesc& desc,
                                      int dispW,
                                      int dispH,
                                      int rotation,
                                      int32_t rx,
                                      int32_t ry,
                                      float& outLx,
                                      float& outLy) {
    rawToLogicalCoords(
        AxisBounds{desc.absX.minimum, desc.absX.maximum},
        AxisBounds{desc.absY.minimum, desc.absY.maximum},
        dispW,
        dispH,
        rotation,
        rx,
        ry,
        outLx,
        outLy);
}

void TouchMuxEngine::rawToLogical(int32_t rx, int32_t ry, float& outLx, float& outLy) const {
    rawToLogicalDesc(deviceDesc_, activeDisplayW_, activeDisplayH_, activeRotation_, rx, ry, outLx, outLy);
}

int32_t TouchMuxEngine::sampleAbsRatio(const struct input_absinfo& abs,
                                         double meanRatio,
                                         double spreadHalfRatio,
                                         int32_t fallbackVal) {
    const int64_t span = static_cast<int64_t>(abs.maximum) - static_cast<int64_t>(abs.minimum);
    if (span <= 0) return fallbackVal;
    std::normal_distribution<double> pctDist(meanRatio, spreadHalfRatio / 2.5);
    double pct = std::clamp(pctDist(rng_), meanRatio - spreadHalfRatio, meanRatio + spreadHalfRatio);
    int64_t val = static_cast<int64_t>(abs.minimum) + std::llround(static_cast<double>(span) * pct);
    return static_cast<int32_t>(std::clamp<int64_t>(val, abs.minimum, abs.maximum));
}

int32_t TouchMuxEngine::sampleTouchMajor() {
    if (!deviceDesc_.hasTouchMajor) return 8;
    return sampleAbsRatio(deviceDesc_.absTouchMajor, 0.16, 0.03, 8);
}

int32_t TouchMuxEngine::samplePressure() {
    if (!deviceDesc_.hasPressure) return 64;
    return sampleAbsRatio(deviceDesc_.absPressure, 0.16, 0.03, 64);
}

int64_t TouchMuxEngine::sampleDurationMs(int64_t baseMs,
                                         bool microJitter,
                                         int64_t minMs,
                                         int64_t maxMs) {
    int64_t clampedBase = std::clamp(baseMs, minMs, maxMs);
    if (!microJitter) {
        return clampedBase;
    }
    std::normal_distribution<double> factorDist(1.0, 0.04);
    double factor = std::clamp(factorDist(rng_), 0.90, 1.10);
    return std::clamp<int64_t>(std::llround(static_cast<double>(clampedBase) * factor), minMs, maxMs);
}

void TouchMuxEngine::applySpatialJitter(float& x, float& y, bool microJitter) {
    if (!microJitter || activeJitterRadiusPx_ <= 0.0f) return;
    std::normal_distribution<float> dist(0.0f, activeJitterRadiusPx_ * 0.45f);
    float dx = std::clamp(dist(rng_), -activeJitterRadiusPx_, activeJitterRadiusPx_);
    float dy = std::clamp(dist(rng_), -activeJitterRadiusPx_, activeJitterRadiusPx_);
    x += dx;
    y += dy;
}

void TouchMuxEngine::handleWakeSignal() {
    uint64_t drained = 0;
    while (read(wakeFd_, &drained, sizeof(drained)) > 0) {
    }

    syncEngineTargetTriggerConfig();

    std::vector<NativeClickTarget> nextTargets;
    std::vector<NativeRawMacroEvent> nextRawEvents;
    std::vector<RpcCommand> pendingRpc;
    bool nextRunning = false;
    bool nextRawRunning = false;
    bool rawEventsUpdated = false;
    int64_t nextRawTotalDurMs = 0;
    int32_t nextRawLoopCount = 0;
    uint64_t nextRawSeq = 0;
    ExecutionMode nextExecMode = ExecutionMode::CONCURRENT;
    int32_t nextPresetLoopCount = 0;
    uint64_t nextForceResetSeq = 0;
    bool stopThread = false;
    {
        std::lock_guard<std::mutex> lock(stateMutex_);
        activeDisplayW_ = cfgDisplayW_;
        activeDisplayH_ = cfgDisplayH_;
        activeRotation_ = cfgRotation_;
        activeJitterRadiusPx_ = cfgJitterRadiusPx_;
        nextRunning = cfgClickingRunning_;
        nextExecMode = cfgExecutionMode_;
        nextPresetLoopCount = cfgPresetLoopCount_;
        nextForceResetSeq = cfgForceResetSeq_;
        nextTargets = cfgTargets_;
        nextRawRunning = cfgRawMacroRunning_;
        nextRawTotalDurMs = cfgRawMacroTotalDurationMs_;
        nextRawLoopCount = cfgRawMacroLoopCount_;
        nextRawSeq = cfgRawMacroSeq_;
        if (nextRawSeq != activeRawMacroSeq_) {
            nextRawEvents = cfgRawMacroEvents_;
            rawEventsUpdated = true;
        }
        pendingRpc.swap(cfgRpcCommands_);
        stopThread = cfgStopThreadRequested_;
        if (cfgCancelSelfCheckRequested_) {
            selfCheckDeadlineNs_ = 0;
            cfgCancelSelfCheckRequested_ = false;
        } else if (selfCheckPending_.load()) {
            selfCheckDeadlineNs_ = cfgSelfCheckDeadlineNs_;
        }
    }

    if (stopThread) {
        threadRunning_.store(false);
        return;
    }

    const int64_t now = nowMonotonicNs();

    // Enqueue pending one-shot RPC commands
    for (const auto& cmd : pendingRpc) {
        if (cmd.kind == RpcCommand::Kind::CLEAR_ALL) {
            releaseAllRpcHoldSlots();
            continue;
        }
        if (cmd.kind == RpcCommand::Kind::HOLD_UP) {
            for (size_t i = 0; i < rpcGestures_.size();) {
                if (rpcGestures_[i].isHold && rpcGestures_[i].targetId == (-20000 - cmd.id)) {
                    if (rpcGestures_[i].muxSlot >= 0) {
                        emitSlotUp(rpcGestures_[i].muxSlot);
                    }
                    rpcGestures_.erase(rpcGestures_.begin() + static_cast<std::ptrdiff_t>(i));
                } else {
                    ++i;
                }
            }
            emitSyncAndFlush();
            continue;
        }
        if (cmd.kind == RpcCommand::Kind::HOLD_DOWN) {
            int32_t holdTargetId = -20000 - cmd.id;
            bool updated = false;
            for (auto& rg : rpcGestures_) {
                if (rg.isHold && rg.targetId == holdTargetId && rg.muxSlot >= 0) {
                    int32_t rx = 0, ry = 0;
                    logicalToRaw(cmd.x1, cmd.y1, rx, ry);
                    emitSlotMove(rg.muxSlot, rx, ry, rg.major, rg.pressure, true, cmd.x1, cmd.y1);
                    rg.x1 = cmd.x1;
                    rg.y1 = cmd.y1;
                    updated = true;
                    break;
                }
            }
            if (!updated) {
                int slot = allocateVirtualSlot(holdTargetId);
                if (slot >= 0) {
                    RpcGestureRuntime rg;
                    rg.targetId = holdTargetId;
                    rg.isHold = true;
                    rg.muxSlot = slot;
                    rg.x1 = cmd.x1;
                    rg.y1 = cmd.y1;
                    rg.major = sampleTouchMajor();
                    rg.pressure = samplePressure();
                    rg.nextDeadlineNs = std::numeric_limits<int64_t>::max();
                    int32_t rx = 0, ry = 0;
                    logicalToRaw(rg.x1, rg.y1, rx, ry);
                    emitSlotDown(slot, rx, ry, rg.major, rg.pressure, true, rg.x1, rg.y1);
                    rpcGestures_.push_back(rg);
                }
            }
            emitSyncAndFlush();
            continue;
        }

        // TAP or SWIPE
        int32_t tid = -1000 - (++rpcSeqCounter_);
        int slot = allocateVirtualSlot(tid);
        if (slot >= 0) {
            RpcGestureRuntime rg;
            rg.targetId = tid;
            rg.isSwipe = (cmd.kind == RpcCommand::Kind::SWIPE);
            rg.muxSlot = slot;
            rg.x1 = cmd.x1;
            rg.y1 = cmd.y1;
            rg.x2 = cmd.x2;
            rg.y2 = cmd.y2;
            rg.major = sampleTouchMajor();
            rg.pressure = samplePressure();
            rg.startNs = now;
            rg.endNs = now + cmd.durationMs * 1000000LL;
            rg.nextDeadlineNs = rg.isSwipe ? std::min(rg.endNs, now + kSwipeStepNs) : rg.endNs;
            int32_t rx = 0, ry = 0;
            logicalToRaw(rg.x1, rg.y1, rx, ry);
            emitSlotDown(slot, rx, ry, rg.major, rg.pressure, true, rg.x1, rg.y1);
            emitSyncAndFlush();
            rpcGestures_.push_back(rg);
        }
    }

    // Handle raw macro playback mode
    if (nextRawRunning) {
        if (activeClickingRunning_) {
            activeClickingRunning_ = false;
            releaseAllVirtualTargetSlots();
        }
        if (rawEventsUpdated || !activeRawMacroRunning_) {
            releaseAllRawMacroSlots();
            if (rawEventsUpdated) {
                activeRawMacroEvents_ = std::move(nextRawEvents);
                activeRawMacroSeq_ = nextRawSeq;
            }
            activeRawMacroTotalDurationMs_ = std::max<int64_t>(8, nextRawTotalDurMs);
            activeRawMacroLoopCount_ = std::clamp(nextRawLoopCount, 0, 9999);
            rawMacroCursor_ = 0;
            rawMacroCompletedLoops_ = 0;
            rawMacroLoopStartNs_ = now;
            rawMacroNextDeadlineNs_ = now;
            activeRawMacroRunning_ = !activeRawMacroEvents_.empty();
        }
        handleTimerEvents();
        return;
    }
    if (activeRawMacroRunning_) {
        activeRawMacroRunning_ = false;
        releaseAllRawMacroSlots();
        rawMacroNextDeadlineNs_ = 0;
    }
    if (rawEventsUpdated) {
        activeRawMacroEvents_.clear();
        activeRawMacroSeq_ = nextRawSeq;
    }

    // Handle loop targets update
    if (!nextRunning) {
        activeClickingRunning_ = false;
        activeExecutionMode_ = nextExecMode;
        activePresetLoopCount_ = nextPresetLoopCount;
        activeForceResetSeq_ = nextForceResetSeq;
        seqCompletedLoops_ = 0;
        releaseAllVirtualTargetSlots();
        virtualTargets_.clear();
        stages_.clear();
        activeStageIdx_ = 0;
        if (nextExecMode == ExecutionMode::SEQUENTIAL) {
            buildSequentialStages(nextTargets, now);
        } else {
            for (const auto& t : nextTargets) {
                if (!t.enabled) continue;
                VirtualTargetRuntime rt;
                rt.config = t;
                virtualTargets_.push_back(rt);
            }
        }
        handleTimerEvents();
        return;
    }

    const bool freshStart = !activeClickingRunning_ || (nextForceResetSeq != activeForceResetSeq_);
    activeForceResetSeq_ = nextForceResetSeq;
    const bool execModeChanged = (activeExecutionMode_ != nextExecMode) || freshStart;
    activeExecutionMode_ = nextExecMode;
    activePresetLoopCount_ = nextPresetLoopCount;

    if (nextExecMode == ExecutionMode::SEQUENTIAL) {
        releaseAllVirtualTargetSlots();
        virtualTargets_.clear();
        seqCompletedLoops_ = 0;
        buildSequentialStages(nextTargets, now);
    } else {
        stages_.clear();
        activeStageIdx_ = 0;
        auto isCompatibleLiveTarget = [](const NativeClickTarget& oldCfg, const NativeClickTarget& newCfg) {
            return newCfg.id == oldCfg.id &&
                   newCfg.enabled &&
                   oldCfg.actionType == newCfg.actionType &&
                   std::hypot(oldCfg.x - newCfg.x, oldCfg.y - newCfg.y) <= 24.0f &&
                   std::hypot(oldCfg.endX - newCfg.endX, oldCfg.endY - newCfg.endY) <= 24.0f;
        };
        if (execModeChanged) {
            releaseAllVirtualTargetSlots();
        } else {
            // Release removed or disabled targets when staying in same execution mode
            for (auto& oldRt : virtualTargets_) {
                bool stillEnabled = false;
                for (const auto& nt : nextTargets) {
                    if (isCompatibleLiveTarget(oldRt.config, nt)) {
                        stillEnabled = true;
                        break;
                    }
                }
                if (!stillEnabled && oldRt.isPressed && oldRt.muxSlot >= 0) {
                    emitSlotUp(oldRt.muxSlot);
                    oldRt.muxSlot = -1;
                    oldRt.isPressed = false;
                    oldRt.holdLockedDown = false;
                }
            }
            emitSyncAndFlush();
        }

        std::vector<VirtualTargetRuntime> rebuilt;
        rebuilt.reserve(nextTargets.size());

        for (size_t i = 0; i < nextTargets.size(); ++i) {
            const auto& nt = nextTargets[i];
            if (!nt.enabled) continue;
            bool matched = false;
            if (!execModeChanged) {
                for (const auto& oldRt : virtualTargets_) {
                    if (isCompatibleLiveTarget(oldRt.config, nt) && activeClickingRunning_) {
                        VirtualTargetRuntime updated = oldRt;
                        updated.config = nt;
                        if (nt.repeatCount == 0 && updated.finishedRounds) {
                            updated.finishedRounds = false;
                            updated.completedCycles = 0;
                            if (!updated.isPressed) {
                                updated.nextDeadlineNs = now;
                            }
                        } else if (nt.repeatCount > 0 && updated.completedCycles < nt.repeatCount && updated.finishedRounds) {
                            updated.finishedRounds = false;
                            if (!updated.isPressed) {
                                updated.nextDeadlineNs = now;
                            }
                        }
                        rebuilt.push_back(updated);
                        matched = true;
                        break;
                    }
                }
            }
            if (!matched) {
                VirtualTargetRuntime fresh;
                fresh.config = nt;
                fresh.isPressed = false;
                fresh.muxSlot = -1;
                fresh.nextDeadlineNs = now + static_cast<int64_t>(rebuilt.size()) * 500000LL;
                rebuilt.push_back(fresh);
            }
        }

        virtualTargets_ = std::move(rebuilt);
    }
    activeClickingRunning_ = true;

    handleTimerEvents();
}

void TouchMuxEngine::handleTypeAFrameEnd() {
    const int maxSlots = (workerBackend_ == MuxBackendMode::UHID) ? kMaxUhidSlots : kMaxUinputSlots;
    const size_t newCount = std::min(typeAFrameContacts_.size(), static_cast<size_t>(maxSlots));
    while (typeAActiveMuxSlots_.size() > newCount) {
        int slot = typeAActiveMuxSlots_.back();
        typeAActiveMuxSlots_.pop_back();
        emitSlotUp(slot);
    }
    while (typeAActiveMuxSlots_.size() < newCount) {
        int slot = allocatePhysicalSlot(static_cast<int>(typeAActiveMuxSlots_.size()));
        if (slot < 0) break;
        typeAActiveMuxSlots_.push_back(slot);
        ensureUinputSlot(slot);
        queueEvent(EV_ABS, ABS_MT_TRACKING_ID, muxSlots_[slot].trackingId);
    }
    for (size_t i = 0; i < typeAActiveMuxSlots_.size(); ++i) {
        int slot = typeAActiveMuxSlots_[i];
        const auto& c = typeAFrameContacts_[i];
        int32_t rx = c.hasX ? c.x : muxSlots_[slot].rawX;
        int32_t ry = c.hasY ? c.y : muxSlots_[slot].rawY;
        int32_t maj = c.major > 0 ? c.major : muxSlots_[slot].major;
        int32_t prs = c.pressure > 0 ? c.pressure : muxSlots_[slot].pressure;
        emitSlotMove(slot, rx, ry, maj, prs, false, 0.0f, 0.0f);
    }
    if (activeTtMode_ != TargetTriggerMode::OFF && !activeTtZones_.empty()) {
        bool usedSlot[kMaxPhysSlots]{};
        int assigned[16]{};
        const size_t cnt = std::min<size_t>(typeAFrameContacts_.size(), 16);
        for (size_t c = 0; c < cnt; ++c) {
            assigned[c] = -1;
            int bestS = -1;
            int64_t bestD2 = std::numeric_limits<int64_t>::max();
            for (int s = 0; s < kMaxPhysSlots; ++s) {
                if (usedSlot[s] || !engTriggerSlots_[s].active) continue;
                int64_t dx = static_cast<int64_t>(typeAFrameContacts_[c].x) - engPhysRawX_[s];
                int64_t dy = static_cast<int64_t>(typeAFrameContacts_[c].y) - engPhysRawY_[s];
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
            if (engTriggerSlots_[s].active && !usedSlot[s]) engPhysPendingUp_[s] = true;
        }
        for (size_t c = 0; c < cnt; ++c) {
            int s = assigned[c];
            if (s < 0) {
                for (int k = 0; k < kMaxPhysSlots; ++k) {
                    if (!engTriggerSlots_[k].active && !usedSlot[k]) {
                        s = k;
                        usedSlot[k] = true;
                        engPhysPendingDown_[s] = true;
                        break;
                    }
                }
            }
            if (s >= 0) {
                if (typeAFrameContacts_[c].hasX) engPhysRawX_[s] = typeAFrameContacts_[c].x;
                if (typeAFrameContacts_[c].hasY) engPhysRawY_[s] = typeAFrameContacts_[c].y;
            }
        }
    }
    typeAFrameContacts_.clear();
    typeACurrent_ = TypeAContact{};
    processEngineTriggerSynFrame(nowMonotonicNs());
    emitSyncAndFlush();
}

void TouchMuxEngine::handlePhysicalEvents() {
    struct input_event buf[64];
    while (true) {
        ssize_t n = read(physFd_, buf, sizeof(buf));
        if (n < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            if (errno == EINTR) continue;
            LOGE("read(physFd_) error: %s", std::strerror(errno));
            break;
        }
        if (n == 0) break;

        const size_t count = static_cast<size_t>(n) / sizeof(struct input_event);
        for (size_t i = 0; i < count; ++i) {
            const struct input_event& ev = buf[i];

            if (!deviceDesc_.isTypeB) {
                if (ev.type == EV_ABS) {
                    if (ev.code == ABS_MT_POSITION_X) {
                        typeACurrent_.hasX = true;
                        typeACurrent_.x = ev.value;
                    } else if (ev.code == ABS_MT_POSITION_Y) {
                        typeACurrent_.hasY = true;
                        typeACurrent_.y = ev.value;
                    } else if (ev.code == ABS_MT_TOUCH_MAJOR) {
                        typeACurrent_.major = ev.value;
                    } else if (ev.code == ABS_MT_PRESSURE) {
                        typeACurrent_.pressure = ev.value;
                    }
                } else if (ev.type == EV_SYN && ev.code == SYN_MT_REPORT) {
                    if (typeACurrent_.hasX || typeACurrent_.hasY) {
                        typeAFrameContacts_.push_back(typeACurrent_);
                    }
                    typeACurrent_ = TypeAContact{};
                } else if (ev.type == EV_SYN && ev.code == SYN_REPORT) {
                    handleTypeAFrameEnd();
                } else if (ev.type == EV_SYN && ev.code == SYN_DROPPED) {
                    typeAFrameContacts_.clear();
                    typeACurrent_ = TypeAContact{};
                    handleTypeAFrameEnd();
                }
                continue;
            }

            // Type-B physical touchscreen handling
            if (ev.type == EV_SYN) {
                if (ev.code == SYN_MT_REPORT) {
                    // Huawei/Honor input_mt_wrapper may advertise ABS_MT_SLOT in capabilities
                    // while emitting Type-A SYN_MT_REPORT frames at runtime. Switch dynamically.
                    LOGW("Detected runtime SYN_MT_REPORT on Type-B device (%s); switching to Type-A parser.",
                         deviceDesc_.name.c_str());
                    for (int p = 0; p < kMaxPhysSlots; ++p) {
                        int u = physToMuxSlot_[p];
                        if (u >= 0) {
                            emitSlotUp(u);
                            physToMuxSlot_[p] = -1;
                        }
                        if (engTriggerSlots_[p].active) {
                            engPhysPendingUp_[p] = true;
                        }
                    }
                    deviceDesc_.isTypeB = false;
                    typeAFrameContacts_.clear();
                    typeACurrent_ = TypeAContact{};
                    if (engPhysRawX_[physCurrentSlot_] != 0 || engPhysRawY_[physCurrentSlot_] != 0) {
                        TypeAContact c{};
                        c.hasX = true;
                        c.hasY = true;
                        c.x = engPhysRawX_[physCurrentSlot_];
                        c.y = engPhysRawY_[physCurrentSlot_];
                        typeAFrameContacts_.push_back(c);
                    }
                    continue;
                }
                if (ev.code == SYN_REPORT) {
                    processEngineTriggerSynFrame(nowMonotonicNs());
                    emitSyncAndFlush();
                } else if (ev.code == SYN_DROPPED) {
                    LOGW("SYN_DROPPED on physical touchscreen; resetting physical slots.");
                    for (int p = 0; p < kMaxPhysSlots; ++p) {
                        int u = physToMuxSlot_[p];
                        if (u >= 0) {
                            emitSlotUp(u);
                            physToMuxSlot_[p] = -1;
                        }
                        if (engTriggerSlots_[p].active) {
                            engPhysPendingUp_[p] = true;
                        }
                    }
                    processEngineTriggerSynFrame(nowMonotonicNs());
                    emitSyncAndFlush();
                }
                continue;
            }

            if (ev.type == EV_KEY) {
                if (ev.code == BTN_TOUCH && ev.value == 0) {
                    // Fallback release for drivers (e.g. Huawei input_mt_wrapper) that lift
                    // fingers via BTN_TOUCH=0 without emitting ABS_MT_TRACKING_ID=-1.
                    for (int p = 0; p < kMaxPhysSlots; ++p) {
                        int u = physToMuxSlot_[p];
                        if (u >= 0) {
                            emitSlotUp(u);
                            physToMuxSlot_[p] = -1;
                        }
                        if (engTriggerSlots_[p].active || engPhysPendingDown_[p]) {
                            engPhysPendingUp_[p] = true;
                        }
                    }
                }
                continue;
            }

            if (ev.type == EV_ABS) {
                if (ev.code == ABS_MT_SLOT) {
                    physCurrentSlot_ = std::clamp(ev.value, 0, kMaxPhysSlots - 1);
                } else if (ev.code == ABS_MT_TRACKING_ID) {
                    if (ev.value >= 0) {
                        engPhysPendingDown_[physCurrentSlot_] = true;
                        engPhysPendingUp_[physCurrentSlot_] = false;
                        engTriggerSlots_[physCurrentSlot_].suppressed = false;
                        int u = physToMuxSlot_[physCurrentSlot_];
                        if (u < 0) {
                            u = allocatePhysicalSlot(physCurrentSlot_);
                            physToMuxSlot_[physCurrentSlot_] = u;
                        } else {
                            muxSlots_[u].trackingId = nextTrackingId();
                        }
                        if (u >= 0) {
                            ensureUinputSlot(u);
                            queueEvent(EV_ABS, ABS_MT_TRACKING_ID, muxSlots_[u].trackingId);
                            uhidDirty_ = true;
                            hybridDirty_ = true;
                        }
                    } else {
                        if (engTriggerSlots_[physCurrentSlot_].active || engPhysPendingDown_[physCurrentSlot_]) {
                            engPhysPendingUp_[physCurrentSlot_] = true;
                        }
                        int u = physToMuxSlot_[physCurrentSlot_];
                        if (u >= 0) {
                            emitSlotUp(u);
                            physToMuxSlot_[physCurrentSlot_] = -1;
                        }
                    }
                } else {
                    if (ev.code == ABS_MT_POSITION_X) {
                        engPhysRawX_[physCurrentSlot_] = ev.value;
                    } else if (ev.code == ABS_MT_POSITION_Y) {
                        engPhysRawY_[physCurrentSlot_] = ev.value;
                    }
                    if (engTriggerSlots_[physCurrentSlot_].suppressed) {
                        continue;
                    }
                    if (!engTriggerSlots_[physCurrentSlot_].active &&
                        !engPhysPendingDown_[physCurrentSlot_] &&
                        (ev.code == ABS_MT_POSITION_X || ev.code == ABS_MT_POSITION_Y)) {
                        engPhysPendingDown_[physCurrentSlot_] = true;
                    }
                    int u = physToMuxSlot_[physCurrentSlot_];
                    if (u < 0 && (ev.code == ABS_MT_POSITION_X || ev.code == ABS_MT_POSITION_Y)) {
                        u = allocatePhysicalSlot(physCurrentSlot_);
                        physToMuxSlot_[physCurrentSlot_] = u;
                        if (u >= 0) {
                            ensureUinputSlot(u);
                            queueEvent(EV_ABS, ABS_MT_TRACKING_ID, muxSlots_[u].trackingId);
                        }
                    }
                    if (u >= 0) {
                        if (ev.code == ABS_MT_POSITION_X) {
                            muxSlots_[u].rawX = ev.value;
                            muxSlots_[u].hasExactLogical = false;
                        } else if (ev.code == ABS_MT_POSITION_Y) {
                            muxSlots_[u].rawY = ev.value;
                            muxSlots_[u].hasExactLogical = false;
                        } else if (ev.code == ABS_MT_TOUCH_MAJOR) {
                            muxSlots_[u].major = ev.value;
                        } else if (ev.code == ABS_MT_PRESSURE) {
                            muxSlots_[u].pressure = ev.value;
                        }
                        uhidDirty_ = true;
                        hybridDirty_ = true;
                        ensureUinputSlot(u);
                        queueEvent(EV_ABS, ev.code, ev.value);
                    }
                }
            }
        }
    }
}

void TouchMuxEngine::stepRpcGestures(int64_t now) {
    bool anyEmitted = false;
    for (size_t i = 0; i < rpcGestures_.size();) {
        auto& rg = rpcGestures_[i];
        if (rg.isHold || rg.nextDeadlineNs > now) {
            ++i;
            continue;
        }

        if (rg.isSwipe && !rg.swipeFinalReached && now < rg.endNs) {
            double total = static_cast<double>(std::max<int64_t>(1, rg.endNs - rg.startNs));
            double t = std::clamp(static_cast<double>(now - rg.startNs) / total, 0.0, 1.0);
            float cx = rg.x1 + (rg.x2 - rg.x1) * static_cast<float>(t);
            float cy = rg.y1 + (rg.y2 - rg.y1) * static_cast<float>(t);
            int32_t rx = 0, ry = 0;
            logicalToRaw(cx, cy, rx, ry);
            emitSlotMove(rg.muxSlot, rx, ry, rg.major, rg.pressure, true, cx, cy);
            rg.nextDeadlineNs = std::min(rg.endNs, now + kSwipeStepNs);
            anyEmitted = true;
            ++i;
        } else if (rg.isSwipe && !rg.swipeFinalReached) {
            int32_t rx = 0, ry = 0;
            logicalToRaw(rg.x2, rg.y2, rx, ry);
            emitSlotMove(rg.muxSlot, rx, ry, rg.major, rg.pressure, true, rg.x2, rg.y2);
            rg.swipeFinalReached = true;
            rg.nextDeadlineNs = now + kSwipeStepNs;
            anyEmitted = true;
            ++i;
        } else {
            if (rg.muxSlot >= 0) {
                emitSlotUp(rg.muxSlot);
                anyEmitted = true;
            }
            rpcGestures_.erase(rpcGestures_.begin() + static_cast<std::ptrdiff_t>(i));
        }
    }

    if (anyEmitted) {
        emitSyncAndFlush();
    }
}

void TouchMuxEngine::stepVirtualTargets(int64_t now) {
    if (!activeClickingRunning_) {
        return;
    }
    if (activeExecutionMode_ == ExecutionMode::SEQUENTIAL && stages_.empty()) {
        return;
    }
    if (activeExecutionMode_ != ExecutionMode::SEQUENTIAL && virtualTargets_.empty()) {
        return;
    }

    bool anyEmitted = false;

    auto handleSingleTargetTick = [&](VirtualTargetRuntime& vt) -> bool {
        // Returns true if this target JUST COMPLETED (released) its gesture cycle
        if (vt.holdLockedDown || vt.finishedRounds) {
            return false;
        }
        if (vt.nextDeadlineNs > now) {
            return false;
        }

        const ActionType act = static_cast<ActionType>(vt.config.actionType);
        const bool useTapJitter = (act == ActionType::TAP) && vt.config.microJitter;

        if (!vt.isPressed) {
            int slot = -1;
            bool carriedIn = false;
            if (vt.config.holdInId > 0) {
                auto it = carriedHoldSlots_.find(vt.config.holdInId);
                if (it != carriedHoldSlots_.end()) {
                    int candidate = it->second;
                    carriedHoldSlots_.erase(it);
                    if (candidate >= 0 && candidate < kMaxUinputSlots &&
                        muxSlots_[candidate].owner == SlotOwner::VIRTUAL) {
                        slot = candidate;
                        muxSlots_[slot].ownerSlotOrTargetId = vt.config.id;
                        carriedIn = true;
                    }
                }
            }
            if (slot < 0) {
                slot = allocateVirtualSlot(vt.config.id);
                if (slot < 0) {
                    vt.nextDeadlineNs = now + 5000000LL;
                    return false;
                }
            }
            vt.sampledMajor = sampleTouchMajor();
            vt.sampledPressure = samplePressure();
            if (!carriedIn) {
                float sx = vt.config.x;
                float sy = vt.config.y;
                applySpatialJitter(sx, sy, useTapJitter);

                vt.startX = sx;
                vt.startY = sy;
                if (act == ActionType::SWIPE) {
                    vt.endX = vt.config.endX;
                    vt.endY = vt.config.endY;
                }

                int32_t rx = 0, ry = 0;
                logicalToRaw(sx, sy, rx, ry);
                emitSlotDown(slot, rx, ry, vt.sampledMajor, vt.sampledPressure, true, sx, sy);
                anyEmitted = true;
            } else {
                vt.startX = vt.config.x;
                vt.startY = vt.config.y;
                if (act == ActionType::SWIPE) {
                    vt.endX = vt.config.endX;
                    vt.endY = vt.config.endY;
                }
            }

            vt.muxSlot = slot;
            vt.isPressed = true;
            vt.swipeFinalReached = false;

            if (act == ActionType::SWIPE) {
                int64_t durMs = sampleDurationMs(vt.config.swipeDurationMs, false, 8, 15000);
                vt.swipeStartNs = now;
                vt.swipeEndNs = now + durMs * 1000000LL;
                vt.nextDeadlineNs = std::min(vt.swipeEndNs, now + kSwipeStepNs);
            } else if (act == ActionType::HOLD && vt.config.repeatCount == 0) {
                vt.holdLockedDown = true;
                vt.nextDeadlineNs = std::numeric_limits<int64_t>::max();
            } else {
                int64_t pressMs = sampleDurationMs(
                    vt.config.pressDurationMs,
                    useTapJitter && vt.config.pressDurationMs >= 2,
                    0,
                    act == ActionType::HOLD ? 30000 : 5000
                );
                int64_t pressNs = (pressMs > 0) ? (pressMs * 1000000LL) : 500000LL;
                vt.nextDeadlineNs = now + pressNs;
            }
            return false;
        }

        // Currently pressed: handle SWIPE 4ms interpolation steps
        if (act == ActionType::SWIPE && !vt.swipeFinalReached) {
            if (now < vt.swipeEndNs) {
                double total = static_cast<double>(std::max<int64_t>(1, vt.swipeEndNs - vt.swipeStartNs));
                double t = std::clamp(static_cast<double>(now - vt.swipeStartNs) / total, 0.0, 1.0);
                float cx = vt.startX + (vt.endX - vt.startX) * static_cast<float>(t);
                float cy = vt.startY + (vt.endY - vt.startY) * static_cast<float>(t);
                int32_t rx = 0, ry = 0;
                logicalToRaw(cx, cy, rx, ry);
                emitSlotMove(vt.muxSlot, rx, ry, vt.sampledMajor, vt.sampledPressure, true, cx, cy);
                vt.nextDeadlineNs = std::min(vt.swipeEndNs, now + kSwipeStepNs);
                anyEmitted = true;
                return false;
            } else {
                int32_t rx = 0, ry = 0;
                logicalToRaw(vt.endX, vt.endY, rx, ry);
                emitSlotMove(vt.muxSlot, rx, ry, vt.sampledMajor, vt.sampledPressure, true, vt.endX, vt.endY);
                vt.swipeFinalReached = true;
                anyEmitted = true;

                if (activeExecutionMode_ == ExecutionMode::SEQUENTIAL &&
                    vt.config.holdOutId > 0 &&
                    !stages_.empty() &&
                    activeStageIdx_ < stages_.size()) {
                    const auto& curSt = stages_[activeStageIdx_];
                    const bool advancingStage = (curSt.repeatCount >= 1 && (curSt.completedRepeats + 1) >= curSt.repeatCount);
                    if (curSt.durationMs > 0 && advancingStage) {
                        vt.holdLockedDown = true;
                        vt.nextDeadlineNs = std::numeric_limits<int64_t>::max();
                        return false;
                    }
                    if (curSt.durationMs == 0 && curSt.targets.size() == 1 && advancingStage && vt.muxSlot >= 0) {
                        carriedHoldSlots_[vt.config.holdOutId] = vt.muxSlot;
                        vt.muxSlot = -1;
                        vt.isPressed = false;
                        vt.swipeFinalReached = false;
                        vt.nextDeadlineNs = now;
                        return true;
                    }
                }

                vt.nextDeadlineNs = now + kSwipeStepNs;
                return false;
            }
        }

        // Release slot unless seamlessly carried out to the immediately following stage
        bool handoffOut = false;
        if (activeExecutionMode_ == ExecutionMode::SEQUENTIAL &&
            vt.config.holdOutId > 0 &&
            !stages_.empty() &&
            activeStageIdx_ < stages_.size()) {
            const auto& curSt = stages_[activeStageIdx_];
            if (curSt.durationMs == 0 && curSt.targets.size() == 1 &&
                curSt.repeatCount >= 1 && (curSt.completedRepeats + 1) >= curSt.repeatCount &&
                vt.muxSlot >= 0) {
                carriedHoldSlots_[vt.config.holdOutId] = vt.muxSlot;
                handoffOut = true;
            }
        }
        if (!handoffOut && vt.muxSlot >= 0) {
            emitSlotUp(vt.muxSlot);
            anyEmitted = true;
        }
        vt.muxSlot = -1;
        vt.isPressed = false;
        vt.swipeFinalReached = false;

        int64_t intervalMs = handoffOut ? 0 : sampleDurationMs(
            vt.config.intervalMs,
            useTapJitter && vt.config.intervalMs >= 2,
            0,
            60000
        );
        int64_t intervalNs = intervalMs * 1000000LL;
        if (!handoffOut && intervalNs == 0 && vt.config.pressDurationMs <= 0) {
            intervalNs = 500000LL;
        }
        vt.nextDeadlineNs = now + intervalNs;
        return true;
    };

    auto resetStageTargets = [](StageRuntime& st, int64_t readyAtNs, bool preserveHeld = false) {
        st.stageDeadlineNs = 0;
        st.startDelayUntilNs = readyAtNs;
        st.inGap = false;
        for (size_t i = 0; i < st.targets.size(); ++i) {
            auto& vt = st.targets[i];
            if (preserveHeld && vt.isPressed && vt.holdLockedDown && vt.muxSlot >= 0) {
                vt.completedCycles = 0;
                vt.finishedRounds = false;
                continue;
            }
            vt.isPressed = false;
            vt.holdLockedDown = false;
            vt.swipeFinalReached = false;
            vt.muxSlot = -1;
            vt.completedCycles = 0;
            vt.finishedRounds = false;
            vt.nextDeadlineNs = (vt.config.holdInId > 0)
                ? readyAtNs
                : (readyAtNs + static_cast<int64_t>(i) * 500000LL);
        }
    };

    if (activeExecutionMode_ == ExecutionMode::SEQUENTIAL) {
        for (int pass = 0; pass < 2; ++pass) {
            if (activeStageIdx_ >= stages_.size()) {
                activeStageIdx_ = 0;
            }
            auto& st = stages_[activeStageIdx_];
            if (st.targets.empty()) {
                break;
            }
            if (st.inGap) {
                if (now < st.gapDeadlineNs) {
                    break;
                }
                st.inGap = false;
                const size_t nextStageIdx = (activeStageIdx_ + 1) % stages_.size();
                if (nextStageIdx == 0) {
                    seqCompletedLoops_++;
                    if (activePresetLoopCount_ >= 1 && seqCompletedLoops_ >= activePresetLoopCount_) {
                        if (anyEmitted) emitSyncAndFlush();
                        finishClickingRun();
                        return;
                    }
                }
                activeStageIdx_ = nextStageIdx;
                resetStageTargets(stages_[activeStageIdx_], now, false);
                continue;
            }
            if (st.startDelayUntilNs > now) {
                break;
            }

            if (st.durationMs > 0 || st.targets.size() > 1) {
                // Timed concurrent sub-preset stage
                if (st.stageDeadlineNs == 0) {
                    resetStageTargets(st, now, true);
                    st.stageDeadlineNs = (st.repeatCount == 0)
                                             ? std::numeric_limits<int64_t>::max()
                                             : (now + st.durationMs * 1000000LL);
                }
                if (now >= st.stageDeadlineNs) {
                    const bool advancingToNextStage = (st.completedRepeats + 1 >= st.repeatCount);
                    int64_t gapMs = sampleDurationMs(st.gapMs, false, 0, 60000);
                    for (auto& vt : st.targets) {
                        const bool isHoldInf = (static_cast<ActionType>(vt.config.actionType) == ActionType::HOLD &&
                                                vt.config.repeatCount == 0);
                        if (advancingToNextStage && vt.isPressed && vt.muxSlot >= 0 && vt.config.holdOutId > 0) {
                            if (static_cast<ActionType>(vt.config.actionType) == ActionType::SWIPE && !vt.swipeFinalReached) {
                                int32_t rx = 0, ry = 0;
                                logicalToRaw(vt.endX, vt.endY, rx, ry);
                                emitSlotMove(vt.muxSlot, rx, ry, vt.sampledMajor, vt.sampledPressure, true, vt.endX, vt.endY);
                                anyEmitted = true;
                            }
                            carriedHoldSlots_[vt.config.holdOutId] = vt.muxSlot;
                            vt.muxSlot = -1;
                            vt.isPressed = false;
                            vt.holdLockedDown = false;
                            vt.swipeFinalReached = false;
                        } else if (!advancingToNextStage && gapMs <= 80 && vt.isPressed && vt.muxSlot >= 0 && isHoldInf) {
                            // Keep finger down seamlessly across intra-stage repeat
                            vt.completedCycles = 0;
                            vt.finishedRounds = false;
                        } else {
                            if (vt.isPressed && vt.muxSlot >= 0) {
                                emitSlotUp(vt.muxSlot);
                                anyEmitted = true;
                            }
                            vt.muxSlot = -1;
                            vt.isPressed = false;
                            vt.holdLockedDown = false;
                            vt.swipeFinalReached = false;
                        }
                    }
                    st.stageDeadlineNs = 0;
                    st.completedRepeats++;
                    if (!advancingToNextStage) {
                        resetStageTargets(st, now + gapMs * 1000000LL, true);
                        if (gapMs == 0) {
                            continue;
                        }
                    } else {
                        st.completedRepeats = 0;
                        const size_t nextStageIdx = (activeStageIdx_ + 1) % stages_.size();
                        if (nextStageIdx == 0 && activePresetLoopCount_ >= 1 &&
                            (seqCompletedLoops_ + 1) >= activePresetLoopCount_) {
                            seqCompletedLoops_++;
                            if (anyEmitted) emitSyncAndFlush();
                            finishClickingRun();
                            return;
                        }
                        if (gapMs == 0) {
                            activeStageIdx_ = nextStageIdx;
                            resetStageTargets(stages_[activeStageIdx_], now, false);
                            if (stages_.size() > 1) {
                                continue;
                            }
                        } else {
                            st.inGap = true;
                            st.gapDeadlineNs = now + gapMs * 1000000LL;
                        }
                    }
                    break;
                }
                for (auto& vt : st.targets) {
                    if (!vt.config.enabled || vt.finishedRounds) continue;
                    bool completed = handleSingleTargetTick(vt);
                    if (completed && vt.config.repeatCount >= 1) {
                        vt.completedCycles++;
                        if (vt.completedCycles >= vt.config.repeatCount) {
                            vt.finishedRounds = true;
                            vt.nextDeadlineNs = std::numeric_limits<int64_t>::max();
                        }
                    }
                }
                break;
            } else {
                // Single-gesture sequential stage (TAP / SWIPE / HOLD)
                auto& vt = st.targets[0];
                bool completed = handleSingleTargetTick(vt);
                if (completed && st.repeatCount >= 1) {
                    st.completedRepeats++;
                    const bool isTapStage = (static_cast<ActionType>(vt.config.actionType) == ActionType::TAP);
                    if (st.completedRepeats < st.repeatCount) {
                        int64_t waitMs = sampleDurationMs(
                            vt.config.intervalMs,
                            isTapStage && vt.config.microJitter && vt.config.intervalMs >= 2,
                            0,
                            60000
                        );
                        vt.nextDeadlineNs = now + waitMs * 1000000LL;
                    } else {
                        st.completedRepeats = 0;
                        const size_t nextStageIdx = (activeStageIdx_ + 1) % stages_.size();
                        if (nextStageIdx == 0) {
                            seqCompletedLoops_++;
                            if (activePresetLoopCount_ >= 1 && seqCompletedLoops_ >= activePresetLoopCount_) {
                                if (anyEmitted) emitSyncAndFlush();
                                finishClickingRun();
                                return;
                            }
                        }
                        int64_t waitMs = sampleDurationMs(
                            st.gapMs,
                            isTapStage && vt.config.microJitter && st.gapMs >= 5,
                            0,
                            60000
                        );
                        activeStageIdx_ = nextStageIdx;
                        resetStageTargets(stages_[activeStageIdx_], now + waitMs * 1000000LL, false);
                        if (waitMs == 0 && stages_.size() > 1) {
                            continue;
                        }
                    }
                }
                break;
            }
        }
    } else {
        // Pure CONCURRENT execution: each target honors its own repeatCount (0 = infinite, >=1 = N cycles)
        bool allHaveFiniteCount = true;
        bool allFinished = true;
        for (auto& vt : virtualTargets_) {
            if (!vt.config.enabled) continue;
            if (vt.config.repeatCount <= 0) {
                allHaveFiniteCount = false;
            }
            bool completed = handleSingleTargetTick(vt);
            if (completed && vt.config.repeatCount >= 1) {
                vt.completedCycles++;
                if (vt.completedCycles >= vt.config.repeatCount) {
                    vt.finishedRounds = true;
                    vt.nextDeadlineNs = std::numeric_limits<int64_t>::max();
                }
            }
            if (vt.config.repeatCount >= 1 && !vt.finishedRounds) {
                allFinished = false;
            }
        }
        if (allHaveFiniteCount && allFinished) {
            if (anyEmitted) {
                emitSyncAndFlush();
            }
            finishClickingRun();
            return;
        }
    }

    if (anyEmitted) {
        emitSyncAndFlush();
    }
}

void TouchMuxEngine::stepRawMacro(int64_t now) {
    if (!activeRawMacroRunning_ || activeRawMacroEvents_.empty()) {
        return;
    }

    constexpr int64_t kRawMacroLoopGapNs = 120000000LL;  // 120ms tail pause between loops
    const float maxDispX = static_cast<float>(std::max(1, activeDisplayW_ - 1));
    const float maxDispY = static_cast<float>(std::max(1, activeDisplayH_ - 1));
    bool anyEmitted = false;
    int64_t lastBatchTimeMs = -1;

    while (activeRawMacroRunning_) {
        if (rawMacroCursor_ >= activeRawMacroEvents_.size()) {
            const int64_t loopEndNs = rawMacroLoopStartNs_ +
                                      activeRawMacroTotalDurationMs_ * 1000000LL;
            const bool hasMoreLoops = (activeRawMacroLoopCount_ == 0) ||
                                      ((rawMacroCompletedLoops_ + 1) < activeRawMacroLoopCount_);
            const int64_t nextBoundaryNs = hasMoreLoops ? (loopEndNs + kRawMacroLoopGapNs) : loopEndNs;
            if (now < nextBoundaryNs) {
                rawMacroNextDeadlineNs_ = nextBoundaryNs;
                break;
            }
            if (!rawMacroFingerSlots_.empty()) {
                for (const auto& kv : rawMacroFingerSlots_) {
                    if (kv.second.muxSlot >= 0) {
                        emitSlotUp(kv.second.muxSlot);
                        anyEmitted = true;
                    }
                }
                rawMacroFingerSlots_.clear();
            }
            if (anyEmitted) {
                emitSyncAndFlush();
                anyEmitted = false;
                lastBatchTimeMs = -1;
            }
            rawMacroCompletedLoops_++;
            if (activeRawMacroLoopCount_ >= 1 && rawMacroCompletedLoops_ >= activeRawMacroLoopCount_) {
                finishClickingRun();
                return;
            }
            rawMacroCursor_ = 0;
            rawMacroLoopStartNs_ = now;
            continue;
        }

        const auto& ev = activeRawMacroEvents_[rawMacroCursor_];
        const int64_t dueNs = rawMacroLoopStartNs_ + ev.timeMs * 1000000LL;
        if (dueNs > now) {
            rawMacroNextDeadlineNs_ = dueNs;
            break;
        }

        // Flush previous timestamp group separately so rapid DOWN -> UP taps are never squashed
        if (anyEmitted && lastBatchTimeMs >= 0 && ev.timeMs != lastBatchTimeMs) {
            emitSyncAndFlush();
            anyEmitted = false;
        }
        lastBatchTimeMs = ev.timeMs;

        const float lx = std::clamp(ev.normX, 0.0f, 1.0f) * maxDispX;
        const float ly = std::clamp(ev.normY, 0.0f, 1.0f) * maxDispY;
        int32_t rx = 0;
        int32_t ry = 0;
        logicalToRaw(lx, ly, rx, ry);

        if (ev.kind == 0) {  // DOWN
            auto it = rawMacroFingerSlots_.find(ev.fingerId);
            if (it != rawMacroFingerSlots_.end()) {
                emitSlotMove(it->second.muxSlot, rx, ry, it->second.major, it->second.pressure, true, lx, ly);
                anyEmitted = true;
            } else {
                int slot = allocateVirtualSlot(500000 + ev.fingerId);
                if (slot >= 0) {
                    RawMacroFingerSlot fs;
                    fs.muxSlot = slot;
                    fs.major = sampleTouchMajor();
                    fs.pressure = samplePressure();
                    rawMacroFingerSlots_[ev.fingerId] = fs;
                    emitSlotDown(slot, rx, ry, fs.major, fs.pressure, true, lx, ly);
                    anyEmitted = true;
                }
            }
        } else if (ev.kind == 1) {  // MOVE
            auto it = rawMacroFingerSlots_.find(ev.fingerId);
            if (it != rawMacroFingerSlots_.end()) {
                emitSlotMove(it->second.muxSlot, rx, ry, it->second.major, it->second.pressure, true, lx, ly);
                anyEmitted = true;
            }
        } else if (ev.kind == 2) {  // UP
            auto it = rawMacroFingerSlots_.find(ev.fingerId);
            if (it != rawMacroFingerSlots_.end()) {
                if (it->second.muxSlot >= 0) {
                    emitSlotUp(it->second.muxSlot);
                    anyEmitted = true;
                }
                rawMacroFingerSlots_.erase(it);
            }
        }
        ++rawMacroCursor_;
    }

    if (anyEmitted) {
        emitSyncAndFlush();
    }
}

void TouchMuxEngine::handleTimerEvents() {
    uint64_t expirations = 0;
    while (read(timerFd_, &expirations, sizeof(expirations)) > 0) {
    }

    const int64_t now = nowMonotonicNs();

    if (selfCheckPending_.load() && selfCheckDeadlineNs_ > 0 && now >= selfCheckDeadlineNs_) {
        LOGW("TouchMux 5s self-check timed out! Rolling back EVIOCGRAB safely.");
        selfCheckPending_.store(false);
        selfCheckRolledBack_.store(true);
        activeClickingRunning_ = false;
        activeRawMacroRunning_ = false;
        threadRunning_.store(false);
        engineState_.store(static_cast<int32_t>(EngineState::IDLE));
        return;
    }

    stepRpcGestures(now);
    stepVirtualTargets(now);
    stepRawMacro(now);
    rearmTimerFd();
}

void TouchMuxEngine::rearmTimerFd() {
    if (timerFd_ < 0) return;

    int64_t earliestNs = 0;
    auto considerDeadline = [&earliestNs](int64_t candidate) {
        if (candidate <= 0 || candidate == std::numeric_limits<int64_t>::max()) return;
        if (earliestNs == 0 || candidate < earliestNs) {
            earliestNs = candidate;
        }
    };

    if (selfCheckPending_.load() && selfCheckDeadlineNs_ > 0) {
        considerDeadline(selfCheckDeadlineNs_);
    }
    for (const auto& rg : rpcGestures_) {
        if (!rg.isHold) {
            considerDeadline(rg.nextDeadlineNs);
        }
    }
    if (activeRawMacroRunning_ && rawMacroNextDeadlineNs_ > 0) {
        considerDeadline(rawMacroNextDeadlineNs_);
    }
    if (activeClickingRunning_) {
        if (activeExecutionMode_ == ExecutionMode::SEQUENTIAL) {
            if (!stages_.empty()) {
                const auto& st = stages_[(activeStageIdx_ < stages_.size()) ? activeStageIdx_ : 0];
                if (st.inGap) {
                    considerDeadline(st.gapDeadlineNs);
                } else if (st.startDelayUntilNs > 0 && (st.stageDeadlineNs == 0 || st.targets.empty())) {
                    considerDeadline(st.startDelayUntilNs);
                } else {
                    if (st.startDelayUntilNs > 0) {
                        considerDeadline(st.startDelayUntilNs);
                    }
                    if (st.stageDeadlineNs > 0) {
                        considerDeadline(st.stageDeadlineNs);
                    }
                    for (const auto& vt : st.targets) {
                        if (!vt.config.enabled || vt.holdLockedDown || vt.finishedRounds) continue;
                        considerDeadline(vt.nextDeadlineNs);
                    }
                }
            }
        } else {
            for (const auto& vt : virtualTargets_) {
                if (!vt.config.enabled || vt.holdLockedDown || vt.finishedRounds) continue;
                considerDeadline(vt.nextDeadlineNs);
            }
        }
    }

    struct itimerspec its {};
    if (earliestNs > 0) {
        const int64_t now = nowMonotonicNs();
        int64_t deltaNs = earliestNs - now;
        if (deltaNs < 100000LL) {
            deltaNs = 100000LL;
        }
        its.it_value.tv_sec = static_cast<time_t>(deltaNs / 1000000000LL);
        its.it_value.tv_nsec = static_cast<long>(deltaNs % 1000000000LL);
    }
    timerfd_settime(timerFd_, 0, &its, nullptr);
}

void TouchMuxEngine::engineLoop() {
    setpriority(PRIO_PROCESS, 0, -10);

    constexpr int kMaxEvents = 8;
    struct epoll_event events[kMaxEvents];

    while (threadRunning_.load()) {
        int nfds = epoll_wait(epollFd_, events, kMaxEvents, -1);
        if (nfds < 0) {
            if (errno == EINTR) continue;
            LOGE("epoll_wait failed: %s", std::strerror(errno));
            break;
        }
        for (int i = 0; i < nfds; ++i) {
            int fd = events[i].data.fd;
            if (fd == physFd_) {
                handlePhysicalEvents();
            } else if (fd == timerFd_) {
                handleTimerEvents();
            } else if (fd == wakeFd_) {
                handleWakeSignal();
            } else if (uhidFd_ >= 0 && fd == uhidFd_) {
                handleUhidEvents();
            }
        }
    }

    forceReleaseAllSlotsAndSync();
    if (physFd_ >= 0) {
        ioctl(physFd_, EVIOCGRAB, 0);
    }
    if (uinputFd_ >= 0) {
        ioctl(uinputFd_, UI_DEV_DESTROY);
    }
    if (uhidFd_ >= 0) {
        struct uhid_event d {};
        d.type = UHID_DESTROY;
        ssize_t ignored = write(uhidFd_, &d, sizeof(d));
        (void)ignored;
    }
    closeAllFds();
    LOGI("TouchMux engineLoop exited cleanly and released EVIOCGRAB.");
}
}  // namespace touchmux
