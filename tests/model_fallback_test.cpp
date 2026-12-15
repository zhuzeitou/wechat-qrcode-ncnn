#include <cstdint>
#include <cstring>
#include <iostream>
#include <mutex>
#include <string>
#include <vector>

#include "zzt_qrcode/qrcode.h"
#include "qr_test_fixtures.h"
#include "opencv2/wechat_qrcode.hpp"
#include "detector/ssd_detector.hpp"
#include "scale/super_scale.hpp"

#define EXPECT_TRUE(condition, message)                                                                        \
    do {                                                                                                       \
        if (!(condition)) {                                                                                    \
            std::cerr << "FAIL: " << message << " (line " << __LINE__ << ")\n";                                \
            return 1;                                                                                          \
        }                                                                                                      \
    } while (false)

#define EXPECT_EQ(actual, expected, message)                                                                   \
    do {                                                                                                       \
        const auto actual_value = (actual);                                                                    \
        const auto expected_value = (expected);                                                                \
        if (actual_value != expected_value) {                                                                  \
            std::cerr << "FAIL: " << message << " (expected " << expected_value << ", got " << actual_value    \
                      << ", line " << __LINE__ << ")\n";                                                       \
            return 1;                                                                                          \
        }                                                                                                      \
    } while (false)

namespace {

struct FailMaskGuard {
    ~FailMaskGuard() { zzt_qrcode_test_set_model_init_fail_mask(0u); }
};

struct LogEvent {
    int32_t level;
    int32_t error_code;
    uint64_t detector_id;
    std::string operation;
    std::string message;
};

struct LogCapture {
    std::mutex mutex;
    std::vector<LogEvent> events;

    void clear() {
        std::lock_guard<std::mutex> lock(mutex);
        events.clear();
    }

    std::vector<LogEvent> snapshot() {
        std::lock_guard<std::mutex> lock(mutex);
        return events;
    }
};

void ZZT_QRCODE_CALLBACK capture_log_cb(const zzt_qrcode_log_event_t *event, void *user_data) {
    if (!event || event->struct_size < sizeof(zzt_qrcode_log_event_t) || !event->operation || !event->message ||
        !user_data) {
        return;
    }
    auto *capture = static_cast<LogCapture *>(user_data);
    std::lock_guard<std::mutex> lock(capture->mutex);
    capture->events.push_back({
        event->level,
        event->error_code,
        event->detector_id,
        std::string(event->operation, event->operation_len),
        std::string(event->message, event->message_len),
    });
}

zzt_qrcode_log_sink_options_t make_sink_options(LogCapture *capture, int32_t min_level) {
    zzt_qrcode_log_sink_options_t opts = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
    opts.callback = capture_log_cb;
    opts.user_data = capture;
    opts.min_level = min_level;
    return opts;
}

bool contains(const std::string &text, const char *needle) {
    return text.find(needle) != std::string::npos;
}

const LogEvent *find_matching_event(const std::vector<LogEvent> &events,
                                    int32_t level,
                                    const char *operation,
                                    const char *message_substr = nullptr) {
    for (const LogEvent &ev : events) {
        if (ev.level == level && ev.operation == operation &&
            (!message_substr || contains(ev.message, message_substr))) {
            return &ev;
        }
    }
    return nullptr;
}

size_t count_level(const std::vector<LogEvent> &events, int32_t level) {
    size_t count = 0;
    for (const LogEvent &ev : events) {
        if (ev.level == level) ++count;
    }
    return count;
}

using zzt::test_fixtures::kQrV1Hello;

std::vector<unsigned char> render_qr_gray(int module_size, int quiet_zone, int *out_size) {
    constexpr int kDim = 21;
    const int size = (kDim + 2 * quiet_zone) * module_size;
    *out_size = size;
    std::vector<unsigned char> buf(static_cast<size_t>(size) * static_cast<size_t>(size), 255u);
    for (int y = 0; y < size; ++y) {
        const int my = y / module_size - quiet_zone;
        unsigned char *row = buf.data() + static_cast<size_t>(y) * static_cast<size_t>(size);
        for (int x = 0; x < size; ++x) {
            const int mx = x / module_size - quiet_zone;
            if (mx >= 0 && mx < kDim && my >= 0 && my < kDim && kQrV1Hello[my][mx] == '#') {
                row[x] = 0u;
            }
        }
    }
    return buf;
}

int expect_decode_hello(zzt_qrcode_detector_h detector, int module_size, int quiet_zone, const char *label) {
    int size = 0;
    const std::vector<unsigned char> gray = render_qr_gray(module_size, quiet_zone, &size);
    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(
                  detector, gray.data(), ZZT_QRCODE_PIXEL_GRAY, size, size, 0, &result),
              ZZT_QRCODE_OK, label);
    EXPECT_TRUE(result != nullptr, label);

    int count = 0;
    EXPECT_EQ(zzt_qrcode_get_result_size(result, &count), ZZT_QRCODE_OK, label);
    EXPECT_EQ(count, 1, label);

    int len = 0;
    EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, nullptr, &len), ZZT_QRCODE_OK, label);
    EXPECT_EQ(len, 6, label);
    std::vector<char> text(static_cast<size_t>(len), '\0');
    EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, text.data(), &len), ZZT_QRCODE_OK, label);
    EXPECT_TRUE(std::strcmp(text.data(), "HELLO") == 0, label);

    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, label);
    return 0;
}

int test_direct_model_init_and_bicubic() {
    const unsigned char dummy[4] = {0, 0, 0, 0};

    cv::wechat_qrcode::SSDDetector ssd;
    EXPECT_EQ(ssd.init(nullptr, sizeof(dummy), dummy, sizeof(dummy)), -1, "SSDDetector null param fails");
    EXPECT_EQ(ssd.init(dummy, 0, dummy, sizeof(dummy)), -1, "SSDDetector zero param size fails");
    EXPECT_EQ(ssd.init(dummy, sizeof(dummy), nullptr, sizeof(dummy)), -1, "SSDDetector null model fails");
    EXPECT_EQ(ssd.init(dummy, sizeof(dummy), dummy, 0), -1, "SSDDetector zero model size fails");
    EXPECT_EQ(ssd.init(nullptr, 0, nullptr, 0), -1, "SSDDetector null/zero both fails");
    EXPECT_EQ(ssd.init(), 0, "SSDDetector default init succeeds");
    EXPECT_EQ(ssd.init(nullptr, 0, dummy, sizeof(dummy)), -1, "SSDDetector failed re-init returns -1");

    cv::wechat_qrcode::SuperScale sr;
    EXPECT_EQ(sr.init(nullptr, sizeof(dummy), dummy, sizeof(dummy)), -1, "SuperScale null param fails");
    EXPECT_EQ(sr.init(dummy, 0, dummy, sizeof(dummy)), -1, "SuperScale zero param size fails");
    EXPECT_EQ(sr.init(dummy, sizeof(dummy), nullptr, sizeof(dummy)), -1, "SuperScale null model fails");
    EXPECT_EQ(sr.init(dummy, sizeof(dummy), dummy, 0), -1, "SuperScale zero model size fails");
    EXPECT_EQ(sr.init(nullptr, 0, nullptr, 0), -1, "SuperScale null/zero both fails");
    EXPECT_EQ(sr.init(), 0, "SuperScale default init succeeds");
    EXPECT_EQ(sr.init(dummy, sizeof(dummy), dummy, sizeof(dummy)), -1,
              "SuperScale corrupt re-init clears net_loaded_");
    EXPECT_EQ(sr.init(nullptr, 0, dummy, sizeof(dummy)), -1, "SuperScale null re-init returns -1");

    // Nontrivial 32x24 gradient image: sqrt(32*24) = 27 < 160 so use_sr=true would invoke SR if loaded.
    cv::Mat src(24, 32, CV_8UC1);
    for (int y = 0; y < src.rows; ++y) {
        unsigned char *row = src.ptr(y);
        for (int x = 0; x < src.cols; ++x) {
            row[x] = static_cast<unsigned char>(20 + x * 6 + y * 2);
        }
    }

    const cv::Mat dst = sr.processImageScale(src, 2.0f, true, 160);
    EXPECT_TRUE(!dst.empty(), "SuperScale bicubic fallback produces non-empty output");
    EXPECT_EQ(dst.cols, 64, "SuperScale bicubic fallback output width");
    EXPECT_EQ(dst.rows, 48, "SuperScale bicubic fallback output height");
    EXPECT_EQ(dst.channels(), 1, "SuperScale bicubic fallback stays single-channel");

    const unsigned char tl = dst.ptr(2)[2];
    const unsigned char mid = dst.ptr(24)[32];
    const unsigned char br = dst.ptr(45)[61];
    EXPECT_TRUE(tl < 60 && mid > 100 && mid < 180 && br > 200, "SuperScale bicubic pixel value range");
    EXPECT_TRUE(tl < mid && mid < br, "SuperScale bicubic preserves gradient monotonicity");

    bool seen[256] = {};
    int distinct = 0;
    for (int y = 0; y < dst.rows; ++y) {
        const unsigned char *row = dst.ptr(y);
        for (int x = 0; x < dst.cols; ++x) {
            if (!seen[row[x]]) {
                seen[row[x]] = true;
                ++distinct;
            }
        }
    }
    EXPECT_TRUE(distinct >= 16, "SuperScale bicubic produces varied interpolated pixels");
    return 0;
}

int test_mask0_normal() {
    FailMaskGuard guard;
    zzt_qrcode_test_set_model_init_fail_mask(0u);

    LogCapture runtime;
    zzt_qrcode_log_sink_id_t sink_id = 0;
    const auto sink_opts = make_sink_options(&runtime, ZZT_QRCODE_LOG_LEVEL_INFO);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_opts, &sink_id), ZZT_QRCODE_OK, "add mask 0 runtime sink");

    zzt_qrcode_detector_h detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(nullptr, &detector), ZZT_QRCODE_OK, "mask 0 create");
    EXPECT_TRUE(detector != nullptr, "mask 0 detector non-null");

    const auto events = runtime.snapshot();
    EXPECT_EQ(count_level(events, ZZT_QRCODE_LOG_LEVEL_WARN), static_cast<size_t>(0), "mask 0 emits 0 WARN");
    EXPECT_EQ(count_level(events, ZZT_QRCODE_LOG_LEVEL_INFO), static_cast<size_t>(1), "mask 0 emits 1 INFO");
    const LogEvent *info = find_matching_event(events, ZZT_QRCODE_LOG_LEVEL_INFO,
                                               "zzt_qrcode_create_detector_with_options", "detector created");
    EXPECT_TRUE(info != nullptr && info->detector_id != 0 && info->error_code == ZZT_QRCODE_OK,
                "mask 0 INFO metadata");

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release mask 0 detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(sink_id), ZZT_QRCODE_OK, "remove mask 0 runtime sink");
    return 0;
}

int test_mask1_ssd_fallback_roi() {
    using namespace zzt::test_fixtures;
    FailMaskGuard guard;
    zzt_qrcode_test_set_model_init_fail_mask(1u);
    auto detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector, "create fallback ROI detector");
    constexpr int w = 640, h = 360;
    constexpr auto gray = ZZT_QRCODE_PIXEL_GRAY;
    std::vector<unsigned char> pixels(w * h, 255);
    render_qr_onto_canvas(pixels, w, h, w, gray, kQrV1Hello, 21, 20, 20, 8, 4);
    render_qr_onto_canvas(pixels, w, h, w, gray, kQrV2Test, 25, 340, 70, 8, 4);
    const zzt_qrcode_region_t region{340, 70, 264, 264};
    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_roi(detector, pixels.data(), gray, w, h, 0,
                                                      ZZT_QRCODE_ROW_ORDER_TOP_DOWN, &region, &result),
              ZZT_QRCODE_OK, "fallback decode of region");
    int n = 0;
    EXPECT_EQ(zzt_qrcode_get_result_size(result, &n), ZZT_QRCODE_OK, "fallback count");
    EXPECT_EQ(n, 1, "fallback isolates V2");
    char text[32];
    n = sizeof(text);
    EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, text, &n), ZZT_QRCODE_OK, "fallback text");
    EXPECT_TRUE(!std::strcmp(text, "ZZT-QRCODE-V2-TEST-001"), "selected V2");
    float points[8];
    n = 8;
    EXPECT_EQ(zzt_qrcode_get_result_points(result, 0, points, &n), ZZT_QRCODE_OK, "fallback points");
    EXPECT_EQ(n, 8, "fallback includes alignment pattern");
    const float expected[] = {400, 274, 400, 130, 544, 130, 520, 250};
    for (int i = 0; i < n; ++i)
        EXPECT_TRUE(points[i] >= expected[i] - 2 && points[i] <= expected[i] + 2, "full-image fallback coordinate");
    zzt_qrcode_release_result(result);
    zzt_qrcode_release_detector(detector);
    return 0;
}

int test_mask1_ssd_fallback() {
    FailMaskGuard guard;
    zzt_qrcode_test_set_model_init_fail_mask(1u);

    LogCapture runtime;
    zzt_qrcode_log_sink_id_t runtime_sink = 0;
    const auto runtime_opts = make_sink_options(&runtime, ZZT_QRCODE_LOG_LEVEL_INFO);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&runtime_opts, &runtime_sink), ZZT_QRCODE_OK, "add mask 1 runtime sink");

    zzt_qrcode_detector_h detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(nullptr, &detector), ZZT_QRCODE_OK, "mask 1 create");
    EXPECT_TRUE(detector != nullptr, "mask 1 detector non-null");

    const auto events = runtime.snapshot();
    EXPECT_EQ(count_level(events, ZZT_QRCODE_LOG_LEVEL_WARN), static_cast<size_t>(1), "mask 1 emits 1 WARN");
    EXPECT_EQ(count_level(events, ZZT_QRCODE_LOG_LEVEL_INFO), static_cast<size_t>(1), "mask 1 emits 1 INFO");
    const LogEvent *warn = find_matching_event(events, ZZT_QRCODE_LOG_LEVEL_WARN,
                                               "zzt_qrcode_create_detector_with_options",
                                               "SSD detector model initialization failed");
    const LogEvent *info = find_matching_event(events, ZZT_QRCODE_LOG_LEVEL_INFO,
                                               "zzt_qrcode_create_detector_with_options", "detector created");
    EXPECT_TRUE(warn != nullptr && info != nullptr, "mask 1 expected WARN and INFO events");
    EXPECT_EQ(warn->error_code, ZZT_QRCODE_OK, "mask 1 WARN error_code is OK");
    EXPECT_TRUE(contains(warn->message, "full-image decoding"), "mask 1 WARN mentions full-image fallback");
    EXPECT_TRUE(warn->detector_id != 0 && warn->detector_id == info->detector_id,
                "mask 1 WARN and INFO share non-zero detector_id");

    if (int rc = expect_decode_hello(detector, 8, 4, "mask 1 full-image V1 QR decode")) return rc;
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release mask 1 runtime detector");

    // Custom logger without propagation must suppress runtime logs.
    runtime.clear();
    zzt_qrcode_logger_h custom_logger = nullptr;
    EXPECT_EQ(zzt_qrcode_create_logger(&custom_logger), ZZT_QRCODE_OK, "create mask 1 custom logger");
    LogCapture custom;
    zzt_qrcode_log_sink_id_t custom_sink = 0;
    const auto custom_opts = make_sink_options(&custom, ZZT_QRCODE_LOG_LEVEL_INFO);
    EXPECT_EQ(zzt_qrcode_logger_add_sink(custom_logger, &custom_opts, &custom_sink), ZZT_QRCODE_OK,
              "add mask 1 custom sink");

    zzt_qrcode_detector_options_t det_opts = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    det_opts.logger = custom_logger;
    det_opts.log_flags = ZZT_QRCODE_DETECTOR_LOG_NONE;
    zzt_qrcode_detector_h custom_detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&det_opts, &custom_detector), ZZT_QRCODE_OK,
              "mask 1 custom detector create");
    EXPECT_TRUE(runtime.snapshot().empty(), "mask 1 custom logger suppresses runtime");

    const auto custom_events = custom.snapshot();
    EXPECT_EQ(count_level(custom_events, ZZT_QRCODE_LOG_LEVEL_WARN), static_cast<size_t>(1),
              "mask 1 custom logger gets 1 WARN");
    EXPECT_EQ(count_level(custom_events, ZZT_QRCODE_LOG_LEVEL_INFO), static_cast<size_t>(1),
              "mask 1 custom logger gets 1 INFO");
    const LogEvent *c_warn = find_matching_event(custom_events, ZZT_QRCODE_LOG_LEVEL_WARN,
                                                 "zzt_qrcode_create_detector_with_options",
                                                 "SSD detector model initialization failed");
    const LogEvent *c_info = find_matching_event(custom_events, ZZT_QRCODE_LOG_LEVEL_INFO,
                                                 "zzt_qrcode_create_detector_with_options", "detector created");
    EXPECT_TRUE(c_warn != nullptr && c_info != nullptr && c_warn->detector_id != 0 &&
                    c_warn->detector_id == c_info->detector_id,
                "mask 1 custom logger detector_id consistency");

    EXPECT_EQ(zzt_qrcode_release_detector(custom_detector), ZZT_QRCODE_OK, "release mask 1 custom detector");
    EXPECT_EQ(zzt_qrcode_logger_remove_sink(custom_logger, custom_sink), ZZT_QRCODE_OK, "remove mask 1 custom sink");
    EXPECT_EQ(zzt_qrcode_release_logger(custom_logger), ZZT_QRCODE_OK, "release mask 1 custom logger");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(runtime_sink), ZZT_QRCODE_OK, "remove mask 1 runtime sink");
    return 0;
}

int test_mask2_sr_fallback() {
    FailMaskGuard guard;
    zzt_qrcode_test_set_model_init_fail_mask(2u);

    LogCapture runtime;
    zzt_qrcode_log_sink_id_t sink_id = 0;
    const auto sink_opts = make_sink_options(&runtime, ZZT_QRCODE_LOG_LEVEL_INFO);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_opts, &sink_id), ZZT_QRCODE_OK, "add mask 2 runtime sink");

    zzt_qrcode_detector_h detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(nullptr, &detector), ZZT_QRCODE_OK, "mask 2 create");
    EXPECT_TRUE(detector != nullptr, "mask 2 detector non-null");

    const auto events = runtime.snapshot();
    EXPECT_EQ(count_level(events, ZZT_QRCODE_LOG_LEVEL_WARN), static_cast<size_t>(1), "mask 2 emits 1 WARN");
    EXPECT_EQ(count_level(events, ZZT_QRCODE_LOG_LEVEL_INFO), static_cast<size_t>(1), "mask 2 emits 1 INFO");
    const LogEvent *warn = find_matching_event(events, ZZT_QRCODE_LOG_LEVEL_WARN,
                                               "zzt_qrcode_create_detector_with_options",
                                               "super-resolution model initialization failed");
    const LogEvent *info = find_matching_event(events, ZZT_QRCODE_LOG_LEVEL_INFO,
                                               "zzt_qrcode_create_detector_with_options", "detector created");
    EXPECT_TRUE(warn != nullptr && info != nullptr, "mask 2 expected WARN and INFO events");
    EXPECT_EQ(warn->error_code, ZZT_QRCODE_OK, "mask 2 WARN error_code is OK");
    EXPECT_TRUE(contains(warn->message, "bicubic scaling"), "mask 2 WARN mentions bicubic scaling");
    EXPECT_TRUE(warn->detector_id != 0 && warn->detector_id == info->detector_id,
                "mask 2 WARN and INFO share non-zero detector_id");

    if (int rc = expect_decode_hello(detector, 2, 12, "mask 2 small-module V1 QR decode")) return rc;
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release mask 2 detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(sink_id), ZZT_QRCODE_OK, "remove mask 2 runtime sink");
    return 0;
}

int test_mask3_both_fallback() {
    FailMaskGuard guard;
    zzt_qrcode_test_set_model_init_fail_mask(3u);

    LogCapture runtime;
    zzt_qrcode_log_sink_id_t sink_id = 0;
    const auto sink_opts = make_sink_options(&runtime, ZZT_QRCODE_LOG_LEVEL_INFO);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_opts, &sink_id), ZZT_QRCODE_OK, "add mask 3 runtime sink");

    zzt_qrcode_detector_h detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(nullptr, &detector), ZZT_QRCODE_OK, "mask 3 create");
    EXPECT_TRUE(detector != nullptr, "mask 3 detector non-null");

    const auto events = runtime.snapshot();
    EXPECT_EQ(count_level(events, ZZT_QRCODE_LOG_LEVEL_WARN), static_cast<size_t>(2), "mask 3 emits 2 WARN");
    EXPECT_EQ(count_level(events, ZZT_QRCODE_LOG_LEVEL_INFO), static_cast<size_t>(1), "mask 3 emits 1 INFO");
    const LogEvent *ssd_warn = find_matching_event(events, ZZT_QRCODE_LOG_LEVEL_WARN,
                                                   "zzt_qrcode_create_detector_with_options",
                                                   "SSD detector model initialization failed");
    const LogEvent *sr_warn = find_matching_event(events, ZZT_QRCODE_LOG_LEVEL_WARN,
                                                  "zzt_qrcode_create_detector_with_options",
                                                  "super-resolution model initialization failed");
    const LogEvent *info = find_matching_event(events, ZZT_QRCODE_LOG_LEVEL_INFO,
                                               "zzt_qrcode_create_detector_with_options", "detector created");
    EXPECT_TRUE(ssd_warn != nullptr && sr_warn != nullptr && info != nullptr, "mask 3 expected events");
    EXPECT_EQ(ssd_warn->error_code, ZZT_QRCODE_OK, "mask 3 SSD WARN error_code is OK");
    EXPECT_EQ(sr_warn->error_code, ZZT_QRCODE_OK, "mask 3 SR WARN error_code is OK");
    EXPECT_TRUE(info->detector_id != 0 && ssd_warn->detector_id == info->detector_id &&
                    sr_warn->detector_id == info->detector_id,
                "mask 3 all 3 events share non-zero detector_id");

    if (int rc = expect_decode_hello(detector, 6, 4, "mask 3 V1 QR decode")) return rc;
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release mask 3 detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(sink_id), ZZT_QRCODE_OK, "remove mask 3 runtime sink");
    return 0;
}

}  // namespace

int main() {
    if (int rc = test_direct_model_init_and_bicubic()) return rc;
    if (int rc = test_mask0_normal()) return rc;
    if (int rc = test_mask1_ssd_fallback()) return rc;
    if (int rc = test_mask1_ssd_fallback_roi()) return rc;
    if (int rc = test_mask2_sr_fallback()) return rc;
    if (int rc = test_mask3_both_fallback()) return rc;
    std::cout << "All model fallback tests passed.\n";
    return 0;
}
