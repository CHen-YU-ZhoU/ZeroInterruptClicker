#include "touch_mux_internal.h"

namespace touchmux {

bool TouchMuxEngine::setupUinputDevice(const DeviceDesc& desc, int& outErrno) {
    uinputFd_ = open("/dev/uinput", O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (uinputFd_ < 0) {
        outErrno = errno;
        lastError_ = formatErrno("open(/dev/uinput) failed", outErrno);
        return false;
    }

    auto setBitOrFail = [this, &outErrno](unsigned long req, int val, const char* label) -> bool {
        if (ioctl(uinputFd_, req, val) < 0) {
            outErrno = errno;
            lastError_ = formatErrno(label, outErrno);
            return false;
        }
        return true;
    };

    if (!setBitOrFail(UI_SET_EVBIT, EV_SYN, "UI_SET_EVBIT(EV_SYN)")) return false;
    if (!setBitOrFail(UI_SET_EVBIT, EV_KEY, "UI_SET_EVBIT(EV_KEY)")) return false;
    if (!setBitOrFail(UI_SET_EVBIT, EV_ABS, "UI_SET_EVBIT(EV_ABS)")) return false;

    if (!setBitOrFail(UI_SET_KEYBIT, BTN_TOUCH, "UI_SET_KEYBIT(BTN_TOUCH)")) return false;
    if (desc.hasBtnToolFinger) {
        ioctl(uinputFd_, UI_SET_KEYBIT, BTN_TOOL_FINGER);
    }

    if (ioctl(uinputFd_, UI_SET_PROPBIT, INPUT_PROP_DIRECT) < 0) {
        LOGW("UI_SET_PROPBIT(INPUT_PROP_DIRECT) warning: %s", std::strerror(errno));
    }

    if (!setBitOrFail(UI_SET_ABSBIT, ABS_MT_SLOT, "UI_SET_ABSBIT(ABS_MT_SLOT)")) return false;
    if (!setBitOrFail(UI_SET_ABSBIT, ABS_MT_TRACKING_ID, "UI_SET_ABSBIT(ABS_MT_TRACKING_ID)")) return false;
    if (!setBitOrFail(UI_SET_ABSBIT, ABS_MT_POSITION_X, "UI_SET_ABSBIT(ABS_MT_POSITION_X)")) return false;
    if (!setBitOrFail(UI_SET_ABSBIT, ABS_MT_POSITION_Y, "UI_SET_ABSBIT(ABS_MT_POSITION_Y)")) return false;

    if (desc.hasTouchMajor) ioctl(uinputFd_, UI_SET_ABSBIT, ABS_MT_TOUCH_MAJOR);
    if (desc.hasWidthMajor) ioctl(uinputFd_, UI_SET_ABSBIT, ABS_MT_WIDTH_MAJOR);
    if (desc.hasPressure) ioctl(uinputFd_, UI_SET_ABSBIT, ABS_MT_PRESSURE);

    bool configuredModern = false;
#if defined(UI_DEV_SETUP) && defined(UI_ABS_SETUP)
    {
        auto setupAbs = [this](uint16_t code, const struct input_absinfo& info) -> bool {
            struct uinput_abs_setup absSetup {};
            absSetup.code = code;
            absSetup.absinfo = info;
            return ioctl(uinputFd_, UI_ABS_SETUP, &absSetup) == 0;
        };

        struct input_absinfo slotInfo {};
        slotInfo.minimum = 0;
        slotInfo.maximum = kMaxUinputSlots - 1;

        struct input_absinfo trackInfo {};
        trackInfo.minimum = 0;
        trackInfo.maximum = 65535;

        bool absOk = setupAbs(ABS_MT_SLOT, slotInfo) &&
                     setupAbs(ABS_MT_TRACKING_ID, trackInfo) &&
                     setupAbs(ABS_MT_POSITION_X, desc.absX) &&
                     setupAbs(ABS_MT_POSITION_Y, desc.absY);

        if (absOk && desc.hasTouchMajor) setupAbs(ABS_MT_TOUCH_MAJOR, desc.absTouchMajor);
        if (absOk && desc.hasWidthMajor) setupAbs(ABS_MT_WIDTH_MAJOR, desc.absWidthMajor);
        if (absOk && desc.hasPressure) setupAbs(ABS_MT_PRESSURE, desc.absPressure);

        if (absOk) {
            struct uinput_setup devSetup {};
            std::snprintf(devSetup.name, UINPUT_MAX_NAME_SIZE, "ZeroInterrupt_TouchMux");
            // Never clone physical vendor/product/version: OEM THP daemons (e.g. Xiaomi Goodix
            // touchfeature-service matching 0xbeef:0xdead:0x28bb) scan /dev/input/event* by ID
            // on restart and will mis-bind to this uinput node if it spoofs the physical panel.
            devSetup.id.bustype = BUS_VIRTUAL;
            devSetup.id.vendor = 0x18D1;
            devSetup.id.product = 0x4E11;
            devSetup.id.version = 1;
            if (ioctl(uinputFd_, UI_DEV_SETUP, &devSetup) == 0) {
                configuredModern = true;
            }
        }
    }
#endif

    if (!configuredModern) {
        struct uinput_user_dev uidev {};
        std::snprintf(uidev.name, UINPUT_MAX_NAME_SIZE, "ZeroInterrupt_TouchMux");
        uidev.id.bustype = BUS_VIRTUAL;
        uidev.id.vendor = 0x18D1;
        uidev.id.product = 0x4E11;
        uidev.id.version = 1;

        uidev.absmin[ABS_MT_SLOT] = 0;
        uidev.absmax[ABS_MT_SLOT] = kMaxUinputSlots - 1;
        uidev.absmin[ABS_MT_TRACKING_ID] = 0;
        uidev.absmax[ABS_MT_TRACKING_ID] = 65535;

        uidev.absmin[ABS_MT_POSITION_X] = desc.absX.minimum;
        uidev.absmax[ABS_MT_POSITION_X] = desc.absX.maximum;
        uidev.absfuzz[ABS_MT_POSITION_X] = desc.absX.fuzz;
        uidev.absflat[ABS_MT_POSITION_X] = desc.absX.flat;

        uidev.absmin[ABS_MT_POSITION_Y] = desc.absY.minimum;
        uidev.absmax[ABS_MT_POSITION_Y] = desc.absY.maximum;
        uidev.absfuzz[ABS_MT_POSITION_Y] = desc.absY.fuzz;
        uidev.absflat[ABS_MT_POSITION_Y] = desc.absY.flat;

        if (desc.hasTouchMajor) {
            uidev.absmin[ABS_MT_TOUCH_MAJOR] = desc.absTouchMajor.minimum;
            uidev.absmax[ABS_MT_TOUCH_MAJOR] = desc.absTouchMajor.maximum;
            uidev.absfuzz[ABS_MT_TOUCH_MAJOR] = desc.absTouchMajor.fuzz;
            uidev.absflat[ABS_MT_TOUCH_MAJOR] = desc.absTouchMajor.flat;
        }
        if (desc.hasWidthMajor) {
            uidev.absmin[ABS_MT_WIDTH_MAJOR] = desc.absWidthMajor.minimum;
            uidev.absmax[ABS_MT_WIDTH_MAJOR] = desc.absWidthMajor.maximum;
        }
        if (desc.hasPressure) {
            uidev.absmin[ABS_MT_PRESSURE] = desc.absPressure.minimum;
            uidev.absmax[ABS_MT_PRESSURE] = desc.absPressure.maximum;
            uidev.absfuzz[ABS_MT_PRESSURE] = desc.absPressure.fuzz;
            uidev.absflat[ABS_MT_PRESSURE] = desc.absPressure.flat;
        }

        if (write(uinputFd_, &uidev, sizeof(uidev)) != static_cast<ssize_t>(sizeof(uidev))) {
            outErrno = errno;
            lastError_ = formatErrno("write(uinput_user_dev) failed", outErrno);
            return false;
        }
    }

    if (ioctl(uinputFd_, UI_DEV_CREATE) < 0) {
        outErrno = errno;
        lastError_ = formatErrno("ioctl(UI_DEV_CREATE) failed", outErrno);
        return false;
    }

    outErrno = 0;
    return true;
}


void TouchMuxEngine::queueEvent(uint16_t type, uint16_t code, int32_t value) {
    if (workerBackend_ != MuxBackendMode::UINPUT) {
        return;
    }
    struct input_event ev {};
    ev.type = type;
    ev.code = code;
    ev.value = value;
    pendingWrites_.push_back(ev);
}

void TouchMuxEngine::ensureUinputSlot(int slot) {
    if (workerBackend_ != MuxBackendMode::UINPUT) {
        return;
    }
    if (uinputCurrentSlot_ != slot) {
        queueEvent(EV_ABS, ABS_MT_SLOT, slot);
        uinputCurrentSlot_ = slot;
    }
}

void TouchMuxEngine::emitSlotDown(int slot,
                                  int32_t rx,
                                  int32_t ry,
                                  int32_t major,
                                  int32_t pressure,
                                  bool hasExactLogical,
                                  float lx,
                                  float ly) {
    if (slot < 0 || slot >= kMaxUinputSlots) return;
    muxSlots_[slot].rawX = rx;
    muxSlots_[slot].rawY = ry;
    muxSlots_[slot].major = major;
    muxSlots_[slot].pressure = pressure;
    muxSlots_[slot].hasExactLogical = hasExactLogical;
    muxSlots_[slot].exactLogicalX = lx;
    muxSlots_[slot].exactLogicalY = ly;

    uhidDirty_ = true;
    hybridDirty_ = true;

    if (workerBackend_ == MuxBackendMode::UINPUT) {
        ensureUinputSlot(slot);
        queueEvent(EV_ABS, ABS_MT_TRACKING_ID, muxSlots_[slot].trackingId);
        queueEvent(EV_ABS, ABS_MT_POSITION_X, rx);
        queueEvent(EV_ABS, ABS_MT_POSITION_Y, ry);
        if (deviceDesc_.hasTouchMajor) {
            queueEvent(EV_ABS, ABS_MT_TOUCH_MAJOR, major);
        }
        if (deviceDesc_.hasPressure) {
            queueEvent(EV_ABS, ABS_MT_PRESSURE, pressure);
        }
    }
}

void TouchMuxEngine::emitSlotMove(int slot,
                                  int32_t rx,
                                  int32_t ry,
                                  int32_t major,
                                  int32_t pressure,
                                  bool hasExactLogical,
                                  float lx,
                                  float ly) {
    if (slot < 0 || slot >= kMaxUinputSlots) return;
    muxSlots_[slot].rawX = rx;
    muxSlots_[slot].rawY = ry;
    muxSlots_[slot].major = major;
    muxSlots_[slot].pressure = pressure;
    muxSlots_[slot].hasExactLogical = hasExactLogical;
    muxSlots_[slot].exactLogicalX = lx;
    muxSlots_[slot].exactLogicalY = ly;

    uhidDirty_ = true;
    hybridDirty_ = true;

    if (workerBackend_ == MuxBackendMode::UINPUT) {
        ensureUinputSlot(slot);
        queueEvent(EV_ABS, ABS_MT_POSITION_X, rx);
        queueEvent(EV_ABS, ABS_MT_POSITION_Y, ry);
        if (deviceDesc_.hasTouchMajor) {
            queueEvent(EV_ABS, ABS_MT_TOUCH_MAJOR, major);
        }
        if (deviceDesc_.hasPressure) {
            queueEvent(EV_ABS, ABS_MT_PRESSURE, pressure);
        }
    }
}

void TouchMuxEngine::emitSlotUp(int slot) {
    if (slot < 0 || slot >= kMaxUinputSlots) return;
    if (workerBackend_ == MuxBackendMode::UINPUT) {
        ensureUinputSlot(slot);
        queueEvent(EV_ABS, ABS_MT_TRACKING_ID, -1);
    }
    releaseSlot(slot);
    uhidDirty_ = true;
    hybridDirty_ = true;
}


void TouchMuxEngine::emitSyncAndFlush() {
    publishSlotSnapshotIfChanged(nowMonotonicNs());

    if (workerBackend_ == MuxBackendMode::UHID) {
        pendingWrites_.clear();
        flushUhidFrame();
        return;
    }

    if (workerBackend_ == MuxBackendMode::HYBRID) {
        pendingWrites_.clear();
        flushHybridFrame();
        return;
    }

    // Tier 1: uinput incremental EV_SYN frame
    if (pendingWrites_.empty()) {
        return;
    }
    const bool anyActive = countActiveSlots() > 0;
    if (anyActive != btnTouchSent_) {
        queueEvent(EV_KEY, BTN_TOUCH, anyActive ? 1 : 0);
        if (deviceDesc_.hasBtnToolFinger) {
            queueEvent(EV_KEY, BTN_TOOL_FINGER, anyActive ? 1 : 0);
        }
        btnTouchSent_ = anyActive;
    }
    queueEvent(EV_SYN, SYN_REPORT, 0);

    const uint8_t* ptr = reinterpret_cast<const uint8_t*>(pendingWrites_.data());
    size_t remaining = pendingWrites_.size() * sizeof(struct input_event);
    while (remaining > 0) {
        ssize_t written = write(uinputFd_, ptr, remaining);
        if (written > 0) {
            ptr += written;
            remaining -= static_cast<size_t>(written);
        } else if (errno == EINTR) {
            continue;
        } else {
            break;
        }
    }
    pendingWrites_.clear();
}
}  // namespace touchmux
