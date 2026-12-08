#include "touch_mux_internal.h"

namespace touchmux {

namespace {

void appendHidItem(std::vector<uint8_t>& out, uint8_t tagBase, int32_t val) {
    if (val >= -128 && val <= 127) {
        out.push_back(static_cast<uint8_t>(tagBase | 0x01));
        out.push_back(static_cast<uint8_t>(val & 0xFF));
    } else if (val >= -32768 && val <= 32767) {
        out.push_back(static_cast<uint8_t>(tagBase | 0x02));
        out.push_back(static_cast<uint8_t>(val & 0xFF));
        out.push_back(static_cast<uint8_t>((val >> 8) & 0xFF));
    } else {
        out.push_back(static_cast<uint8_t>(tagBase | 0x03));
        const uint32_t u = static_cast<uint32_t>(val);
        out.push_back(static_cast<uint8_t>(u & 0xFF));
        out.push_back(static_cast<uint8_t>((u >> 8) & 0xFF));
        out.push_back(static_cast<uint8_t>((u >> 16) & 0xFF));
        out.push_back(static_cast<uint8_t>((u >> 24) & 0xFF));
    }
}

std::vector<uint8_t> buildUhidTouchDescriptor(int32_t minX,
                                              int32_t maxX,
                                              int32_t minY,
                                              int32_t maxY,
                                              uint8_t xyBits) {
    std::vector<uint8_t> r;
    r.reserve(512);

    // Usage Page (Digitizers), Usage (Touch Screen), Collection (Application)
    r.insert(r.end(), {0x05, 0x0D, 0x09, 0x04, 0xA1, 0x01});
    // Report ID (1): Multi-touch Input Frame
    r.insert(r.end(), {0x85, 0x01});

    for (int slot = 0; slot < kMaxUhidSlots; ++slot) {
        // Usage (Finger), Collection (Logical)
        r.insert(r.end(), {0x09, 0x22, 0xA1, 0x02});
        // Tip Switch (1 bit) + 7 padding bits
        r.insert(r.end(), {
            0x09, 0x42,        // Usage (Tip Switch)
            0x15, 0x00,        // Logical Min (0)
            0x25, 0x01,        // Logical Max (1)
            0x75, 0x01,        // Report Size (1)
            0x95, 0x01,        // Report Count (1)
            0x81, 0x02,        // Input (Data,Var,Abs)
            0x75, 0x07,        // Report Size (7)
            0x95, 0x01,        // Report Count (1)
            0x81, 0x03         // Input (Const,Ary,Abs)
        });
        // Contact Identifier (8 bits, 0..15)
        r.insert(r.end(), {
            0x09, 0x51,        // Usage (Contact Identifier)
            0x15, 0x00,        // Logical Min (0)
            0x25, 0x0F,        // Logical Max (15)
            0x75, 0x08,        // Report Size (8)
            0x95, 0x01,        // Report Count (1)
            0x81, 0x02         // Input (Data,Var,Abs)
        });
        // X coordinate
        r.insert(r.end(), {0x05, 0x01, 0x09, 0x30});  // Usage Page (Generic Desktop), Usage (X)
        appendHidItem(r, 0x14, minX);                  // Logical Min
        appendHidItem(r, 0x24, maxX);                  // Logical Max
        r.insert(r.end(), {0x35, 0x00});               // Physical Min (0)
        appendHidItem(r, 0x44, 1000);                  // Physical Max (1000)
        r.insert(r.end(), {0x75, xyBits, 0x95, 0x01, 0x81, 0x02});
        // Y coordinate
        r.insert(r.end(), {0x09, 0x31});               // Usage (Y)
        appendHidItem(r, 0x14, minY);                  // Logical Min
        appendHidItem(r, 0x24, maxY);                  // Logical Max
        r.insert(r.end(), {0x35, 0x00});
        appendHidItem(r, 0x44, 1000);
        r.insert(r.end(), {0x75, xyBits, 0x95, 0x01, 0x81, 0x02});
        // Tip Pressure (0..255)
        r.insert(r.end(), {
            0x05, 0x0D,        // Usage Page (Digitizers)
            0x09, 0x30,        // Usage (Tip Pressure)
            0x15, 0x00,
            0x26, 0xFF, 0x00,
            0x75, 0x08,
            0x95, 0x01,
            0x81, 0x02
        });
        // End Collection (Logical)
        r.push_back(0xC0);
    }

    // Contact Count (Input, 8 bits)
    r.insert(r.end(), {
        0x05, 0x0D,
        0x09, 0x54,            // Usage (Contact Count)
        0x15, 0x00,
        0x25, static_cast<uint8_t>(kMaxUhidSlots),
        0x75, 0x08,
        0x95, 0x01,
        0x81, 0x02
    });

    // Feature Report ID (2): Contact Count Maximum
    r.insert(r.end(), {
        0x85, 0x02,            // Report ID (2)
        0x09, 0x55,            // Usage (Contact Count Maximum)
        0x15, 0x00,
        0x25, static_cast<uint8_t>(kMaxUhidSlots),
        0x75, 0x08,
        0x95, 0x01,
        0xB1, 0x02             // Feature (Data,Var,Abs)
    });

    // End Collection (Application)
    r.push_back(0xC0);
    return r;
}

}  // namespace

bool TouchMuxEngine::setupUhidDevice(const DeviceDesc& desc, int& outErrno) {
    uhidFd_ = open("/dev/uhid", O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (uhidFd_ < 0) {
        outErrno = errno;
        lastError_ = formatErrno("open(/dev/uhid) failed", outErrno);
        return false;
    }

    const uint8_t xyBits = (desc.absX.minimum < 0 || desc.absX.maximum > 32767 ||
                            desc.absY.minimum < 0 || desc.absY.maximum > 32767)
                               ? 32
                               : 16;
    std::vector<uint8_t> rd = buildUhidTouchDescriptor(
        desc.absX.minimum,
        desc.absX.maximum,
        desc.absY.minimum,
        desc.absY.maximum,
        xyBits
    );

    if (rd.size() > HID_MAX_DESCRIPTOR_SIZE) {
        outErrno = EINVAL;
        lastError_ = "UHID report descriptor exceeded HID_MAX_DESCRIPTOR_SIZE";
        close(uhidFd_);
        uhidFd_ = -1;
        return false;
    }

    struct uhid_event ev {};
    ev.type = UHID_CREATE2;
    std::snprintf(reinterpret_cast<char*>(ev.u.create2.name),
                  sizeof(ev.u.create2.name),
                  "ZeroInterrupt_TouchMux_HID");
    std::snprintf(reinterpret_cast<char*>(ev.u.create2.phys),
                  sizeof(ev.u.create2.phys),
                  "uhid/touchmux");
    std::snprintf(reinterpret_cast<char*>(ev.u.create2.uniq),
                  sizeof(ev.u.create2.uniq),
                  "zi-mt-01");
    ev.u.create2.rd_size = static_cast<uint16_t>(rd.size());
    ev.u.create2.bus = BUS_VIRTUAL;
    // Use dedicated virtual IDs so OEM touch/THP services never mis-identify this HID device
    // as the physical touchscreen panel.
    ev.u.create2.vendor = 0x18D1;
    ev.u.create2.product = 0x4E12;
    ev.u.create2.version = 1;
    ev.u.create2.country = 0;
    std::memcpy(ev.u.create2.rd_data, rd.data(), rd.size());

    if (write(uhidFd_, &ev, sizeof(ev)) != static_cast<ssize_t>(sizeof(ev))) {
        outErrno = errno;
        lastError_ = formatErrno("write(UHID_CREATE2) failed", outErrno);
        close(uhidFd_);
        uhidFd_ = -1;
        return false;
    }

    // Actively service UHID_GET_REPORT (Feature Report Contact Count Maximum) across the 150ms settle window
    const int64_t settleDeadlineNs = nowMonotonicNs() + 150000000LL;
    struct pollfd pfd {uhidFd_, POLLIN, 0};
    while (true) {
        int64_t remainingMs = (settleDeadlineNs - nowMonotonicNs()) / 1000000LL;
        if (remainingMs <= 0) break;
        int rc = poll(&pfd, 1, static_cast<int>(std::min<int64_t>(remainingMs, 25)));
        if (rc > 0 && (pfd.revents & POLLIN)) {
            handleUhidEvents();
        }
    }
    handleUhidEvents();

    outErrno = 0;
    LOGI("Tier 2 UHID 10-finger touch digitizer created & settled (%zu-byte descriptor, xyBits=%u)",
         rd.size(), static_cast<unsigned>(xyBits));
    return true;
}

void TouchMuxEngine::handleUhidEvents() {
    if (uhidFd_ < 0) return;
    struct uhid_event ev {};
    while (true) {
        ssize_t n = read(uhidFd_, &ev, sizeof(ev));
        if (n < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;

        if (ev.type == UHID_GET_REPORT) {
            struct uhid_event reply {};
            reply.type = UHID_GET_REPORT_REPLY;
            reply.u.get_report_reply.id = ev.u.get_report.id;
            if (ev.u.get_report.rnum == 2 && ev.u.get_report.rtype == UHID_FEATURE_REPORT) {
                reply.u.get_report_reply.err = 0;
                reply.u.get_report_reply.size = 2;
                reply.u.get_report_reply.data[0] = 0x02;
                reply.u.get_report_reply.data[1] = static_cast<uint8_t>(kMaxUhidSlots);
                LOGI("UHID_GET_REPORT Feature rnum=2 -> Contact Count Max = %d", kMaxUhidSlots);
            } else {
                reply.u.get_report_reply.err = EIO;
                reply.u.get_report_reply.size = 0;
            }
            ssize_t ignored = write(uhidFd_, &reply, sizeof(reply));
            (void)ignored;
        }
    }
}


void TouchMuxEngine::flushUhidFrame() {
    if (uhidFd_ < 0 || !uhidDirty_) return;
    uhidDirty_ = false;

    const bool xy32 = (deviceDesc_.absX.minimum < 0 || deviceDesc_.absX.maximum > 32767 ||
                       deviceDesc_.absY.minimum < 0 || deviceDesc_.absY.maximum > 32767);
    const size_t xyBytes = xy32 ? 4 : 2;
    const size_t contactStride = 3 + 2 * xyBytes;
    const size_t reportLen = 1 + static_cast<size_t>(kMaxUhidSlots) * contactStride + 1;

    struct uhid_event ev {};
    ev.type = UHID_INPUT2;
    ev.u.input2.size = static_cast<uint16_t>(reportLen);
    uint8_t* data = ev.u.input2.data;
    std::memset(data, 0, reportLen);
    data[0] = 0x01;  // Report ID 1

    int activeCount = 0;
    for (int s = 0; s < kMaxUhidSlots; ++s) {
        uint8_t* slotPtr = data + 1 + static_cast<size_t>(s) * contactStride;
        slotPtr[1] = static_cast<uint8_t>(s & 0x0F);  // Fixed ContactID = s (0..9)
        if (muxSlots_[s].owner == SlotOwner::FREE) {
            slotPtr[0] = 0x00;  // Tip Switch = 0 (released/idle)
            continue;
        }
        slotPtr[0] = 0x01;  // Tip Switch = 1

        int32_t rx = std::clamp(muxSlots_[s].rawX, deviceDesc_.absX.minimum, deviceDesc_.absX.maximum);
        int32_t ry = std::clamp(muxSlots_[s].rawY, deviceDesc_.absY.minimum, deviceDesc_.absY.maximum);
        if (xy32) {
            std::memcpy(slotPtr + 2, &rx, 4);
            std::memcpy(slotPtr + 6, &ry, 4);
        } else {
            uint16_t rx16 = static_cast<uint16_t>(rx);
            uint16_t ry16 = static_cast<uint16_t>(ry);
            std::memcpy(slotPtr + 2, &rx16, 2);
            std::memcpy(slotPtr + 4, &ry16, 2);
        }

        uint8_t pByte = 40;
        if (deviceDesc_.hasPressure) {
            int64_t pSpan = static_cast<int64_t>(deviceDesc_.absPressure.maximum) - deviceDesc_.absPressure.minimum;
            if (pSpan > 0) {
                double normP = static_cast<double>(muxSlots_[s].pressure - deviceDesc_.absPressure.minimum) /
                               static_cast<double>(pSpan);
                pByte = static_cast<uint8_t>(std::clamp(std::llround(normP * 255.0), 1LL, 255LL));
            }
        }
        slotPtr[2 + 2 * xyBytes] = pByte;
        activeCount++;
    }

    if (activeCount == 0 && !uhidHadActiveContacts_) {
        return;
    }
    uhidHadActiveContacts_ = (activeCount > 0);
    data[1 + static_cast<size_t>(kMaxUhidSlots) * contactStride] = static_cast<uint8_t>(activeCount);

    ssize_t ignored = write(uhidFd_, &ev, sizeof(ev));
    (void)ignored;
}
}  // namespace touchmux
