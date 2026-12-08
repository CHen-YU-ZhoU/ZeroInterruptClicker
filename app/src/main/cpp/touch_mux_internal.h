#ifndef ZERO_INTERRUPT_TOUCH_MUX_INTERNAL_H
#define ZERO_INTERRUPT_TOUCH_MUX_INTERNAL_H

#include "touch_mux.h"
#include "coord_transform.h"

#include <algorithm>
#include <array>
#include <cerrno>
#include <cmath>
#include <csignal>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <iomanip>
#include <limits>
#include <linux/uhid.h>
#include <linux/uinput.h>
#include <poll.h>
#include <sstream>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/timerfd.h>
#include <time.h>
#include <unistd.h>

#include <android/log.h>

#define LOG_TAG "TouchMuxNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#ifndef INPUT_PROP_DIRECT
#define INPUT_PROP_DIRECT 0x01
#endif

#ifndef UI_SET_PROPBIT
#define UI_SET_PROPBIT _IOW(UINPUT_IOCTL_BASE, 110, int)
#endif

#ifndef SYN_DROPPED
#define SYN_DROPPED 3
#endif

#ifndef SYN_MT_REPORT
#define SYN_MT_REPORT 2
#endif

#ifndef KEY_VOLUMEDOWN
#define KEY_VOLUMEDOWN 114
#endif

#ifndef EVIOCGMTSLOTS
#define EVIOCGMTSLOTS(len) _IOC(_IOC_READ, 'E', 0x0a, len)
#endif

namespace touchmux {

constexpr int32_t kAndroidActionDown = 0;
constexpr int32_t kAndroidActionUp = 1;
constexpr int32_t kAndroidActionMove = 2;
constexpr int32_t kAndroidActionPointerDown = 5;
constexpr int32_t kAndroidActionPointerUp = 6;
constexpr int32_t kAndroidActionPointerIndexShift = 8;

constexpr int64_t kSwipeStepNs = 4000000LL;               // 4ms high-density interpolation (~250Hz)
constexpr int64_t kVolDoubleTapWindowNs = 420000000LL;    // 420ms double-tap window
constexpr int64_t kVolEmergencyHoldNs = 3000000000LL;     // 3.0s hold for EVIOCGRAB emergency release
constexpr int64_t kTargetTapDebounceNs = 60000000LL;      // 60ms debounce for ultra-responsive target-zone tap toggle

constexpr size_t kBitFieldBytes(size_t maxBit) {
    return (maxBit + 7) / 8 + 1;
}

template <size_t N>
inline bool testBit(const std::array<uint8_t, N>& bits, size_t bit) {
    const size_t byteIdx = bit / 8;
    if (byteIdx >= bits.size()) {
        return false;
    }
    return (bits[byteIdx] & (1u << (bit % 8))) != 0;
}

inline std::string formatErrno(const char* prefix, int err) {
    return std::string(prefix) + ": " + std::strerror(err) + " (errno=" + std::to_string(err) + ")";
}

inline std::string readProcCmdline(const char* cmdlinePath) {
    int fd = open(cmdlinePath, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return "";
    }
    char buf[256] = {};
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) {
        return "";
    }
    size_t len = 0;
    while (len < static_cast<size_t>(n) && buf[len] != '\0') {
        ++len;
    }
    while (len > 0 && (buf[len - 1] == ' ' || buf[len - 1] == '\r' || buf[len - 1] == '\n')) {
        --len;
    }
    return std::string(buf, len);
}

inline std::mutex& cleanupMutex() {
    static std::mutex m;
    return m;
}

}  // namespace touchmux

#endif  // ZERO_INTERRUPT_TOUCH_MUX_INTERNAL_H
