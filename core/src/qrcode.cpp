#include "zzt_qrcode/qrcode.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include <exception>
#include <new>

#include "handle.h"
#include "inference_profile.h"
#include "logger.h"
#include "opencv2/wechat_qrcode.hpp"
#include "qrcode_result.h"
#include "simpleocv.h"
#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
#include "porting_eval_hooks.h"
#endif

namespace {

thread_local zzt::qrcode::LogContext g_log_context{};
thread_local const char* g_log_operation = "";
struct LogContextScope {
    zzt::qrcode::LogContext saved;
    const char* saved_operation;
    explicit LogContextScope(zzt::qrcode::LogContext value, const char* operation = "")
        : saved(std::move(g_log_context)), saved_operation(g_log_operation) {
        g_log_context = std::move(value);
        g_log_operation = operation;
    }
    ~LogContextScope() { g_log_context = std::move(saved); g_log_operation = saved_operation; }
};

bool can_log(zzt_qrcode_log_level_t level) {
    return zzt::qrcode::can_log(g_log_context, level);
}

void dispatch_log(zzt_qrcode_log_level_t level, const std::string& message) {
    zzt::qrcode::dispatch_log(g_log_context, g_log_operation, level, ZZT_QRCODE_OK, message);
}

struct TimingGate {
    bool enabled;
    std::chrono::steady_clock::time_point start;
    TimingGate(zzt_qrcode_log_level_t level) : enabled(can_log(level)) {
        if (enabled) start = std::chrono::steady_clock::now();
    }
    double elapsed_ms() const {
        return enabled ? std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count() : 0.0;
    }
};

// Severity policy mirrors the published C ABI: verbose phase timings, debug
// successful decode completions, and info detector lifecycle transitions.
struct DecodeOperationLogger {
    const char* operation;
    bool enabled;
    std::chrono::steady_clock::time_point start;
    explicit DecodeOperationLogger(const char* value)
        : operation(value),
          enabled(can_log(ZZT_QRCODE_LOG_LEVEL_DEBUG)) {
        if (enabled) start = std::chrono::steady_clock::now();
    }
    void complete(size_t result_count) const noexcept {
        if (!enabled) return;
        try {
            zzt::qrcode::dispatch_log(
                    g_log_context, operation, ZZT_QRCODE_LOG_LEVEL_DEBUG, ZZT_QRCODE_OK,
                    std::string(operation) + ": completed (result_count=" + std::to_string(result_count) +
                            ", total_duration_ms=" +
                            std::to_string(std::chrono::duration<double, std::milli>(
                                                   std::chrono::steady_clock::now() - start)
                                                   .count()) +
                            ")");
        } catch (...) {
        }
    }
};

template <typename BuildMessage>
static void safe_dispatch_log(const zzt::qrcode::LogContext& ctx, const char* op,
                              zzt_qrcode_log_level_t level, zzt_qrcode_error_t error,
                              BuildMessage&& build) noexcept {
    try {
        zzt::qrcode::dispatch_log(ctx, op, level, error, build());
    } catch (...) {
    }
}

template <typename BuildMessage>
static void log_verbose(BuildMessage&& build) noexcept {
    safe_dispatch_log(g_log_context, g_log_operation, ZZT_QRCODE_LOG_LEVEL_VERBOSE, ZZT_QRCODE_OK,
                      std::forward<BuildMessage>(build));
}

static bool is_path_decode_function(const char* fn) noexcept {
    return std::strcmp(fn, "zzt_qrcode_detect_and_decode_path_u8") == 0 ||
           std::strcmp(fn, "zzt_qrcode_detect_and_decode_path_u16") == 0;
}
static void log_exception(const char* fn, const std::exception& e) noexcept {
    try { zzt::qrcode::dispatch_log(g_log_context, fn, ZZT_QRCODE_LOG_LEVEL_ERROR,
          dynamic_cast<const std::bad_alloc*>(&e) ? ZZT_QRCODE_ERROR_OUT_OF_MEMORY : ZZT_QRCODE_ERROR_INTERNAL,
          is_path_decode_function(fn) ? std::string("Exception in ") + fn : std::string("Exception in ") + fn + ": " + e.what()); } catch (...) {}
}
static void log_unknown(const char* fn) noexcept { try { zzt::qrcode::dispatch_log(g_log_context, fn, ZZT_QRCODE_LOG_LEVEL_ERROR, ZZT_QRCODE_ERROR_INTERNAL, std::string("Unknown exception in ") + fn); } catch (...) {} }
static void log_warn_int(const char* fn, const char* reason, const char* name, int value) noexcept { try { zzt::qrcode::dispatch_log(g_log_context, fn, ZZT_QRCODE_LOG_LEVEL_WARN, ZZT_QRCODE_ERROR_INVALID_ARGUMENT, std::string("Warning in ") + fn + ": " + reason + " (" + name + "=" + std::to_string(value) + ")"); } catch (...) {} }
static void log_warn_pixels(const char* fn, zzt_qrcode_error_t error, const char* reason,
                            zzt_qrcode_pixel_format_t format, int width, int height, int stride) noexcept {
    try { zzt::qrcode::dispatch_log(g_log_context, fn, ZZT_QRCODE_LOG_LEVEL_WARN, error,
        std::string("Warning in ") + fn + ": " + reason + " (format=" + std::to_string(static_cast<int>(format)) +
        ", width=" + std::to_string(width) + ", height=" + std::to_string(height) + ", stride=" + std::to_string(stride) + ")"); } catch (...) {}
}
static void log_warn(const char* fn, zzt_qrcode_error_t error, const char* reason) noexcept {
    try { zzt::qrcode::dispatch_log(g_log_context, fn, ZZT_QRCODE_LOG_LEVEL_WARN, error, std::string("Warning in ") + fn + ": " + reason); } catch (...) {}
}
static void log_warn_index(const char* fn, int index, size_t count) noexcept { try { zzt::qrcode::dispatch_log(g_log_context, fn, ZZT_QRCODE_LOG_LEVEL_WARN, ZZT_QRCODE_ERROR_INVALID_INDEX, std::string("Warning in ") + fn + ": invalid result index (index=" + std::to_string(index) + ", count=" + std::to_string(count) + ")"); } catch (...) {} }

static int bytes_per_pixel(zzt_qrcode_pixel_format_t format) {
    switch (format) {
        case ZZT_QRCODE_PIXEL_GRAY:
            return 1;
        case ZZT_QRCODE_PIXEL_RGB:
        case ZZT_QRCODE_PIXEL_BGR:
            return 3;
        case ZZT_QRCODE_PIXEL_RGBA:
        case ZZT_QRCODE_PIXEL_BGRA:
        case ZZT_QRCODE_PIXEL_ARGB:
        case ZZT_QRCODE_PIXEL_ABGR:
            return 4;
        default:
            return 0;
    }
}

struct PixelView {
    const unsigned char* pixels = nullptr;
    int width = 0;
    int height = 0;
    size_t stride = 0;
    size_t row_bytes = 0;
    int origin_x = 0;
    int origin_y = 0;
};

static bool validate_and_resolve_pixel_view(
        const unsigned char* pixels, zzt_qrcode_pixel_format_t format, int width, int height,
        int stride, zzt_qrcode_row_order_t order, PixelView& out_view, const char*& out_reason,
        const zzt_qrcode_region_t* region) {
    auto invalid = [&](const char* reason) {
        out_reason = reason;
        return false;
    };
    if (!pixels) return invalid("null pixels pointer");
    if (width <= 0 || height <= 0) return invalid("invalid dimensions");
    const int bpp = bytes_per_pixel(format);
    if (!bpp) return invalid("unsupported pixel format");
    if (order != ZZT_QRCODE_ROW_ORDER_TOP_DOWN && order != ZZT_QRCODE_ROW_ORDER_BOTTOM_UP)
        return invalid("invalid row order");
    const uint64_t row = static_cast<uint64_t>(width) * bpp;
    if (stride < 0 || (stride && static_cast<uint64_t>(stride) < row)) return invalid("invalid stride");
    const uint64_t step = stride ? static_cast<uint64_t>(stride) : row;
    // Check the last active byte and leave room for simpleocv allocation metadata.
    if (step > SIZE_MAX || static_cast<uint64_t>(width) * height > SIZE_MAX - 16u ||
        static_cast<uint64_t>(height - 1) * step > SIZE_MAX - row)
        return invalid("pixel layout overflow");
    if (!region) {
        out_view = {pixels, width, height, static_cast<size_t>(step), static_cast<size_t>(row)};
        return true;
    }
    const auto& r = *region;
    if (r.x < 0 || r.y < 0 || r.width <= 0 || r.height <= 0 ||
        r.x > width || r.y > height || r.width > width - r.x || r.height > height - r.y)
        return invalid("invalid roi");

    // The parent span bounds the offset. Keep its pitch even for packed parents.
    const size_t first_row = order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP ? height - r.y - r.height : r.y;
    const size_t offset = first_row * static_cast<size_t>(step) + static_cast<size_t>(r.x) * bpp;
    out_view = {pixels + offset, r.width, r.height, static_cast<size_t>(step),
                static_cast<size_t>(r.width) * bpp, r.x, r.y};
    return true;
}

#if defined(_MSC_VER) || defined(__GNUC__) || defined(__clang__)
#define ZZT_RESTRICT __restrict
#else
#define ZZT_RESTRICT
#endif

// A synchronous log sink can re-enter the decoder while the outer image is live.
thread_local std::vector<unsigned char> g_gray_scratch;
thread_local bool g_gray_scratch_in_use = false;
constexpr size_t kMaxScratchBytes = 4u * 1024u * 1024u;

class ScopedGrayBuffer {
    bool active_ = false;
public:
    bool acquire(int width, int height, cv::Mat& img) {
        const size_t bytes = static_cast<size_t>(width) * height;
        if (g_gray_scratch_in_use || bytes > kMaxScratchBytes) {
            img.create(height, width, CV_8UC1);
            return !img.empty();
        }
        // Avoid vector's geometric growth past the cap and re-zeroing smaller frames.
        if (g_gray_scratch.size() < bytes)
            g_gray_scratch = std::vector<unsigned char>(bytes);
        g_gray_scratch_in_use = active_ = true;
        img = cv::Mat(height, width, CV_8UC1, g_gray_scratch.data());
        return true;
    }
    ~ScopedGrayBuffer() {
        if (active_) g_gray_scratch_in_use = false;
    }
};

template <bool BottomUp>
static void copy_gray_pixels(const unsigned char* ZZT_RESTRICT src, int width, int height, size_t src_stride,
                             unsigned char* ZZT_RESTRICT dst) {
    const size_t w = static_cast<size_t>(width);
    const size_t h = static_cast<size_t>(height);
    for (size_t y = 0; y < h; ++y) {
        const size_t src_y = BottomUp ? h - 1 - y : y;
        std::memcpy(dst + y * w, src + src_y * src_stride, w);
    }
}

template <int Step, int RIdx, int GIdx, int BIdx, bool BottomUp>
static void convert_pixels_to_gray(const unsigned char* ZZT_RESTRICT src, int width, int height, size_t src_stride,
                                   unsigned char* ZZT_RESTRICT dst) {
    const size_t w = static_cast<size_t>(width);
    const size_t h = static_cast<size_t>(height);
    const size_t row_bytes = w * static_cast<size_t>(Step);
    if (!BottomUp && src_stride == row_bytes) {
        const size_t total = w * h;
        for (size_t i = 0; i < total; ++i) {
            const unsigned char* p = src + i * static_cast<size_t>(Step);
            dst[i] = static_cast<unsigned char>((static_cast<unsigned int>(p[RIdx]) * 77u +
                                                 static_cast<unsigned int>(p[GIdx]) * 150u +
                                                 static_cast<unsigned int>(p[BIdx]) * 29u) >> 8);
        }
        return;
    }
    for (size_t y = 0; y < h; ++y) {
        const size_t src_y = BottomUp ? h - 1 - y : y;
        const unsigned char* row = src + src_y * src_stride;
        unsigned char* out = dst + y * w;
        for (size_t x = 0; x < w; ++x) {
            const unsigned char* p = row + x * static_cast<size_t>(Step);
            out[x] = static_cast<unsigned char>((static_cast<unsigned int>(p[RIdx]) * 77u +
                                                 static_cast<unsigned int>(p[GIdx]) * 150u +
                                                 static_cast<unsigned int>(p[BIdx]) * 29u) >> 8);
        }
    }
}

template <bool BottomUp>
static void prepare_gray_pixels(const unsigned char* src, zzt_qrcode_pixel_format_t format,
                                int w, int h, size_t step, unsigned char* dst) {
    switch (format) {
        case ZZT_QRCODE_PIXEL_GRAY: return copy_gray_pixels<BottomUp>(src, w, h, step, dst);
        case ZZT_QRCODE_PIXEL_RGB:  return convert_pixels_to_gray<3, 0, 1, 2, BottomUp>(src, w, h, step, dst);
        case ZZT_QRCODE_PIXEL_BGR:  return convert_pixels_to_gray<3, 2, 1, 0, BottomUp>(src, w, h, step, dst);
        case ZZT_QRCODE_PIXEL_RGBA: return convert_pixels_to_gray<4, 0, 1, 2, BottomUp>(src, w, h, step, dst);
        case ZZT_QRCODE_PIXEL_BGRA: return convert_pixels_to_gray<4, 2, 1, 0, BottomUp>(src, w, h, step, dst);
        case ZZT_QRCODE_PIXEL_ARGB: return convert_pixels_to_gray<4, 1, 2, 3, BottomUp>(src, w, h, step, dst);
        case ZZT_QRCODE_PIXEL_ABGR: return convert_pixels_to_gray<4, 3, 2, 1, BottomUp>(src, w, h, step, dst);
    }
}

static bool utf16_to_utf8(const char16_t* src, std::string& out) {
    out.clear();
    if (src == nullptr) {
        return false;
    }
    for (size_t i = 0; src[i] != 0; ++i) {
        uint32_t cp = static_cast<uint16_t>(src[i]);
        if (cp >= 0xD800u && cp <= 0xDBFFu) {
            const uint16_t lo = static_cast<uint16_t>(src[i + 1]);
            if (lo < 0xDC00u || lo > 0xDFFFu) {
                return false;
            }
            cp = 0x10000u + (((cp - 0xD800u) << 10) | (lo - 0xDC00u));
            ++i;
        } else if (cp >= 0xDC00u && cp <= 0xDFFFu) {
            return false;
        }

        if (cp <= 0x7Fu) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FFu) {
            out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp <= 0xFFFFu) {
            out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else {
            out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    }
    return true;
}

}  // namespace

#ifdef ZZT_QRCODE_ENABLE_PORTING_EVAL_HOOKS
namespace zzt::qrcode::eval_hooks {

void convert_rgb_to_gray_u8(const unsigned char* rgb, int width, int height, unsigned char* gray) {
    if (!rgb || !gray || width <= 0 || height <= 0) {
        return;
    }
    convert_pixels_to_gray<3, 0, 1, 2, false>(rgb, width, height,
                                               static_cast<size_t>(width) * 3u, gray);
}

}  // namespace zzt::qrcode::eval_hooks
#endif

template <typename F>

static zzt_qrcode_error_t catch_exceptions(const char* fn, F&& body) {
    try {
        return body();
    } catch (const std::bad_alloc& e) {
        log_exception(fn, e);
        return ZZT_QRCODE_ERROR_OUT_OF_MEMORY;
    } catch (const std::exception& e) {
        log_exception(fn, e);
        return ZZT_QRCODE_ERROR_INTERNAL;
    } catch (...) {
        log_unknown(fn);
        return ZZT_QRCODE_ERROR_INTERNAL;
    }
}

struct WeChatQRCode : cv::wechat_qrcode::WeChatQRCode, zzt::qrcode::Handle<WeChatQRCode, zzt_qrcode_detector_h> {
    zzt::qrcode::LogRoute route;
    uint64_t detector_id;
    explicit WeChatQRCode(zzt::qrcode::LogRoute value = {}) : route(std::move(value)), detector_id(zzt::qrcode::generate_object_id()) {}
};
struct QrcodeResultList : std::vector<std::shared_ptr<zzt::qrcode::QrcodeResult>>,
                          zzt::qrcode::Handle<QrcodeResultList, zzt_qrcode_result_h> {
    zzt::qrcode::LogRoute route;
    uint64_t detector_id = 0;
    uint64_t result_id;
    QrcodeResultList() : result_id(zzt::qrcode::generate_object_id()) {}
    QrcodeResultList(const std::vector<std::shared_ptr<zzt::qrcode::QrcodeResult>>& values,
                     zzt::qrcode::LogRoute value, uint64_t detector)
        : std::vector<std::shared_ptr<zzt::qrcode::QrcodeResult>>(values), route(std::move(value)),
          detector_id(detector), result_id(zzt::qrcode::generate_object_id()) {}
    QrcodeResultList(std::vector<std::shared_ptr<zzt::qrcode::QrcodeResult>>&& values,
                     zzt::qrcode::LogRoute value, uint64_t detector)
        : std::vector<std::shared_ptr<zzt::qrcode::QrcodeResult>>(std::move(values)), route(std::move(value)),
          detector_id(detector), result_id(zzt::qrcode::generate_object_id()) {}
};
zzt::qrcode::LogContext context_from_detector(const std::shared_ptr<WeChatQRCode>& value) {
    return value ? zzt::qrcode::LogContext{value->route, value->detector_id, 0} : zzt::qrcode::LogContext{};
}
zzt::qrcode::LogContext context_from_result(const std::shared_ptr<QrcodeResultList>& value) {
    return value ? zzt::qrcode::LogContext{value->route, value->detector_id, value->result_id}
                 : zzt::qrcode::LogContext{};
}

static zzt_qrcode_error_t create_detector(
        const zzt_qrcode_detector_options_t* options, zzt_qrcode_detector_h* out_detector, const char* op) {
    if (!out_detector) {
        safe_dispatch_log({}, op, ZZT_QRCODE_LOG_LEVEL_WARN, ZZT_QRCODE_ERROR_INVALID_ARGUMENT,
                          [&] { return std::string("Warning in ") + op + ": null out_detector pointer"; });
        return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    }
    *out_detector = nullptr;
    zzt::qrcode::LogRoute route;
    if (options) {
        if (options->struct_size < sizeof(*options)) {
            safe_dispatch_log({}, op, ZZT_QRCODE_LOG_LEVEL_WARN, ZZT_QRCODE_ERROR_INVALID_ARGUMENT,
                              [&] { return std::string("Warning in ") + op + ": invalid options struct size"; });
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        route.custom_logger = zzt::qrcode::lookup_logger(options->logger);
        if (options->logger && !route.custom_logger) {
            safe_dispatch_log({}, op, ZZT_QRCODE_LOG_LEVEL_WARN, ZZT_QRCODE_ERROR_INVALID_HANDLE,
                              [&] { return std::string("Warning in ") + op + ": invalid logger handle"; });
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }
        if ((options->log_flags & ~ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME) != 0) {
            safe_dispatch_log({route, 0, 0}, op, ZZT_QRCODE_LOG_LEVEL_WARN, ZZT_QRCODE_ERROR_INVALID_ARGUMENT,
                              [&] { return std::string("Warning in ") + op + ": invalid log flags"; });
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        route.propagate_to_runtime = (options->log_flags & ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME) != 0;
    }
    try {
        auto [handle, detector_ptr] = WeChatQRCode::create_handle_with_ptr(route);
        *out_detector = handle;
        const auto context = context_from_detector(detector_ptr);
        if (!detector_ptr->isNNDetectorLoaded()) {
            safe_dispatch_log(context, op, ZZT_QRCODE_LOG_LEVEL_WARN, ZZT_QRCODE_OK, [&] {
                return std::string("Warning in ") + op +
                       ": SSD detector model initialization failed; falling back to full-image decoding";
            });
        }
        if (!detector_ptr->isNNSuperResolutionLoaded()) {
            safe_dispatch_log(context, op, ZZT_QRCODE_LOG_LEVEL_WARN, ZZT_QRCODE_OK, [&] {
                return std::string("Warning in ") + op +
                       ": super-resolution model initialization failed; falling back to bicubic scaling";
            });
        }
        safe_dispatch_log(context, op, ZZT_QRCODE_LOG_LEVEL_INFO, ZZT_QRCODE_OK,
                          [&] { return std::string(op) + ": detector created"; });
        return ZZT_QRCODE_OK;
    } catch (const std::bad_alloc&) {
        safe_dispatch_log({route, 0, 0}, op, ZZT_QRCODE_LOG_LEVEL_ERROR, ZZT_QRCODE_ERROR_OUT_OF_MEMORY,
                          [&] { return std::string("Exception in ") + op + ": out of memory"; });
        return ZZT_QRCODE_ERROR_OUT_OF_MEMORY;
    } catch (const std::exception& e) {
        safe_dispatch_log({route, 0, 0}, op, ZZT_QRCODE_LOG_LEVEL_ERROR, ZZT_QRCODE_ERROR_INTERNAL,
                          [&] { return std::string("Exception in ") + op + ": " + e.what(); });
        return ZZT_QRCODE_ERROR_INTERNAL;
    } catch (...) {
        safe_dispatch_log({route, 0, 0}, op, ZZT_QRCODE_LOG_LEVEL_ERROR, ZZT_QRCODE_ERROR_INTERNAL,
                          [&] { return std::string("Unknown exception in ") + op; });
        return ZZT_QRCODE_ERROR_INTERNAL;
    }
}

zzt_qrcode_error_t zzt_qrcode_create_detector_with_options(
        const zzt_qrcode_detector_options_t* options, zzt_qrcode_detector_h* out_detector) {
    return create_detector(options, out_detector, "zzt_qrcode_create_detector_with_options");
}

zzt_qrcode_detector_h zzt_qrcode_create_detector() {
    zzt_qrcode_detector_h detector = nullptr;
    return create_detector(nullptr, &detector, "zzt_qrcode_create_detector") == ZZT_QRCODE_OK ? detector : nullptr;
}

zzt_qrcode_error_t zzt_qrcode_release_detector(zzt_qrcode_detector_h detector) {
    auto released = WeChatQRCode::take_handle(detector);
    const auto context = context_from_detector(released);
    LogContextScope log_scope(context, "zzt_qrcode_release_detector");
    return catch_exceptions("zzt_qrcode_release_detector", [&] {
        if (!released) {
            log_warn("zzt_qrcode_release_detector", ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid detector handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }
        released.reset();
        safe_dispatch_log(context, "zzt_qrcode_release_detector", ZZT_QRCODE_LOG_LEVEL_INFO, ZZT_QRCODE_OK,
                          [] { return std::string("zzt_qrcode_release_detector: detector released"); });
        return ZZT_QRCODE_OK;
    });
}

static zzt_qrcode_error_t qrcode_detect_and_decode_internal(
        const char* fn, const std::shared_ptr<WeChatQRCode>& detector_ptr, cv::Mat &img,
        zzt_qrcode_result_h *out_result, size_t* out_result_count, int origin_x = 0, int origin_y = 0) {
    if (out_result == nullptr) {
        log_warn(fn, ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null out_result pointer");
        return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    }
    *out_result = nullptr;

    if (detector_ptr == nullptr) {
        log_warn(fn, ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid detector handle");
        return ZZT_QRCODE_ERROR_INVALID_HANDLE;
    }

    if (img.empty()) {
        log_warn(fn, ZZT_QRCODE_ERROR_DECODE_FAILED, "image decode failed");
        return ZZT_QRCODE_ERROR_DECODE_FAILED;
    }

    std::vector<cv::Mat> points;
    std::vector<std::string> results;
    {
        TimingGate detect_timing(ZZT_QRCODE_LOG_LEVEL_VERBOSE);
        results = detector_ptr->detectAndDecode(img, points);
        if (detect_timing.enabled) {
            log_verbose([&] {
                return std::string(fn) + ": internal detectAndDecode duration: " +
                       std::to_string(detect_timing.elapsed_ms()) + " ms";
            });
        }
    }

    ZZT_PROFILE_STAGE(result_ns);
    size_t result_len = results.size();
    QrcodeResultList result_vector;
    if (result_len > 0) {
        result_vector.reserve(result_len);
        for (int i = 0; i < result_len; ++i) {
            if (origin_x || origin_y) {
                for (int j = 0; j < points[i].rows; ++j) {
                    float* point = points[i].ptr<float>(j);
                    point[0] += static_cast<float>(origin_x);
                    point[1] += static_cast<float>(origin_y);
                }
            }
            result_vector.emplace_back(std::make_shared<zzt::qrcode::QrcodeResult>(results[i], points[i]));
        }
    }
    *out_result = QrcodeResultList::create_handle(std::move(result_vector), detector_ptr->route, detector_ptr->detector_id);
    *out_result_count = result_len;
    ZZT_PROFILE_SET(decoded_count, static_cast<uint32_t>(result_len));
    return ZZT_QRCODE_OK;
}

zzt_qrcode_error_t
zzt_qrcode_detect_and_decode_data(zzt_qrcode_detector_h detector, const unsigned char *data, int data_len,
                                  zzt_qrcode_result_h *out_result) {
    ZZT_PROFILE_CALL_GUARD();
    auto detector_ptr = WeChatQRCode::get(detector);
    LogContextScope log_scope(context_from_detector(detector_ptr), "zzt_qrcode_detect_and_decode_data");
    DecodeOperationLogger operation_logger("zzt_qrcode_detect_and_decode_data");
    return catch_exceptions("zzt_qrcode_detect_and_decode_data", [&] {
        if (out_result == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_data", ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null out_result pointer");
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        *out_result = nullptr;

        if (data == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_data", ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null data pointer");
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        if (data_len <= 0) {
            log_warn_int("zzt_qrcode_detect_and_decode_data", "invalid data length", "data_len", data_len);
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        if (detector_ptr == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_data", ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid detector handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }

        cv::Mat img;
        {
            TimingGate decode_timing(ZZT_QRCODE_LOG_LEVEL_VERBOSE);
            {
                ZZT_PROFILE_STAGE(prep_ns);
                std::vector bytes_vector(data, data + data_len);
                img = cv::imdecode(bytes_vector, cv::IMREAD_GRAYSCALE);
            }
            if (decode_timing.enabled) {
                log_verbose([&] {
                    return "zzt_qrcode_detect_and_decode_data: image decode/preparation duration: " +
                           std::to_string(decode_timing.elapsed_ms()) + " ms";
                });
            }
        }

        if (img.empty()) {
            log_warn("zzt_qrcode_detect_and_decode_data", ZZT_QRCODE_ERROR_DECODE_FAILED, "encoded image decode failed");
            return ZZT_QRCODE_ERROR_DECODE_FAILED;
        }

        size_t result_count = 0;
        const auto error = qrcode_detect_and_decode_internal(
                "zzt_qrcode_detect_and_decode_data", detector_ptr, img, out_result, &result_count);
        if (error == ZZT_QRCODE_OK) operation_logger.complete(result_count);
        return error;
    });
}

zzt_qrcode_error_t
zzt_qrcode_detect_and_decode_path_u8(zzt_qrcode_detector_h detector, const char8_t *path,
                                     zzt_qrcode_result_h *out_result) {
    ZZT_PROFILE_CALL_GUARD();
    auto detector_ptr = WeChatQRCode::get(detector);
    LogContextScope log_scope(context_from_detector(detector_ptr), "zzt_qrcode_detect_and_decode_path_u8");
    DecodeOperationLogger operation_logger("zzt_qrcode_detect_and_decode_path_u8");
    return catch_exceptions("zzt_qrcode_detect_and_decode_path_u8", [&] {
        if (out_result == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_path_u8", ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null out_result pointer");
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        *out_result = nullptr;

        if (path == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_path_u8", ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null path pointer");
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        if (detector_ptr == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_path_u8", ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid detector handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }

        const std::string utf8_path(reinterpret_cast<const char*>(path));
        cv::Mat img;
        {
            TimingGate load_timing(ZZT_QRCODE_LOG_LEVEL_VERBOSE);
            {
                ZZT_PROFILE_STAGE(prep_ns);
                img = cv::imread(utf8_path, cv::IMREAD_GRAYSCALE);
            }
            if (load_timing.enabled) {
                log_verbose([&] {
                    return "zzt_qrcode_detect_and_decode_path_u8: image load/decode duration: " +
                           std::to_string(load_timing.elapsed_ms()) + " ms";
                });
            }
        }

        if (img.empty()) {
            log_warn("zzt_qrcode_detect_and_decode_path_u8", ZZT_QRCODE_ERROR_DECODE_FAILED, "path image load/decode failed");
            return ZZT_QRCODE_ERROR_DECODE_FAILED;
        }

        size_t result_count = 0;
        const auto error = qrcode_detect_and_decode_internal(
                "zzt_qrcode_detect_and_decode_path_u8", detector_ptr, img, out_result, &result_count);
        if (error == ZZT_QRCODE_OK) operation_logger.complete(result_count);
        return error;
    });
}

zzt_qrcode_error_t
zzt_qrcode_detect_and_decode_path_u16(zzt_qrcode_detector_h detector, const char16_t *path,
                                      zzt_qrcode_result_h *out_result) {
    ZZT_PROFILE_CALL_GUARD();
    auto detector_ptr = WeChatQRCode::get(detector);
    LogContextScope log_scope(context_from_detector(detector_ptr), "zzt_qrcode_detect_and_decode_path_u16");
    DecodeOperationLogger operation_logger("zzt_qrcode_detect_and_decode_path_u16");
    return catch_exceptions("zzt_qrcode_detect_and_decode_path_u16", [&] {
        if (out_result == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_path_u16", ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null out_result pointer");
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        *out_result = nullptr;

        if (path == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_path_u16", ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null path pointer");
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }

        std::string utf8_path;
        if (!utf16_to_utf8(path, utf8_path)) {
            log_warn("zzt_qrcode_detect_and_decode_path_u16", ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "invalid utf-16 path");
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        if (detector_ptr == nullptr) {
            log_warn("zzt_qrcode_detect_and_decode_path_u16", ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid detector handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }
        cv::Mat img;
        {
            TimingGate load_timing(ZZT_QRCODE_LOG_LEVEL_VERBOSE);
            {
                ZZT_PROFILE_STAGE(prep_ns);
                img = cv::imread(utf8_path, cv::IMREAD_GRAYSCALE);
            }
            if (load_timing.enabled) {
                log_verbose([&] {
                    return "zzt_qrcode_detect_and_decode_path_u16: image load/decode duration: " +
                           std::to_string(load_timing.elapsed_ms()) + " ms";
                });
            }
        }

        if (img.empty()) {
            log_warn("zzt_qrcode_detect_and_decode_path_u16", ZZT_QRCODE_ERROR_DECODE_FAILED, "path image load/decode failed");
            return ZZT_QRCODE_ERROR_DECODE_FAILED;
        }

        size_t result_count = 0;
        const auto error = qrcode_detect_and_decode_internal(
                "zzt_qrcode_detect_and_decode_path_u16", detector_ptr, img, out_result, &result_count);
        if (error == ZZT_QRCODE_OK) operation_logger.complete(result_count);
        return error;
    });
}

static zzt_qrcode_error_t detect_and_decode_pixels_impl(
        const char* fn, zzt_qrcode_detector_h detector, const unsigned char* pixels,
        zzt_qrcode_pixel_format_t format, int width, int height, int stride,
        zzt_qrcode_row_order_t order, const zzt_qrcode_region_t* region, bool log_order,
        zzt_qrcode_result_h* out_result) {
    ZZT_PROFILE_CALL_GUARD();
    auto detector_ptr = WeChatQRCode::get(detector);
    LogContextScope log_scope(context_from_detector(detector_ptr), fn);
    DecodeOperationLogger operation_logger(fn);
    return catch_exceptions(fn, [&] {
        if (!out_result) {
            log_warn(fn, ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null out_result pointer");
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        *out_result = nullptr;
        PixelView view;
        const char* reason = nullptr;
        if (!validate_and_resolve_pixel_view(pixels, format, width, height, stride, order, view, reason, region)) {
            log_warn_pixels(fn, ZZT_QRCODE_ERROR_INVALID_ARGUMENT, reason, format, width, height, stride);
            return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        }
        if (!detector_ptr) {
            log_warn(fn, ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid detector handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }

        ScopedGrayBuffer scratch;
        cv::Mat img;
        TimingGate prep_timing(ZZT_QRCODE_LOG_LEVEL_VERBOSE);
        {
            ZZT_PROFILE_STAGE(prep_ns);
            const bool bottom_up = order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP;
            if (!bottom_up && format == ZZT_QRCODE_PIXEL_GRAY && view.stride == view.row_bytes) {
                // simpleocv's non-owning constructor takes void*. Gray input is read-only
                // throughout detectAndDecode and no view escapes this synchronous call.
                img = cv::Mat(view.height, view.width, CV_8UC1, const_cast<unsigned char*>(view.pixels));
            } else if (scratch.acquire(view.width, view.height, img)) {
                if (bottom_up) prepare_gray_pixels<true>(view.pixels, format, view.width, view.height, view.stride, img.data);
                else prepare_gray_pixels<false>(view.pixels, format, view.width, view.height, view.stride, img.data);
            }
        }
        if (prep_timing.enabled) {
            log_verbose([&] {
                const double ms = prep_timing.elapsed_ms();
                return std::string(fn) + ": pixel conversion/prep duration: " + std::to_string(ms) +
                       " ms (format=" + std::to_string(static_cast<int>(format)) +
                       ", width=" + std::to_string(width) + ", height=" + std::to_string(height) +
                       ", stride=" + std::to_string(stride) +
                       (log_order ? ", row_order=" + std::to_string(static_cast<int>(order)) : "") +
                       (region ? ", roi=(" + std::to_string(view.origin_x) + "," + std::to_string(view.origin_y) +
                                 "," + std::to_string(view.width) + "," + std::to_string(view.height) + ")" : "") + ")";
            });
        }
        if (img.empty()) {
            log_warn_pixels(fn, ZZT_QRCODE_ERROR_DECODE_FAILED, "raw pixel conversion/input failure",
                            format, width, height, stride);
            return ZZT_QRCODE_ERROR_DECODE_FAILED;
        }
        size_t result_count = 0;
        const auto error = qrcode_detect_and_decode_internal(fn, detector_ptr, img, out_result, &result_count,
                                                             view.origin_x, view.origin_y);
        if (error == ZZT_QRCODE_OK) operation_logger.complete(result_count);
        return error;
    });
}

zzt_qrcode_error_t zzt_qrcode_detect_and_decode_pixels(
        zzt_qrcode_detector_h detector, const unsigned char* pixels, zzt_qrcode_pixel_format_t format,
        int width, int height, int stride, zzt_qrcode_result_h* out_result) {
    return detect_and_decode_pixels_impl("zzt_qrcode_detect_and_decode_pixels", detector, pixels, format,
                                         width, height, stride, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, nullptr, false, out_result);
}

zzt_qrcode_error_t zzt_qrcode_detect_and_decode_pixels_ex(
        zzt_qrcode_detector_h detector, const unsigned char* pixels, zzt_qrcode_pixel_format_t format,
        int width, int height, int stride, zzt_qrcode_row_order_t order, zzt_qrcode_result_h* out_result) {
    return detect_and_decode_pixels_impl("zzt_qrcode_detect_and_decode_pixels_ex", detector, pixels, format,
                                         width, height, stride, order, nullptr, true, out_result);
}

zzt_qrcode_error_t zzt_qrcode_detect_and_decode_pixels_roi(
        zzt_qrcode_detector_h detector, const unsigned char* pixels, zzt_qrcode_pixel_format_t format,
        int width, int height, int stride, zzt_qrcode_row_order_t order,
        const zzt_qrcode_region_t* region, zzt_qrcode_result_h* out_result) {
    return detect_and_decode_pixels_impl("zzt_qrcode_detect_and_decode_pixels_roi", detector, pixels, format,
                                         width, height, stride, order, region, true, out_result);
}

zzt_qrcode_error_t zzt_qrcode_release_result(zzt_qrcode_result_h result) {
    auto released = QrcodeResultList::take_handle(result);
    LogContextScope log_scope(context_from_result(released), "zzt_qrcode_release_result");
    return catch_exceptions("zzt_qrcode_release_result", [&] {
        if (!released) {
            log_warn("zzt_qrcode_release_result", ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid result handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }
        released.reset();
        return ZZT_QRCODE_OK;
    });
}

zzt_qrcode_error_t
zzt_qrcode_get_result_size(zzt_qrcode_result_h result, int *size) {
    auto result_ptr = QrcodeResultList::get(result);
    LogContextScope log_scope(context_from_result(result_ptr), "zzt_qrcode_get_result_size");
    return catch_exceptions("zzt_qrcode_get_result_size", [&] {
        if (result_ptr == nullptr) {
            if (size) {
                *size = 0;
            }
            log_warn("zzt_qrcode_get_result_size", ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid result handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }
        if (size) {
            *size = static_cast<int>(result_ptr->size());
        }
        return ZZT_QRCODE_OK;
    });
}

zzt_qrcode_error_t
zzt_qrcode_get_result_text(zzt_qrcode_result_h result, int index, char *output_text, int *buffer_size) {
    auto result_ptr = QrcodeResultList::get(result);
    LogContextScope log_scope(context_from_result(result_ptr), "zzt_qrcode_get_result_text");
    return catch_exceptions("zzt_qrcode_get_result_text", [&] {
        if (result_ptr == nullptr) {
            if (buffer_size) {
                *buffer_size = 0;
            }
            log_warn("zzt_qrcode_get_result_text", ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid result handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }
        size_t result_count = result_ptr->size();
        if (index < 0 || static_cast<size_t>(index) >= result_count) {
            if (buffer_size) {
                *buffer_size = 0;
            }
            log_warn_index("zzt_qrcode_get_result_text", index, result_count);
            return ZZT_QRCODE_ERROR_INVALID_INDEX;
        }
        const std::string &text = result_ptr->at(index)->get_text();
        size_t text_size = text.size();
        if (output_text != nullptr) {
            int provided_size = buffer_size ? *buffer_size : 0;
            if (provided_size <= static_cast<int>(text_size)) {
                if (buffer_size) {
                    *buffer_size = static_cast<int>(text_size) + 1;
                }
                return ZZT_QRCODE_ERROR_BUFFER_TOO_SMALL;
            }
            text.copy(output_text, text_size);
            output_text[text_size] = '\0';
        }
        if (buffer_size) {
            *buffer_size = static_cast<int>(text_size) + 1;
        }
        return ZZT_QRCODE_OK;
    });
}

zzt_qrcode_error_t
zzt_qrcode_get_result_points(zzt_qrcode_result_h result, int index, float *output_point, int *buffer_size) {
    auto result_ptr = QrcodeResultList::get(result);
    LogContextScope log_scope(context_from_result(result_ptr), "zzt_qrcode_get_result_points");
    return catch_exceptions("zzt_qrcode_get_result_points", [&] {
        if (result_ptr == nullptr) {
            if (buffer_size) {
                *buffer_size = 0;
            }
            log_warn("zzt_qrcode_get_result_points", ZZT_QRCODE_ERROR_INVALID_HANDLE, "invalid result handle");
            return ZZT_QRCODE_ERROR_INVALID_HANDLE;
        }
        size_t result_count = result_ptr->size();
        if (index < 0 || static_cast<size_t>(index) >= result_count) {
            if (buffer_size) {
                *buffer_size = 0;
            }
            log_warn_index("zzt_qrcode_get_result_points", index, result_count);
            return ZZT_QRCODE_ERROR_INVALID_INDEX;
        }
        const cv::Mat &result_points = result_ptr->at(index)->get_result_points();
        int len = result_points.rows;
        if (output_point != nullptr) {
            int provided_size = buffer_size ? *buffer_size : 0;
            if (provided_size < len * 2) {
                if (buffer_size) {
                    *buffer_size = len * 2;
                }
                return ZZT_QRCODE_ERROR_BUFFER_TOO_SMALL;
            }
            for (int i = 0; i < len; ++i) {
                output_point[i * 2] = result_points.ptr<float>(i)[0];
                output_point[i * 2 + 1] = result_points.ptr<float>(i)[1];
            }
        }
        if (buffer_size) {
            *buffer_size = len * 2;
        }
        return ZZT_QRCODE_OK;
    });
}
