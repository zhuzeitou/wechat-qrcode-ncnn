#include <algorithm>
#include <atomic>
#include <climits>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <mutex>
#include <string>
#include <thread>
#include <type_traits>
#include <utility>
#include <vector>

#ifdef _WIN32
#include <windows.h>
#else
#include <sys/mman.h>
#include <unistd.h>
#endif

#include "zzt_qrcode/qrcode.h"

#include "qr_test_fixtures.h"

using namespace zzt::test_fixtures;

extern "C" int test_c_api_enum_abi_from_c(void);

template <typename Enum, typename Base>
constexpr bool enum_abi_matches = sizeof(Enum) == 4 && alignof(Enum) == 4 &&
                                  std::is_same_v<std::underlying_type_t<Enum>, Base>;

static_assert(enum_abi_matches<zzt_qrcode_pixel_format_t, int32_t>);
static_assert(enum_abi_matches<zzt_qrcode_row_order_t, int32_t>);
static_assert(enum_abi_matches<zzt_qrcode_error_t, int32_t>);
static_assert(enum_abi_matches<zzt_qrcode_log_level_t, int32_t>);
static_assert(enum_abi_matches<zzt_qrcode_detector_log_flags_t, uint32_t>);
#ifdef ZZT_QRCODE_ENUM_BASE
#error "ZZT_QRCODE_ENUM_BASE must not leak from qrcode.h"
#endif

#define EXPECT_TRUE(condition, message) do { if (!(condition)) { std::cerr << "FAIL: " << message << " (line " << __LINE__ << ")\n"; return 1; } } while (false)
#define EXPECT_EQ(actual, expected, message) do { const auto actual_value = (actual); const auto expected_value = (expected); if (actual_value != expected_value) { std::cerr << "FAIL: " << message << " (expected " << expected_value << ", got " << actual_value << ")\n"; return 1; } } while (false)

namespace {
struct Event {
    int32_t level;
    int32_t error;
    uint64_t detector;
    uint64_t result;
    std::string operation;
    std::string message;
};
struct Capture {
    std::mutex mutex;
    std::condition_variable cv;
    std::vector<Event> events;
    int destroys = 0;
    bool entered = false;
    bool allow_return = true;
    bool destroy_entered = false;
    bool allow_destroy = true;
    zzt_qrcode_log_sink_id_t self = 0;
    zzt_qrcode_log_sink_id_t other = 0;
    bool remove_self = false;
    bool remove_other = false;
    bool nested = false;
    zzt_qrcode_detector_h detector = nullptr;
    Capture *add_capture = nullptr;
    bool add_runtime_once = false;
    zzt_qrcode_log_sink_id_t added_id = 0;
};

bool contains(const std::string &text, const char *needle) { return text.find(needle) != std::string::npos; }
void clear(Capture &capture) { std::lock_guard<std::mutex> lock(capture.mutex); capture.events.clear(); }
std::vector<Event> snapshot(Capture &capture) { std::lock_guard<std::mutex> lock(capture.mutex); return capture.events; }
bool saw(Capture &capture, const char *message) { for (const Event &event : snapshot(capture)) if (contains(event.message, message)) return true; return false; }
size_t count_events(const std::vector<Event> &events, int32_t level, const char *operation = nullptr) {
    size_t count = 0;
    for (const Event &event : events) {
        if (event.level == level && (operation == nullptr || event.operation == operation)) ++count;
    }
    return count;
}

void ZZT_QRCODE_CALLBACK capture_log(const zzt_qrcode_log_event_t *event, void *user_data) {
    Capture *capture = static_cast<Capture *>(user_data);
    if (event == nullptr || event->struct_size < sizeof(zzt_qrcode_log_event_t) || event->operation == nullptr || event->message == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(capture->mutex);
        capture->events.push_back({event->level, event->error_code, event->detector_id, event->result_id,
                                   std::string(event->operation, event->operation_len), std::string(event->message, event->message_len)});
        capture->entered = true;
    }
    capture->cv.notify_all();
    if (capture->nested && capture->detector != nullptr) {
        capture->nested = false;
        zzt_qrcode_result_h ignored = nullptr;
        zzt_qrcode_detect_and_decode_pixels(capture->detector, nullptr, ZZT_QRCODE_PIXEL_GRAY, 1, 1, 1, &ignored);
    }
    if (capture->remove_other) zzt_qrcode_remove_runtime_log_sink(capture->other);
    if (capture->remove_self) zzt_qrcode_remove_runtime_log_sink(capture->self);
    if (capture->add_runtime_once && capture->add_capture != nullptr) {
        capture->add_runtime_once = false;
        zzt_qrcode_log_sink_options_t added = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
        added.callback = capture_log;
        added.user_data = capture->add_capture;
        added.min_level = ZZT_QRCODE_LOG_LEVEL_WARN;
        zzt_qrcode_add_runtime_log_sink(&added, &capture->added_id);
    }
    std::unique_lock<std::mutex> lock(capture->mutex);
    capture->cv.wait(lock, [&] { return capture->allow_return; });
}
void ZZT_QRCODE_CALLBACK destroy_capture(void *user_data) {
    Capture *capture = static_cast<Capture *>(user_data);
    // Management must be reentrant and runs without the logger's internal lock.
    if (capture->self != 0) zzt_qrcode_set_runtime_log_sink_level(capture->self, ZZT_QRCODE_LOG_LEVEL_WARN);
    std::unique_lock<std::mutex> lock(capture->mutex);
    ++capture->destroys;
    capture->destroy_entered = true;
    capture->cv.notify_all();
    capture->cv.wait(lock, [&] { return capture->allow_destroy; });
}
zzt_qrcode_log_sink_options_t options(Capture *capture, int32_t level = ZZT_QRCODE_LOG_LEVEL_WARN, bool destroy = false) {
    zzt_qrcode_log_sink_options_t value = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
    value.callback = capture_log;
    value.user_data = capture;
    value.destroy_user_data = destroy ? destroy_capture : nullptr;
    value.min_level = level;
    return value;
}
zzt_qrcode_error_t invalid_pixels(zzt_qrcode_detector_h detector) {
    zzt_qrcode_result_h result = reinterpret_cast<zzt_qrcode_result_h>(1);
    const zzt_qrcode_error_t error = zzt_qrcode_detect_and_decode_pixels(detector, nullptr, ZZT_QRCODE_PIXEL_GRAY, 1, 1, 1, &result);
    return error;
}
void wait_entered(Capture &capture, bool destroy = false) {
    std::unique_lock<std::mutex> lock(capture.mutex);
    capture.cv.wait(lock, [&] { return destroy ? capture.destroy_entered : capture.entered; });
}

int test_runtime_sinks() {
    Capture warn, error;
    zzt_qrcode_log_sink_id_t warn_id = 0, error_id = 0;
    auto warn_options = options(&warn, ZZT_QRCODE_LOG_LEVEL_WARN);
    auto error_options = options(&error, ZZT_QRCODE_LOG_LEVEL_ERROR);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&warn_options, &warn_id), ZZT_QRCODE_OK, "add WARN runtime sink");
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&error_options, &error_id), ZZT_QRCODE_OK, "add ERROR runtime sink");
    zzt_qrcode_detector_h detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(nullptr, &detector), ZZT_QRCODE_OK, "null detector options select runtime");
    EXPECT_TRUE(detector != nullptr, "create detector");
    EXPECT_EQ(invalid_pixels(detector), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "invalid pixels warning");
    EXPECT_TRUE(!snapshot(warn).empty(), "WARN sink receives warning");
    EXPECT_TRUE(snapshot(error).empty(), "ERROR sink filters warning independently");
    EXPECT_EQ(zzt_qrcode_set_runtime_log_sink_level(error_id, ZZT_QRCODE_LOG_LEVEL_WARN), ZZT_QRCODE_OK, "update one sink level");
    EXPECT_EQ(invalid_pixels(detector), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "second warning");
    zzt_qrcode_detector_options_t null_logger_options = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    null_logger_options.log_flags = ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME;
    zzt_qrcode_detector_h null_logger_detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&null_logger_options, &null_logger_detector), ZZT_QRCODE_OK, "null logger propagation is runtime-only");
    const size_t warn_before_null_logger = snapshot(warn).size();
    EXPECT_EQ(invalid_pixels(null_logger_detector), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null logger propagated warning");
    EXPECT_TRUE(snapshot(warn).size() > warn_before_null_logger, "null logger propagation delivers once to runtime");
    EXPECT_EQ(zzt_qrcode_release_detector(null_logger_detector), ZZT_QRCODE_OK, "release null logger detector");
    EXPECT_TRUE(!snapshot(error).empty(), "updated sink receives warning");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(warn_id), ZZT_QRCODE_OK, "remove WARN sink");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(error_id), ZZT_QRCODE_OK, "remove ERROR sink");
    return 0;
}

int test_quiescent_removal_and_reentry() {
    Capture blocking;
    blocking.allow_return = false;
    blocking.allow_destroy = false;
    zzt_qrcode_log_sink_id_t id = 0;
    auto sink_options = options(&blocking, ZZT_QRCODE_LOG_LEVEL_WARN, true);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_options, &id), ZZT_QRCODE_OK, "add blocking sink");
    blocking.self = id;
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    std::thread emitter([&] {
        const zzt_qrcode_error_t error = invalid_pixels(detector);
        if (error != ZZT_QRCODE_ERROR_INVALID_ARGUMENT) std::cerr << "FAIL: blocked event\n";
    });
    wait_entered(blocking);
    std::atomic<bool> removed{false};
    std::thread remover([&] {
        const zzt_qrcode_error_t error = zzt_qrcode_remove_runtime_log_sink(id);
        if (error != ZZT_QRCODE_OK) std::cerr << "FAIL: external remove\n";
        else removed.store(true);
    });
    { std::lock_guard<std::mutex> lock(blocking.mutex); blocking.allow_return = true; }
    blocking.cv.notify_all();
    wait_entered(blocking, true);
    EXPECT_TRUE(!removed.load(), "remove waits for blocked destroy callback");
    { std::lock_guard<std::mutex> lock(blocking.mutex); blocking.allow_destroy = true; }
    blocking.cv.notify_all();
    emitter.join(); remover.join();
    EXPECT_TRUE(removed.load() && blocking.destroys == 1, "external removal completes terminal destroy exactly once");

    Capture self;
    zzt_qrcode_log_sink_id_t self_id = 0;
    auto self_options = options(&self, ZZT_QRCODE_LOG_LEVEL_WARN, true);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&self_options, &self_id), ZZT_QRCODE_OK, "add self removing sink");
    self.self = self_id; self.remove_self = true;
    EXPECT_EQ(invalid_pixels(detector), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "self removal event");
    EXPECT_TRUE(self.destroys == 1, "self removal destroys exactly once");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release detector after reentry");
    return 0;
}

int test_nested_and_routes() {
    Capture primary, secondary;
    zzt_qrcode_log_sink_id_t primary_id = 0, secondary_id = 0;
    auto primary_options = options(&primary), secondary_options = options(&secondary);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&primary_options, &primary_id), ZZT_QRCODE_OK, "add nested primary");
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&secondary_options, &secondary_id), ZZT_QRCODE_OK, "add nested secondary");
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    primary.detector = detector; primary.nested = true;
    EXPECT_EQ(invalid_pixels(detector), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "nested callback event");
    const size_t primary_events = snapshot(primary).size();
    const size_t secondary_events = snapshot(secondary).size();
    EXPECT_TRUE(primary_events == 1, "active callback skipped for nested event");
    EXPECT_TRUE(secondary_events >= 2, "other sink receives nested event");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release nested detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(primary_id), ZZT_QRCODE_OK, "remove nested primary");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(secondary_id), ZZT_QRCODE_OK, "remove nested secondary");

    Capture runtime, custom;
    zzt_qrcode_log_sink_id_t runtime_id = 0, custom_id = 0;
    auto runtime_options = options(&runtime), custom_options = options(&custom);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&runtime_options, &runtime_id), ZZT_QRCODE_OK, "add route runtime");
    zzt_qrcode_logger_h logger = nullptr;
    EXPECT_EQ(zzt_qrcode_create_logger(&logger), ZZT_QRCODE_OK, "create custom logger");
    EXPECT_EQ(zzt_qrcode_logger_add_sink(logger, &custom_options, &custom_id), ZZT_QRCODE_OK, "add custom sink");
    zzt_qrcode_detector_options_t route_options = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    route_options.logger = logger;
    zzt_qrcode_detector_h custom_detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&route_options, &custom_detector), ZZT_QRCODE_OK, "create custom detector");
    clear(runtime); clear(custom);
    EXPECT_EQ(invalid_pixels(custom_detector), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "custom route error");
    EXPECT_TRUE(!snapshot(custom).empty() && snapshot(runtime).empty(), "custom detector overrides runtime");
    EXPECT_EQ(zzt_qrcode_release_detector(custom_detector), ZZT_QRCODE_OK, "release custom detector");
    route_options.log_flags = ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME;
    zzt_qrcode_detector_h propagated = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&route_options, &propagated), ZZT_QRCODE_OK, "create propagated detector");
    clear(runtime); clear(custom);
    EXPECT_EQ(invalid_pixels(propagated), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "propagated route error");
    EXPECT_TRUE(!snapshot(custom).empty() && !snapshot(runtime).empty(), "propagation dual writes");
    Capture victim, added;
    zzt_qrcode_log_sink_id_t victim_id = 0;
    auto victim_options = options(&victim, ZZT_QRCODE_LOG_LEVEL_WARN, true);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&victim_options, &victim_id), ZZT_QRCODE_OK, "add removable runtime sink");
    custom.other = victim_id;
    custom.remove_other = true;
    custom.add_capture = &added;
    custom.add_runtime_once = true;
    clear(runtime); clear(custom); clear(victim); clear(added);
    EXPECT_EQ(invalid_pixels(propagated), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "custom management callback event");
    EXPECT_TRUE(snapshot(victim).empty() && victim.destroys == 1, "custom callback removes idle runtime sink before runtime phase");
    EXPECT_TRUE(snapshot(added).empty() && custom.added_id != 0, "runtime sink added in callback begins next event");
    custom.remove_other = false;
    EXPECT_EQ(invalid_pixels(propagated), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "next event reaches added sink");
    EXPECT_TRUE(!snapshot(added).empty(), "new runtime sink receives next event");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(custom.added_id), ZZT_QRCODE_OK, "remove callback-added sink");
    EXPECT_EQ(zzt_qrcode_release_detector(propagated), ZZT_QRCODE_OK, "release propagated detector");
    EXPECT_EQ(zzt_qrcode_logger_remove_sink(logger, custom_id), ZZT_QRCODE_OK, "remove custom sink");
    EXPECT_EQ(zzt_qrcode_release_logger(logger), ZZT_QRCODE_OK, "release logger");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(runtime_id), ZZT_QRCODE_OK, "remove route runtime");
    return 0;
}

int test_options_handles_and_result_lifetime() {
    Capture runtime, custom;
    zzt_qrcode_log_sink_id_t runtime_id = 123;
    auto runtime_options = options(&runtime);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(nullptr, &runtime_id), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null options rejected");
    EXPECT_TRUE(runtime_id == 0, "failed add clears output ID");
    auto short_options = runtime_options; short_options.struct_size = sizeof(short_options) - 1;
    runtime_id = 123;
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&short_options, &runtime_id), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "undersized options rejected");
    EXPECT_TRUE(runtime_id == 0, "undersized add clears output ID");
    struct LargeSink { zzt_qrcode_log_sink_options_t options; uint64_t tail; } large_sink{runtime_options, 0xdeadbeef};
    large_sink.options.struct_size = sizeof(large_sink);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&large_sink.options, &runtime_id), ZZT_QRCODE_OK, "oversized options accepted");
    EXPECT_EQ(zzt_qrcode_set_runtime_log_sink_level(runtime_id, static_cast<zzt_qrcode_log_level_t>(5)), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "invalid runtime level");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(runtime_id), ZZT_QRCODE_OK, "remove oversized sink");

    zzt_qrcode_logger_h logger = nullptr;
    EXPECT_EQ(zzt_qrcode_create_logger(nullptr), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null logger output");
    EXPECT_EQ(zzt_qrcode_create_logger(&logger), ZZT_QRCODE_OK, "create logger for result lifetime");
    zzt_qrcode_log_sink_id_t custom_id = 0;
    auto custom_options = options(&custom, ZZT_QRCODE_LOG_LEVEL_WARN, true);
    EXPECT_EQ(zzt_qrcode_logger_add_sink(logger, &custom_options, &custom_id), ZZT_QRCODE_OK, "add lifetime sink");
    zzt_qrcode_log_sink_id_t validation_runtime_id = 0;
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&runtime_options, &validation_runtime_id), ZZT_QRCODE_OK, "add validation runtime sink");
    zzt_qrcode_detector_options_t invalid_detector_options = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    invalid_detector_options.logger = logger;
    invalid_detector_options.log_flags = 2;
    zzt_qrcode_detector_h invalid_detector = reinterpret_cast<zzt_qrcode_detector_h>(1);
    clear(custom); clear(runtime);
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&invalid_detector_options, &invalid_detector), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "unknown detector flags rejected");
    EXPECT_TRUE(invalid_detector == nullptr, "failed detector creation clears output");
    EXPECT_TRUE(!snapshot(custom).empty() && snapshot(runtime).empty(), "custom logger receives invalid create event without propagation");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(validation_runtime_id), ZZT_QRCODE_OK, "remove validation runtime sink");
    zzt_qrcode_detector_options_t detector_options = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    detector_options.logger = logger;
    struct LargeDetector { zzt_qrcode_detector_options_t options; uint64_t tail; } large_detector{detector_options, 9};
    large_detector.options.struct_size = sizeof(large_detector);
    zzt_qrcode_detector_h detector = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&large_detector.options, &detector), ZZT_QRCODE_OK, "oversized detector options accepted");
    const unsigned char pixels[1] = {0};
    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, pixels, ZZT_QRCODE_PIXEL_GRAY, 1, 1, 1, &result), ZZT_QRCODE_OK, "create blank result");
    EXPECT_TRUE(result != nullptr, "blank result handle");
    EXPECT_EQ(zzt_qrcode_release_logger(logger), ZZT_QRCODE_OK, "release public logger handle");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release detector before result");
    clear(custom);
    int size = 0;
    EXPECT_EQ(zzt_qrcode_get_result_text(result, 10, nullptr, &size), ZZT_QRCODE_ERROR_INVALID_INDEX, "invalid result index");
    const auto events = snapshot(custom);
    EXPECT_TRUE(!events.empty() && events.back().error == ZZT_QRCODE_ERROR_INVALID_INDEX, "result log reaches retained custom route");
    EXPECT_TRUE(events.back().detector != 0 && events.back().result != 0, "result keeps stable IDs");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release retained result");
    EXPECT_TRUE(custom.destroys == 1, "retained custom sink destroyed once");
    return 0;
}

int test_enum_abi_and_invalid_values() {
    Capture runtime, custom;
    zzt_qrcode_log_sink_id_t runtime_id = 0, custom_id = 0;
    auto runtime_options = options(&runtime, ZZT_QRCODE_LOG_LEVEL_WARN);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&runtime_options, &runtime_id), ZZT_QRCODE_OK, "add enum ABI runtime sink");
    zzt_qrcode_logger_h logger = nullptr;
    EXPECT_EQ(zzt_qrcode_create_logger(&logger), ZZT_QRCODE_OK, "create enum ABI logger");
    auto custom_options = options(&custom, ZZT_QRCODE_LOG_LEVEL_WARN);
    EXPECT_EQ(zzt_qrcode_logger_add_sink(logger, &custom_options, &custom_id), ZZT_QRCODE_OK, "add enum ABI custom sink");

    for (const int32_t level : {INT32_MIN, -1, 5, 8, 99, INT32_MAX}) {
        const auto invalid_level = static_cast<zzt_qrcode_log_level_t>(level);
        EXPECT_EQ(zzt_qrcode_set_runtime_log_sink_level(runtime_id, invalid_level), ZZT_QRCODE_ERROR_INVALID_ARGUMENT,
                  "reject invalid runtime sink level");
        EXPECT_EQ(zzt_qrcode_logger_set_sink_level(logger, custom_id, invalid_level), ZZT_QRCODE_ERROR_INVALID_ARGUMENT,
                  "reject invalid custom sink level");
    }

    zzt_qrcode_detector_options_t detector_options = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    detector_options.logger = logger;
    detector_options.log_flags = ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME;
    zzt_qrcode_detector_h detector = nullptr;
    clear(runtime);
    clear(custom);
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&detector_options, &detector), ZZT_QRCODE_OK,
              "create propagated enum ABI detector");
    EXPECT_TRUE(detector != nullptr, "enum ABI detector created");
    // Both thresholds stay at WARN: the creation INFO event is suppressed on each route.
    EXPECT_EQ(count_events(snapshot(runtime), ZZT_QRCODE_LOG_LEVEL_INFO, "zzt_qrcode_create_detector_with_options"),
              static_cast<size_t>(0), "runtime threshold preserved (INFO suppressed)");
    EXPECT_EQ(count_events(snapshot(custom), ZZT_QRCODE_LOG_LEVEL_INFO, "zzt_qrcode_create_detector_with_options"),
              static_cast<size_t>(0), "custom threshold preserved (INFO suppressed)");

    const unsigned char pixel = 0;
    const zzt_qrcode_region_t region{0, 0, 1, 1};
    auto rejected = [&](const char *operation, const std::string &detail, auto call) {
        clear(runtime);
        clear(custom);
        auto result = reinterpret_cast<zzt_qrcode_result_h>(1);
        EXPECT_EQ(call(&result), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "invalid enum value rejected");
        EXPECT_TRUE(result == nullptr, "rejected decode clears output");
        for (Capture *capture : {&runtime, &custom}) {
            const auto events = snapshot(*capture);
            EXPECT_EQ(events.size(), static_cast<size_t>(1), "exactly one WARN per sink");
            const Event &event = events.front();
            EXPECT_EQ(event.level, ZZT_QRCODE_LOG_LEVEL_WARN, "rejected decode WARN level");
            EXPECT_EQ(event.error, ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "rejected decode WARN error");
            EXPECT_TRUE(event.operation == operation, "rejected decode WARN operation");
            EXPECT_EQ(event.message, std::string("Warning in ") + operation + ": " + detail, "rejected decode WARN message");
            EXPECT_TRUE(event.detector != 0 && event.result == 0, "rejected decode WARN context");
        }
        return 0;
    };

    auto check_extended = [&](zzt_qrcode_pixel_format_t format, zzt_qrcode_row_order_t order,
                              const std::string &detail) {
        if (rejected("zzt_qrcode_detect_and_decode_pixels_ex", detail, [&](auto out) {
                return zzt_qrcode_detect_and_decode_pixels_ex(detector, &pixel, format, 1, 1, 1, order, out);
            })) return 1;
        return rejected("zzt_qrcode_detect_and_decode_pixels_roi", detail, [&](auto out) {
            return zzt_qrcode_detect_and_decode_pixels_roi(detector, &pixel, format, 1, 1, 1, order, &region, out);
        });
    };
    for (const int32_t value : {INT32_MIN, -1, 7, 99, INT32_MAX}) {
        const auto format = static_cast<zzt_qrcode_pixel_format_t>(value);
        const std::string detail = "unsupported pixel format (format=" + std::to_string(value) +
                                   ", width=1, height=1, stride=1)";
        if (rejected("zzt_qrcode_detect_and_decode_pixels", detail, [&](auto out) {
                return zzt_qrcode_detect_and_decode_pixels(detector, &pixel, format, 1, 1, 1, out);
            })) return 1;
        if (check_extended(format, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, detail)) return 1;
    }
    for (const int32_t value : {INT32_MIN, -1, 2, 99, INT32_MAX}) {
        if (check_extended(ZZT_QRCODE_PIXEL_GRAY, static_cast<zzt_qrcode_row_order_t>(value),
                           "invalid row order (format=0, width=1, height=1, stride=1)")) return 1;
    }
    for (const uint32_t flags : {2u, 0x80000000u, UINT32_MAX}) {
        zzt_qrcode_detector_options_t invalid_options = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
        invalid_options.log_flags = static_cast<zzt_qrcode_detector_log_flags_t>(flags);
        zzt_qrcode_detector_h invalid_detector = reinterpret_cast<zzt_qrcode_detector_h>(1);
        clear(runtime);
        clear(custom);
        EXPECT_EQ(zzt_qrcode_create_detector_with_options(&invalid_options, &invalid_detector),
                  ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "reject invalid detector log flags");
        EXPECT_TRUE(invalid_detector == nullptr, "rejected detector creation clears output");
        const auto events = snapshot(runtime);
        EXPECT_EQ(events.size(), static_cast<size_t>(1), "flags rejection warns runtime once");
        EXPECT_EQ(events.front().level, ZZT_QRCODE_LOG_LEVEL_WARN, "flags rejection WARN level");
        EXPECT_EQ(events.front().error, ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "flags rejection WARN error");
        EXPECT_TRUE(events.front().operation == "zzt_qrcode_create_detector_with_options", "flags rejection WARN operation");
        EXPECT_EQ(events.front().message,
                  std::string("Warning in zzt_qrcode_create_detector_with_options: invalid log flags"),
                  "flags rejection WARN message");
        EXPECT_TRUE(events.front().detector == 0 && events.front().result == 0, "flags rejection WARN context");
        EXPECT_TRUE(snapshot(custom).empty(), "runtime-only flags warning");
    }

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release enum ABI detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(runtime_id), ZZT_QRCODE_OK, "remove enum ABI runtime sink");
    EXPECT_EQ(zzt_qrcode_logger_remove_sink(logger, custom_id), ZZT_QRCODE_OK, "remove enum ABI custom sink");
    EXPECT_EQ(zzt_qrcode_release_logger(logger), ZZT_QRCODE_OK, "release enum ABI logger");
    EXPECT_EQ(test_c_api_enum_abi_from_c(), 0, "C enum ABI validation");
    return 0;
}

int test_decode_completion() {
    Capture capture;
    zzt_qrcode_log_sink_id_t id = 0;
    auto sink_options = options(&capture, ZZT_QRCODE_LOG_LEVEL_DEBUG);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_options, &id), ZZT_QRCODE_OK, "add DEBUG completion sink");
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create completion detector");
    clear(capture);
    const unsigned char pixels[100] = {};
    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, pixels, ZZT_QRCODE_PIXEL_GRAY, 10, 10, 10, &result), ZZT_QRCODE_OK, "complete blank decode");
    EXPECT_TRUE(result != nullptr, "blank decode result");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release blank decode result");
    const auto events = snapshot(capture);
    EXPECT_EQ(events.size(), static_cast<size_t>(1), "DEBUG receives exactly one decode event");
    const Event &event = events.front();
    EXPECT_EQ(event.level, ZZT_QRCODE_LOG_LEVEL_DEBUG, "completion is DEBUG");
    EXPECT_EQ(event.error, ZZT_QRCODE_OK, "completion has OK error");
    EXPECT_TRUE(event.detector != 0 && event.result == 0, "completion carries detector context only");
    EXPECT_TRUE(event.operation == "zzt_qrcode_detect_and_decode_pixels", "completion names public decode operation");
    EXPECT_TRUE(contains(event.message, "completed") && contains(event.message, "result_count=0") &&
                        contains(event.message, "total_duration_ms="),
                "completion includes decode summary");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release completion detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(id), ZZT_QRCODE_OK, "remove DEBUG completion sink");
    return 0;
}

int test_decode_filter_boundaries() {
    Capture verbose, debug, info, warn;
    zzt_qrcode_log_sink_id_t verbose_id = 0, debug_id = 0, info_id = 0, warn_id = 0;
    auto verbose_options = options(&verbose, ZZT_QRCODE_LOG_LEVEL_VERBOSE);
    auto debug_options = options(&debug, ZZT_QRCODE_LOG_LEVEL_DEBUG);
    auto info_options = options(&info, ZZT_QRCODE_LOG_LEVEL_INFO);
    auto warn_options = options(&warn, ZZT_QRCODE_LOG_LEVEL_WARN);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&verbose_options, &verbose_id), ZZT_QRCODE_OK, "add VERBOSE filter sink");
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&debug_options, &debug_id), ZZT_QRCODE_OK, "add DEBUG filter sink");
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&info_options, &info_id), ZZT_QRCODE_OK, "add INFO filter sink");
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&warn_options, &warn_id), ZZT_QRCODE_OK, "add WARN filter sink");
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create filter detector");
    clear(verbose); clear(debug); clear(info); clear(warn);
    const unsigned char pixels[100] = {};
    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, pixels, ZZT_QRCODE_PIXEL_GRAY, 10, 10, 10, &result), ZZT_QRCODE_OK, "filter blank decode");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release filter result");
    const auto verbose_events = snapshot(verbose);
    const auto debug_events = snapshot(debug);
    EXPECT_TRUE(verbose_events.size() > 1 &&
                        count_events(verbose_events, ZZT_QRCODE_LOG_LEVEL_DEBUG,
                                     "zzt_qrcode_detect_and_decode_pixels") == 1,
                "VERBOSE receives completion and phase timings");
    EXPECT_EQ(debug_events.size(), static_cast<size_t>(1), "DEBUG receives only completion");
    EXPECT_EQ(debug_events.front().level, ZZT_QRCODE_LOG_LEVEL_DEBUG, "DEBUG event has completion severity");
    EXPECT_TRUE(snapshot(info).empty() && snapshot(warn).empty(), "INFO and WARN receive no decode event");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release filter detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(verbose_id), ZZT_QRCODE_OK, "remove VERBOSE filter sink");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(debug_id), ZZT_QRCODE_OK, "remove DEBUG filter sink");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(info_id), ZZT_QRCODE_OK, "remove INFO filter sink");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(warn_id), ZZT_QRCODE_OK, "remove WARN filter sink");
    return 0;
}

int test_detector_lifecycle() {
    Capture info, warn, runtime, custom;
    zzt_qrcode_log_sink_id_t info_id = 0, warn_id = 0, runtime_id = 0, custom_id = 0;
    auto info_options = options(&info, ZZT_QRCODE_LOG_LEVEL_INFO);
    auto warn_options = options(&warn, ZZT_QRCODE_LOG_LEVEL_WARN);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&info_options, &info_id), ZZT_QRCODE_OK, "add INFO lifecycle sink");
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&warn_options, &warn_id), ZZT_QRCODE_OK, "add WARN lifecycle sink");
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create default lifecycle detector");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release default lifecycle detector");
    const auto default_events = snapshot(info);
    EXPECT_EQ(default_events.size(), static_cast<size_t>(2), "default lifecycle emits created and released");
    EXPECT_EQ(default_events[0].level, ZZT_QRCODE_LOG_LEVEL_INFO, "create lifecycle is INFO");
    EXPECT_EQ(default_events[1].level, ZZT_QRCODE_LOG_LEVEL_INFO, "release lifecycle is INFO");
    EXPECT_TRUE(default_events[0].detector != 0 && default_events[0].detector == default_events[1].detector,
                "lifecycle events retain detector ID");
    EXPECT_TRUE(default_events[0].message == "zzt_qrcode_create_detector: detector created" &&
                        default_events[1].message == "zzt_qrcode_release_detector: detector released",
                "default lifecycle messages are stable");
    EXPECT_TRUE(snapshot(warn).empty(), "WARN filters lifecycle events");

    auto runtime_options = options(&runtime, ZZT_QRCODE_LOG_LEVEL_INFO);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&runtime_options, &runtime_id), ZZT_QRCODE_OK, "add lifecycle route runtime sink");
    zzt_qrcode_logger_h logger = nullptr;
    EXPECT_EQ(zzt_qrcode_create_logger(&logger), ZZT_QRCODE_OK, "create lifecycle custom logger");
    auto custom_options = options(&custom, ZZT_QRCODE_LOG_LEVEL_INFO);
    EXPECT_EQ(zzt_qrcode_logger_add_sink(logger, &custom_options, &custom_id), ZZT_QRCODE_OK, "add lifecycle custom sink");
    zzt_qrcode_detector_options_t detector_options = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    detector_options.logger = logger;
    clear(runtime); clear(custom);
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&detector_options, &detector), ZZT_QRCODE_OK, "create custom lifecycle detector");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release custom lifecycle detector");
    EXPECT_EQ(snapshot(custom).size(), static_cast<size_t>(2), "custom route receives lifecycle events");
    EXPECT_TRUE(snapshot(runtime).empty(), "custom route suppresses runtime lifecycle without propagation");
    detector_options.log_flags = ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME;
    clear(runtime); clear(custom);
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&detector_options, &detector), ZZT_QRCODE_OK, "create propagated lifecycle detector");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release propagated lifecycle detector");
    EXPECT_EQ(snapshot(custom).size(), static_cast<size_t>(2), "custom route receives propagated lifecycle events");
    EXPECT_EQ(snapshot(runtime).size(), static_cast<size_t>(2), "runtime receives propagated lifecycle events");

    clear(info); clear(warn);
    EXPECT_EQ(zzt_qrcode_release_detector(nullptr), ZZT_QRCODE_ERROR_INVALID_HANDLE, "reject invalid lifecycle release");
    EXPECT_TRUE(!snapshot(warn).empty(), "invalid release remains a WARN");
    for (const Event &event : snapshot(info)) {
        EXPECT_TRUE(event.level != ZZT_QRCODE_LOG_LEVEL_INFO ||
                            !contains(event.message, "zzt_qrcode_release_detector: detector released"),
                    "invalid release never emits lifecycle completion");
    }
    EXPECT_EQ(zzt_qrcode_logger_remove_sink(logger, custom_id), ZZT_QRCODE_OK, "remove lifecycle custom sink");
    EXPECT_EQ(zzt_qrcode_release_logger(logger), ZZT_QRCODE_OK, "release lifecycle custom logger");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(runtime_id), ZZT_QRCODE_OK, "remove lifecycle route runtime sink");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(warn_id), ZZT_QRCODE_OK, "remove WARN lifecycle sink");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(info_id), ZZT_QRCODE_OK, "remove INFO lifecycle sink");
    return 0;
}

int test_timing_and_privacy() {
    Capture capture;
    zzt_qrcode_log_sink_id_t id = 0;
    auto sink_options = options(&capture, ZZT_QRCODE_LOG_LEVEL_VERBOSE);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_options, &id), ZZT_QRCODE_OK, "add verbose timing sink");
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    const unsigned char pixels[100] = {};
    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, pixels, ZZT_QRCODE_PIXEL_GRAY, 10, 10, 10, &result), ZZT_QRCODE_OK, "timed pixels");
    if (result != nullptr) zzt_qrcode_release_result(result);
    const char *path = "SENTINEL_PATH_xyz_123_SECRET";
    EXPECT_EQ(zzt_qrcode_detect_and_decode_path_u8(detector, reinterpret_cast<const char8_t *>(path), &result), ZZT_QRCODE_ERROR_DECODE_FAILED, "timed invalid path");
    const unsigned char encoded[] = "SENTINEL_RAW_QR_TEXT_456_SECRET";
    EXPECT_EQ(zzt_qrcode_detect_and_decode_data(detector, encoded, static_cast<int>(sizeof(encoded)), &result), ZZT_QRCODE_ERROR_DECODE_FAILED, "timed invalid raw data");
    const auto events = snapshot(capture);
    bool phase_timing = false;
    bool completion = false;
    for (const Event &event : events) {
        if (event.level == ZZT_QRCODE_LOG_LEVEL_VERBOSE) {
            phase_timing = true;
            EXPECT_TRUE(event.error == ZZT_QRCODE_OK, "phase timing event has OK error");
        }
        if (event.operation == "zzt_qrcode_detect_and_decode_pixels" &&
                event.level == ZZT_QRCODE_LOG_LEVEL_DEBUG) {
            completion = contains(event.message, "completed") && contains(event.message, "result_count=0") &&
                         contains(event.message, "total_duration_ms=");
        }
        EXPECT_TRUE(!contains(event.message, "total duration:"), "legacy total duration message is absent");
        EXPECT_TRUE(!contains(event.message, path), "path sentinel does not leak");
        EXPECT_TRUE(!contains(event.message, "SENTINEL_RAW_QR_TEXT_456_SECRET"), "raw input does not leak");
        EXPECT_TRUE(!event.operation.empty(), "operation is populated");
    }
    EXPECT_TRUE(phase_timing && completion, "verbose captures phase timings and DEBUG completion");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release timing detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(id), ZZT_QRCODE_OK, "remove timing sink");
    return 0;
}

int test_pixel_formats() {
    struct FormatCase {
        zzt_qrcode_pixel_format_t format;
        int bpp;
        const char *name;
    };
    const FormatCase cases[] = {
        {ZZT_QRCODE_PIXEL_GRAY, 1, "GRAY"},
        {ZZT_QRCODE_PIXEL_RGB, 3, "RGB"},
        {ZZT_QRCODE_PIXEL_BGR, 3, "BGR"},
        {ZZT_QRCODE_PIXEL_RGBA, 4, "RGBA"},
        {ZZT_QRCODE_PIXEL_BGRA, 4, "BGRA"},
        {ZZT_QRCODE_PIXEL_ARGB, 4, "ARGB"},
        {ZZT_QRCODE_PIXEL_ABGR, 4, "ABGR"},
    };
    const struct SizeCase {
        int width;
        int height;
    } sizes[] = {{16, 16}, {9, 7}};

    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create pixel format detector");

    for (const auto &fmt : cases) {
        for (const auto &sz : sizes) {
            std::vector<unsigned char> compact(static_cast<size_t>(sz.width) * static_cast<size_t>(sz.height) * static_cast<size_t>(fmt.bpp), 0x7F);
            zzt_qrcode_result_h result = nullptr;
            EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, compact.data(), fmt.format, sz.width, sz.height, 0, &result),
                      ZZT_QRCODE_OK, "compact pixel format decode");
            EXPECT_TRUE(result != nullptr, "compact pixel format result handle");
            EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release compact pixel format result");

            const int padded_stride = sz.width * fmt.bpp + 7;
            std::vector<unsigned char> padded(static_cast<size_t>(padded_stride) * static_cast<size_t>(sz.height), 0x55);
            result = nullptr;
            EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, padded.data(), fmt.format, sz.width, sz.height, padded_stride, &result),
                      ZZT_QRCODE_OK, "padded pixel format decode");
            EXPECT_TRUE(result != nullptr, "padded pixel format result handle");
            EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release padded pixel format result");
        }
    }

    const unsigned char sample[64] = {};
    zzt_qrcode_result_h invalid_result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, sample, ZZT_QRCODE_PIXEL_RGBA, 4, 4, -1, &invalid_result),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "negative stride rejected");
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, sample, ZZT_QRCODE_PIXEL_RGBA, 4, 4, 15, &invalid_result),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "undersized stride rejected");
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, sample, static_cast<zzt_qrcode_pixel_format_t>(99), 4, 4, 0, &invalid_result),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "invalid pixel format rejected");

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release pixel format detector");
    return 0;
}

int test_unicode_paths() {
    const char suffix_u8[] = "zzt_qr_\xE6\xB5\x8B\xE8\xAF\x95_\xE3\x83\x86\xE3\x82\xB9\xE3\x83\x88_\xF0\x9F\x94\x8D.pgm";
    const char16_t suffix_u16[] = {
        u'z', u'z', u't', u'_', u'q', u'r', u'_',
        0x6D4B, 0x8BD5, u'_',
        0x30C6, 0x30B9, 0x30C8, u'_',
        0xD83D, 0xDD0D,
        u'.', u'p', u'g', u'm', 0
    };

    std::u16string path_u16;
    std::vector<char8_t> path_u8;

#ifdef _WIN32
    wchar_t temp_dir[MAX_PATH + 1] = {};
    const DWORD temp_len = GetTempPathW(MAX_PATH + 1, temp_dir);
    EXPECT_TRUE(temp_len > 0 && temp_len <= MAX_PATH, "get windows temp directory");
    path_u16.assign(reinterpret_cast<const char16_t *>(temp_dir), temp_len);
    path_u16.append(suffix_u16);

    const int u8_len = WideCharToMultiByte(
            CP_UTF8, 0, reinterpret_cast<LPCWCH>(path_u16.c_str()), -1, nullptr, 0, nullptr, nullptr);
    EXPECT_TRUE(u8_len > 0, "measure utf-8 temp path");
    path_u8.resize(static_cast<size_t>(u8_len), 0);
    EXPECT_TRUE(WideCharToMultiByte(
                        CP_UTF8, 0, reinterpret_cast<LPCWCH>(path_u16.c_str()), -1,
                        reinterpret_cast<LPSTR>(path_u8.data()), u8_len, nullptr, nullptr) > 0,
                "convert temp path to utf-8");
#else
    const char *env_tmp = std::getenv("TMPDIR");
    std::string dir_u8 = (env_tmp != nullptr && env_tmp[0] != '\0') ? env_tmp : "/tmp";
    if (dir_u8.back() != '/') dir_u8.push_back('/');
    const std::string full_u8 = dir_u8 + suffix_u8;
    path_u8.assign(full_u8.begin(), full_u8.end());
    path_u8.push_back(0);
    for (size_t i = 0; i < full_u8.size(); ++i) {
        const unsigned char b = static_cast<unsigned char>(full_u8[i]);
        if (b < 0x80u) {
            path_u16.push_back(b);
        } else if ((b & 0xE0u) == 0xC0u && i + 1 < full_u8.size()) {
            const uint32_t cp = ((b & 0x1Fu) << 6) | (static_cast<unsigned char>(full_u8[i + 1]) & 0x3Fu);
            path_u16.push_back(static_cast<char16_t>(cp));
            i += 1;
        } else if ((b & 0xF0u) == 0xE0u && i + 2 < full_u8.size()) {
            const uint32_t cp = ((b & 0x0Fu) << 12) |
                                ((static_cast<unsigned char>(full_u8[i + 1]) & 0x3Fu) << 6) |
                                (static_cast<unsigned char>(full_u8[i + 2]) & 0x3Fu);
            path_u16.push_back(static_cast<char16_t>(cp));
            i += 2;
        } else if ((b & 0xF8u) == 0xF0u && i + 3 < full_u8.size()) {
            uint32_t cp = ((b & 0x07u) << 18) |
                          ((static_cast<unsigned char>(full_u8[i + 1]) & 0x3Fu) << 12) |
                          ((static_cast<unsigned char>(full_u8[i + 2]) & 0x3Fu) << 6) |
                          (static_cast<unsigned char>(full_u8[i + 3]) & 0x3Fu);
            cp -= 0x10000u;
            path_u16.push_back(static_cast<char16_t>(0xD800u | (cp >> 10)));
            path_u16.push_back(static_cast<char16_t>(0xDC00u | (cp & 0x3FFu)));
            i += 3;
        }
    }
#endif

    struct TempFileGuard {
#ifdef _WIN32
        std::u16string path;
        ~TempFileGuard() {
            if (!path.empty()) _wremove(reinterpret_cast<const wchar_t *>(path.c_str()));
        }
#else
        std::string path;
        ~TempFileGuard() {
            if (!path.empty()) std::remove(path.c_str());
        }
#endif
    } temp_guard{
#ifdef _WIN32
        path_u16
#else
        std::string(reinterpret_cast<const char *>(path_u8.data()))
#endif
    };

    {
#ifdef _WIN32
        FILE *fp = _wfopen(reinterpret_cast<const wchar_t *>(path_u16.c_str()), L"wb");
#else
        FILE *fp = std::fopen(reinterpret_cast<const char *>(path_u8.data()), "wb");
#endif
        EXPECT_TRUE(fp != nullptr, "create unicode temp pgm file");
        const char header[] = "P5\n24 24\n255\n";
        const std::vector<unsigned char> pixels(24 * 24, 0);
        const size_t wrote_hdr = std::fwrite(header, 1, sizeof(header) - 1, fp);
        const size_t wrote_px = std::fwrite(pixels.data(), 1, pixels.size(), fp);
        const int closed = std::fclose(fp);
        EXPECT_TRUE(wrote_hdr == sizeof(header) - 1 && wrote_px == pixels.size() && closed == 0,
                    "write unicode temp pgm file");
    }

    (void) suffix_u8;
    (void) suffix_u16;

    Capture capture;
    zzt_qrcode_log_sink_id_t sink_id = 0;
    auto sink_options = options(&capture, ZZT_QRCODE_LOG_LEVEL_WARN);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_options, &sink_id), ZZT_QRCODE_OK, "add unicode path log sink");

    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create unicode path detector");

    zzt_qrcode_result_h result_u8 = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_path_u8(detector, path_u8.data(), &result_u8),
              ZZT_QRCODE_OK, "decode unicode path u8");
    EXPECT_TRUE(result_u8 != nullptr, "unicode path u8 result handle");
    EXPECT_EQ(zzt_qrcode_release_result(result_u8), ZZT_QRCODE_OK, "release unicode path u8 result");

    zzt_qrcode_result_h result_u16 = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_path_u16(detector, path_u16.c_str(), &result_u16),
              ZZT_QRCODE_OK, "decode unicode path u16");
    EXPECT_TRUE(result_u16 != nullptr, "unicode path u16 result handle");
    EXPECT_EQ(zzt_qrcode_release_result(result_u16), ZZT_QRCODE_OK, "release unicode path u16 result");

    clear(capture);
    const char16_t lone_high[] = {0xD800, u'S', u'E', u'C', u'R', u'E', u'T', 0};
    const char16_t lone_low[] = {0xDC00, u'S', u'E', u'C', u'R', u'E', u'T', 0};
    zzt_qrcode_result_h invalid_result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_path_u16(detector, lone_high, &invalid_result),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "reject lone high surrogate utf-16 path");
    EXPECT_EQ(zzt_qrcode_detect_and_decode_path_u16(detector, lone_low, &invalid_result),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "reject lone low surrogate utf-16 path");
    for (const Event &event : snapshot(capture)) {
        EXPECT_TRUE(!contains(event.message, "SECRET"), "invalid utf-16 log does not leak path");
    }

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release unicode path detector");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(sink_id), ZZT_QRCODE_OK, "remove unicode path log sink");
    return 0;
}

bool point_near(float x, float y, float expected_x, float expected_y, float tolerance) {
    return std::fabs(x - expected_x) <= tolerance && std::fabs(y - expected_y) <= tolerance;
}

int test_real_qrcode_decode() {
    auto verify_qr_case = [&](zzt_qrcode_detector_h detector, zzt_qrcode_pixel_format_t format,
                              int module_size, int quiet_zone, int extra_stride) -> int {
        const int dim_modules = 21 + 2 * quiet_zone;
        const int width = dim_modules * module_size;
        const int height = dim_modules * module_size;
        const int bpp = bytes_per_pixel(format);

        const int stride = extra_stride > 0 ? (width * bpp + extra_stride) : 0;
        const int row_bytes = stride > 0 ? stride : (width * bpp);
        std::vector<unsigned char> buffer(static_cast<size_t>(row_bytes) * static_cast<size_t>(height), 0xFF);
        render_qr_onto_canvas(buffer, width, height, row_bytes, format, kQrV1Hello, 21, 0, 0,
                              module_size, quiet_zone);

        zzt_qrcode_result_h result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, buffer.data(), format, width, height, stride, &result),
                  ZZT_QRCODE_OK, "decode rendered QR code");
        EXPECT_TRUE(result != nullptr, "rendered QR result handle");

        int count = 0;
        EXPECT_EQ(zzt_qrcode_get_result_size(result, &count), ZZT_QRCODE_OK, "get QR result count");
        EXPECT_EQ(count, 1, "rendered QR code count == 1");

        int text_len = 0;
        EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, nullptr, &text_len), ZZT_QRCODE_OK, "query QR text len");
        EXPECT_EQ(text_len, 6, "QR text buffer size == 6");
        std::vector<char> text(static_cast<size_t>(text_len), 0);
        EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, text.data(), &text_len), ZZT_QRCODE_OK, "read QR text");
        EXPECT_TRUE(std::strcmp(text.data(), "HELLO") == 0, "decoded QR text == HELLO");

        int pts_len = 0;
        EXPECT_EQ(zzt_qrcode_get_result_points(result, 0, nullptr, &pts_len), ZZT_QRCODE_OK, "query QR points len");
        EXPECT_EQ(pts_len, 6, "Version 1 QR has 3 points (6 floats)");
        std::vector<float> pts(static_cast<size_t>(pts_len), -1.0f);
        EXPECT_EQ(zzt_qrcode_get_result_points(result, 0, pts.data(), &pts_len), ZZT_QRCODE_OK, "read QR points");
        for (int i = 0; i < pts_len / 2; ++i) {
            EXPECT_TRUE(pts[i * 2] >= 0.0f && pts[i * 2] <= static_cast<float>(width), "QR point x in range");
            EXPECT_TRUE(pts[i * 2 + 1] >= 0.0f && pts[i * 2 + 1] <= static_cast<float>(height), "QR point y in range");
        }
        const float tol = 1.5f * static_cast<float>(module_size);
        const float near_c = (static_cast<float>(quiet_zone) + 3.5f) * static_cast<float>(module_size);
        const float far_c = (static_cast<float>(quiet_zone) + 17.5f) * static_cast<float>(module_size);
        EXPECT_TRUE(point_near(pts[0], pts[1], near_c, far_c, tol), "V1 point[0] is bottomLeft");
        EXPECT_TRUE(point_near(pts[2], pts[3], near_c, near_c, tol), "V1 point[1] is topLeft");
        EXPECT_TRUE(point_near(pts[4], pts[5], far_c, near_c, tol), "V1 point[2] is topRight");

        EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release QR result");
        return 0;
    };

    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create real QR decode detector");

    if (int r = verify_qr_case(detector, ZZT_QRCODE_PIXEL_GRAY, 8, 4, 0)) return r;
    if (int r = verify_qr_case(detector, ZZT_QRCODE_PIXEL_ARGB, 8, 4, 0)) return r;
    if (int r = verify_qr_case(detector, ZZT_QRCODE_PIXEL_ABGR, 8, 4, 0)) return r;
    if (int r = verify_qr_case(detector, ZZT_QRCODE_PIXEL_RGB, 8, 4, 5)) return r;
    if (int r = verify_qr_case(detector, ZZT_QRCODE_PIXEL_GRAY, 2, 12, 0)) return r;

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release real QR decode detector");
    return 0;
}

int test_qrcode_variants_and_scaling() {
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create variant QR decode detector");

    // 1. Mirrored Version 1 QR: verifies applyMirroredCorrection swaps BL and TR
    {
        const int ms = 6;
        const int qz = 4;
        const int dim = 21;
        const int size = (dim + 2 * qz) * ms;
        std::vector<unsigned char> buf(static_cast<size_t>(size) * static_cast<size_t>(size), 0xFF);
        render_qr_onto_canvas(buf, size, size, size, ZZT_QRCODE_PIXEL_GRAY, kQrV1Hello, dim, 0, 0, ms, qz, true);

        zzt_qrcode_result_h result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, buf.data(), ZZT_QRCODE_PIXEL_GRAY, size, size, 0, &result),
                  ZZT_QRCODE_OK, "decode mirrored V1 QR");
        int count = 0;
        EXPECT_EQ(zzt_qrcode_get_result_size(result, &count), ZZT_QRCODE_OK, "mirrored V1 result count");
        EXPECT_EQ(count, 1, "mirrored V1 count == 1");
        int text_len = 0;
        EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, nullptr, &text_len), ZZT_QRCODE_OK, "mirrored V1 text len");
        std::vector<char> text(static_cast<size_t>(text_len), 0);
        EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, text.data(), &text_len), ZZT_QRCODE_OK, "mirrored V1 text");
        EXPECT_TRUE(std::strcmp(text.data(), "HELLO") == 0, "mirrored V1 text == HELLO");

        int pts_len = 0;
        EXPECT_EQ(zzt_qrcode_get_result_points(result, 0, nullptr, &pts_len), ZZT_QRCODE_OK, "mirrored V1 pts len");
        EXPECT_EQ(pts_len, 6, "mirrored V1 has 3 points (6 floats)");
        std::vector<float> pts(static_cast<size_t>(pts_len), -1.0f);
        EXPECT_EQ(zzt_qrcode_get_result_points(result, 0, pts.data(), &pts_len), ZZT_QRCODE_OK, "mirrored V1 pts");
        const float tol = 1.5f * static_cast<float>(ms);
        const float near_c = (static_cast<float>(qz) + 3.5f) * static_cast<float>(ms);
        const float far_c = (static_cast<float>(qz) + 17.5f) * static_cast<float>(ms);
        EXPECT_TRUE(point_near(pts[0], pts[1], far_c, far_c, tol), "mirrored V1 point[0] is logical BL");
        EXPECT_TRUE(point_near(pts[2], pts[3], far_c, near_c, tol), "mirrored V1 point[1] is logical TL");
        EXPECT_TRUE(point_near(pts[4], pts[5], near_c, near_c, tol), "mirrored V1 point[2] is logical TR");
        EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release mirrored V1 result");
    }

    // 2. Version 2 QR (25x25): verifies 4 localization points [BL, TL, TR, AP]
    {
        const int ms = 6;
        const int qz = 4;
        const int dim = 25;
        const int size = (dim + 2 * qz) * ms;
        std::vector<unsigned char> buf(static_cast<size_t>(size) * static_cast<size_t>(size), 0xFF);
        render_qr_onto_canvas(buf, size, size, size, ZZT_QRCODE_PIXEL_GRAY, kQrV2Test, dim, 0, 0, ms, qz);

        zzt_qrcode_result_h result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, buf.data(), ZZT_QRCODE_PIXEL_GRAY, size, size, 0, &result),
                  ZZT_QRCODE_OK, "decode V2 QR");
        int count = 0;
        EXPECT_EQ(zzt_qrcode_get_result_size(result, &count), ZZT_QRCODE_OK, "V2 result count");
        EXPECT_EQ(count, 1, "V2 count == 1");
        int text_len = 0;
        EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, nullptr, &text_len), ZZT_QRCODE_OK, "V2 text len");
        std::vector<char> text(static_cast<size_t>(text_len), 0);
        EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, text.data(), &text_len), ZZT_QRCODE_OK, "V2 text");
        EXPECT_TRUE(std::strcmp(text.data(), "ZZT-QRCODE-V2-TEST-001") == 0, "V2 decoded text matches");

        int pts_len = 0;
        EXPECT_EQ(zzt_qrcode_get_result_points(result, 0, nullptr, &pts_len), ZZT_QRCODE_OK, "V2 pts len");
        EXPECT_EQ(pts_len, 8, "V2 QR has 4 points (8 floats)");
        std::vector<float> pts(static_cast<size_t>(pts_len), -1.0f);
        EXPECT_EQ(zzt_qrcode_get_result_points(result, 0, pts.data(), &pts_len), ZZT_QRCODE_OK, "V2 pts");
        const float tol = 1.5f * static_cast<float>(ms);
        const float c_3_5 = (static_cast<float>(qz) + 3.5f) * static_cast<float>(ms);
        const float c_21_5 = (static_cast<float>(qz) + 21.5f) * static_cast<float>(ms);
        const float c_18_5 = (static_cast<float>(qz) + 18.5f) * static_cast<float>(ms);
        EXPECT_TRUE(point_near(pts[0], pts[1], c_3_5, c_21_5, tol), "V2 point[0] is bottomLeft");
        EXPECT_TRUE(point_near(pts[2], pts[3], c_3_5, c_3_5, tol), "V2 point[1] is topLeft");
        EXPECT_TRUE(point_near(pts[4], pts[5], c_21_5, c_3_5, tol), "V2 point[2] is topRight");
        EXPECT_TRUE(point_near(pts[6], pts[7], c_18_5, c_18_5, tol), "V2 point[3] is alignmentPattern");
        EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release V2 result");
    }

    // 3. Multi-QR + high-res bicubic downscale (1200x800 > 400x400 target area)
    {
        const int canvas_w = 1200;
        const int canvas_h = 800;
        const int ms = 8;
        const int qz = 4;
        const int v1_ox = 80, v1_oy = 200;
        const int v2_ox = 650, v2_oy = 180;
        std::vector<unsigned char> canvas(static_cast<size_t>(canvas_w) * static_cast<size_t>(canvas_h), 0xFF);
        render_qr_onto_canvas(canvas, canvas_w, canvas_h, canvas_w, ZZT_QRCODE_PIXEL_GRAY,
                              kQrV1Hello, 21, v1_ox, v1_oy, ms, qz);
        render_qr_onto_canvas(canvas, canvas_w, canvas_h, canvas_w, ZZT_QRCODE_PIXEL_GRAY,
                              kQrV2Test, 25, v2_ox, v2_oy, ms, qz);

        zzt_qrcode_result_h result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, canvas.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                      canvas_w, canvas_h, 0, &result),
                  ZZT_QRCODE_OK, "decode multi-QR high-res canvas");
        int count = 0;
        EXPECT_EQ(zzt_qrcode_get_result_size(result, &count), ZZT_QRCODE_OK, "multi-QR result count");
        EXPECT_EQ(count, 2, "multi-QR count == 2 without duplicates");

        bool saw_v1 = false;
        bool saw_v2 = false;
        const float tol = 2.0f * static_cast<float>(ms);
        for (int idx = 0; idx < count; ++idx) {
            int text_len = 0;
            EXPECT_EQ(zzt_qrcode_get_result_text(result, idx, nullptr, &text_len), ZZT_QRCODE_OK, "multi-QR text len");
            std::vector<char> text(static_cast<size_t>(text_len), 0);
            EXPECT_EQ(zzt_qrcode_get_result_text(result, idx, text.data(), &text_len), ZZT_QRCODE_OK, "multi-QR text");
            int pts_len = 0;
            EXPECT_EQ(zzt_qrcode_get_result_points(result, idx, nullptr, &pts_len), ZZT_QRCODE_OK, "multi-QR pts len");
            std::vector<float> pts(static_cast<size_t>(pts_len), -1.0f);
            EXPECT_EQ(zzt_qrcode_get_result_points(result, idx, pts.data(), &pts_len), ZZT_QRCODE_OK, "multi-QR pts");

            if (std::strcmp(text.data(), "HELLO") == 0) {
                EXPECT_TRUE(!saw_v1, "V1 QR appears only once");
                EXPECT_EQ(pts_len, 6, "multi-QR V1 has 6 floats");
                const float tlx = v1_ox + (qz + 3.5f) * ms;
                const float tly = v1_oy + (qz + 3.5f) * ms;
                EXPECT_TRUE(point_near(pts[2], pts[3], tlx, tly, tol), "multi-QR V1 topLeft matches placement");
                saw_v1 = true;
            } else if (std::strcmp(text.data(), "ZZT-QRCODE-V2-TEST-001") == 0) {
                EXPECT_TRUE(!saw_v2, "V2 QR appears only once");
                EXPECT_EQ(pts_len, 8, "multi-QR V2 has 8 floats");
                const float tlx = v2_ox + (qz + 3.5f) * ms;
                const float tly = v2_oy + (qz + 3.5f) * ms;
                const float apx = v2_ox + (qz + 18.5f) * ms;
                const float apy = v2_oy + (qz + 18.5f) * ms;
                EXPECT_TRUE(point_near(pts[2], pts[3], tlx, tly, tol), "multi-QR V2 topLeft matches placement");
                EXPECT_TRUE(point_near(pts[6], pts[7], apx, apy, tol), "multi-QR V2 alignment matches placement");
                saw_v2 = true;
            } else {
                EXPECT_TRUE(false, "unexpected decoded QR text in multi-QR canvas");
            }
        }
        EXPECT_TRUE(saw_v1 && saw_v2, "both V1 and V2 QR codes decoded");
        EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release multi-QR result");
    }

    // 4. Large crop (> 640px, exercises scale=0.5 downscale path)
    {
        const int ms = 26;
        const int qz = 4;
        const int size = (21 + 2 * qz) * ms;  // 754x754
        std::vector<unsigned char> buf(static_cast<size_t>(size) * static_cast<size_t>(size), 0xFF);
        render_qr_onto_canvas(buf, size, size, size, ZZT_QRCODE_PIXEL_GRAY, kQrV1Hello, 21, 0, 0, ms, qz);

        zzt_qrcode_result_h result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, buf.data(), ZZT_QRCODE_PIXEL_GRAY, size, size, 0, &result),
                  ZZT_QRCODE_OK, "decode large QR (>640px)");
        int count = 0;
        EXPECT_EQ(zzt_qrcode_get_result_size(result, &count), ZZT_QRCODE_OK, "large QR count");
        EXPECT_EQ(count, 1, "large QR count == 1");
        int text_len = 0;
        EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, nullptr, &text_len), ZZT_QRCODE_OK, "large QR text len");
        std::vector<char> text(static_cast<size_t>(text_len), 0);
        EXPECT_EQ(zzt_qrcode_get_result_text(result, 0, text.data(), &text_len), ZZT_QRCODE_OK, "large QR text");
        EXPECT_TRUE(std::strcmp(text.data(), "HELLO") == 0, "large QR text == HELLO");
        EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release large QR result");
    }

    // 5. Uneven illumination gradient QR, textured non-QR fallback, and extreme aspect ratio
    {
        const int ms = 8;
        const int qz = 4;
        const int size = (21 + 2 * qz) * ms;
        std::vector<unsigned char> grad_buf(static_cast<size_t>(size) * static_cast<size_t>(size), 0xFF);
        render_qr_onto_canvas(grad_buf, size, size, size, ZZT_QRCODE_PIXEL_GRAY,
                              kQrV1Hello, 21, 0, 0, ms, qz, false, true);

        zzt_qrcode_result_h grad_result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, grad_buf.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                      size, size, 0, &grad_result),
                  ZZT_QRCODE_OK, "decode gradient QR");
        int count = 0;
        EXPECT_EQ(zzt_qrcode_get_result_size(grad_result, &count), ZZT_QRCODE_OK, "gradient QR count");
        EXPECT_EQ(count, 1, "gradient QR count == 1");
        int text_len = 0;
        EXPECT_EQ(zzt_qrcode_get_result_text(grad_result, 0, nullptr, &text_len), ZZT_QRCODE_OK, "gradient QR text len");
        std::vector<char> text(static_cast<size_t>(text_len), 0);
        EXPECT_EQ(zzt_qrcode_get_result_text(grad_result, 0, text.data(), &text_len), ZZT_QRCODE_OK, "gradient QR text");
        EXPECT_TRUE(std::strcmp(text.data(), "HELLO") == 0, "gradient QR text == HELLO");
        EXPECT_EQ(zzt_qrcode_release_result(grad_result), ZZT_QRCODE_OK, "release gradient QR result");

        // Non-QR textured 320x240 image
        std::vector<unsigned char> non_qr(320 * 240);
        for (int y = 0; y < 240; ++y) {
            for (int x = 0; x < 320; ++x) {
                non_qr[static_cast<size_t>(y) * 320 + static_cast<size_t>(x)] =
                    static_cast<unsigned char>((((x / 12) + (y / 12)) % 2) ? 200 : 60);
            }
        }
        zzt_qrcode_result_h non_qr_result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, non_qr.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                      320, 240, 0, &non_qr_result),
                  ZZT_QRCODE_OK, "decode textured non-QR image");
        count = -1;
        EXPECT_EQ(zzt_qrcode_get_result_size(non_qr_result, &count), ZZT_QRCODE_OK, "non-QR result count");
        EXPECT_EQ(count, 0, "non-QR result count == 0");
        EXPECT_EQ(zzt_qrcode_release_result(non_qr_result), ZZT_QRCODE_OK, "release non-QR result");

        // Extreme aspect ratio 4096x24
        std::vector<unsigned char> extreme(4096 * 24, 0xCC);
        zzt_qrcode_result_h extreme_result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, extreme.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                      4096, 24, 0, &extreme_result),
                  ZZT_QRCODE_OK, "decode extreme 4096x24 image");
        count = -1;
        EXPECT_EQ(zzt_qrcode_get_result_size(extreme_result, &count), ZZT_QRCODE_OK, "extreme aspect count");
        EXPECT_EQ(count, 0, "extreme aspect count == 0");
        EXPECT_EQ(zzt_qrcode_release_result(extreme_result), ZZT_QRCODE_OK, "release extreme aspect result");
    }

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release variant QR decode detector");
    return 0;
}


struct QrProbe {
    int count = -1;
    std::vector<std::string> texts;
    std::vector<std::vector<float>> points;
};

int probe_qr_result(zzt_qrcode_result_h result, QrProbe &probe) {
    if (result == nullptr) return 1;
    if (zzt_qrcode_get_result_size(result, &probe.count) != ZZT_QRCODE_OK) return 1;
    for (int index = 0; index < probe.count; ++index) {
        int text_len = 0;
        if (zzt_qrcode_get_result_text(result, index, nullptr, &text_len) != ZZT_QRCODE_OK || text_len <= 0) return 1;
        std::string text(static_cast<size_t>(text_len), '\0');
        if (zzt_qrcode_get_result_text(result, index, text.data(), &text_len) != ZZT_QRCODE_OK) return 1;
        while (!text.empty() && text.back() == '\0') text.pop_back();
        int points_len = 0;
        if (zzt_qrcode_get_result_points(result, index, nullptr, &points_len) != ZZT_QRCODE_OK || points_len <= 0) return 1;
        std::vector<float> points(static_cast<size_t>(points_len), -1.0f);
        if (zzt_qrcode_get_result_points(result, index, points.data(), &points_len) != ZZT_QRCODE_OK) return 1;
        probe.texts.push_back(std::move(text));
        probe.points.push_back(std::move(points));
    }
    return 0;
}

int verify_decoded_qr(zzt_qrcode_result_h result, const char *expected_text,
                      const std::vector<float> *expected_points, const char *label,
                      bool require_top_down_y = false) {
    QrProbe probe;
    if (probe_qr_result(result, probe) != 0) {
        std::cerr << "FAIL: " << label << " result probe\n";
        return 1;
    }
    if (probe.count != 1) {
        std::cerr << "FAIL: " << label << " count " << probe.count << "\n";
        return 1;
    }
    if (probe.texts[0] != expected_text) {
        std::cerr << "FAIL: " << label << " text '" << probe.texts[0] << "'\n";
        return 1;
    }
    if (expected_points != nullptr) {
        if (probe.points[0].size() != expected_points->size()) {
            std::cerr << "FAIL: " << label << " point count " << probe.points[0].size() << "\n";
            return 1;
        }
        for (size_t index = 0; index + 1 < probe.points[0].size(); index += 2) {
            if (!point_near(probe.points[0][index], probe.points[0][index + 1],
                            (*expected_points)[index], (*expected_points)[index + 1], 2.0f)) {
                std::cerr << "FAIL: " << label << " point[" << index / 2 << "] mismatch\n";
                return 1;
            }
            if (require_top_down_y && probe.points[0][index + 1] >= 140.0f) {
                std::cerr << "FAIL: " << label << " point y is not top-down normalized\n";
                return 1;
            }
        }
    }
    return 0;
}

size_t os_page_size() {
#ifdef _WIN32
    SYSTEM_INFO info;
    GetSystemInfo(&info);
    return info.dwPageSize;
#else
    const long size = sysconf(_SC_PAGESIZE);
    return size > 0 ? static_cast<size_t>(size) : 4096;
#endif
}

// Maps `source` as a read-only OS page whose last pixel is flush against a
// PROT_NONE guard page, so any stray write or over-read faults immediately.
struct GuardedReadOnlyCanvas {
    unsigned char *data = nullptr;
    size_t bytes = 0;
    size_t read_only = 0;
    void *mapping = nullptr;
    size_t mapped = 0;

    GuardedReadOnlyCanvas() = default;
    GuardedReadOnlyCanvas(const GuardedReadOnlyCanvas &) = delete;
    GuardedReadOnlyCanvas &operator=(const GuardedReadOnlyCanvas &) = delete;
    ~GuardedReadOnlyCanvas() { release(); }

    bool create(const std::vector<unsigned char> &source) {
        bytes = source.size();
        const size_t page = os_page_size();
        read_only = ((bytes + page - 1) / page) * page;
        mapped = read_only + page;
#ifdef _WIN32
        mapping = VirtualAlloc(nullptr, mapped, MEM_RESERVE | MEM_COMMIT, PAGE_READWRITE);
        if (mapping == nullptr) return false;
#else
        mapping = mmap(nullptr, mapped, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (mapping == MAP_FAILED) {
            mapping = nullptr;
            return false;
        }
#endif
        data = static_cast<unsigned char *>(mapping) + (read_only - bytes);
        std::memcpy(data, source.data(), bytes);
#ifdef _WIN32
        DWORD old = 0;
        if (!VirtualProtect(mapping, read_only, PAGE_READONLY, &old)) return false;
        return VirtualProtect(static_cast<unsigned char *>(mapping) + read_only, page, PAGE_NOACCESS, &old) != 0;
#else
        if (mprotect(mapping, read_only, PROT_READ) != 0) return false;
        return mprotect(static_cast<unsigned char *>(mapping) + read_only, page, PROT_NONE) == 0;
#endif
    }

    void release() {
        if (mapping == nullptr) return;
#ifdef _WIN32
        VirtualFree(mapping, 0, MEM_RELEASE);
#else
        munmap(mapping, mapped);
#endif
        mapping = nullptr;
        data = nullptr;
    }
};

struct ReentrantDecodeJob {
    zzt_qrcode_detector_h detector = nullptr;
    const unsigned char *pixels = nullptr;
    zzt_qrcode_pixel_format_t format = ZZT_QRCODE_PIXEL_GRAY;
    int width = 0;
    int height = 0;
    int stride = 0;
    const zzt_qrcode_region_t *region = nullptr;
    std::atomic<int> invocations{0};
    zzt_qrcode_error_t inner_error = ZZT_QRCODE_ERROR_INTERNAL;
    int inner_count = -1;
    bool inner_text_ok = false;
};

void ZZT_QRCODE_CALLBACK reentrant_decode_log(const zzt_qrcode_log_event_t *event, void *user_data) {
    if (event == nullptr || user_data == nullptr) return;
    ReentrantDecodeJob *job = static_cast<ReentrantDecodeJob *>(user_data);
    if (job->invocations.fetch_add(1) != 0) return;
    zzt_qrcode_result_h inner = nullptr;
    job->inner_error = job->region ? zzt_qrcode_detect_and_decode_pixels_roi(
            job->detector, job->pixels, job->format, job->width, job->height, job->stride,
            ZZT_QRCODE_ROW_ORDER_BOTTOM_UP, job->region, &inner) : zzt_qrcode_detect_and_decode_pixels_ex(
            job->detector, job->pixels, job->format, job->width, job->height, job->stride,
            ZZT_QRCODE_ROW_ORDER_BOTTOM_UP, &inner);
    QrProbe probe;
    if (job->inner_error == ZZT_QRCODE_OK && probe_qr_result(inner, probe) == 0) {
        job->inner_count = probe.count;
        job->inner_text_ok = probe.count == 1 && probe.texts[0] == "ZZT-QRCODE-V2-TEST-001";
    }
    if (inner != nullptr) zzt_qrcode_release_result(inner);
}

int test_gray8_zero_copy_and_immutability() {
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create zero-copy gray detector");

    constexpr int kWidth = 320;
    constexpr int kHeight = 240;
    constexpr int kModule = 5;
    constexpr int kQuiet = 4;
    constexpr int kOffsetX = 24;
    constexpr int kOffsetY = 20;

    std::vector<unsigned char> packed(static_cast<size_t>(kWidth) * kHeight, 0xFF);
    render_qr_onto_canvas(packed, kWidth, kHeight, kWidth, ZZT_QRCODE_PIXEL_GRAY, kQrV1Hello, 21,
                          kOffsetX, kOffsetY, kModule, kQuiet);

    GuardedReadOnlyCanvas read_only;
    EXPECT_TRUE(read_only.create(packed), "map packed gray canvas as read-only with guard page");

    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, read_only.data, ZZT_QRCODE_PIXEL_GRAY,
                                                  kWidth, kHeight, 0, &result),
              ZZT_QRCODE_OK, "decode packed read-only gray via zero-copy fast path");
    QrProbe reference;
    EXPECT_EQ(probe_qr_result(result, reference), 0, "probe packed read-only result");
    EXPECT_EQ(reference.count, 1, "packed read-only count == 1");
    EXPECT_TRUE(reference.texts[0] == "HELLO", "packed read-only text == HELLO");
    EXPECT_EQ(reference.points[0].size(), static_cast<size_t>(6), "packed read-only has 3 points");
    {
        const float near_c = (static_cast<float>(kQuiet) + 3.5f) * static_cast<float>(kModule);
        const float far_c = (static_cast<float>(kQuiet) + 17.5f) * static_cast<float>(kModule);
        const float tolerance = 1.5f * static_cast<float>(kModule);
        EXPECT_TRUE(point_near(reference.points[0][0], reference.points[0][1],
                               static_cast<float>(kOffsetX) + near_c, static_cast<float>(kOffsetY) + far_c, tolerance),
                    "read-only V1 point[0] is bottomLeft");
        EXPECT_TRUE(point_near(reference.points[0][2], reference.points[0][3],
                               static_cast<float>(kOffsetX) + near_c, static_cast<float>(kOffsetY) + near_c, tolerance),
                    "read-only V1 point[1] is topLeft");
        EXPECT_TRUE(point_near(reference.points[0][4], reference.points[0][5],
                               static_cast<float>(kOffsetX) + far_c, static_cast<float>(kOffsetY) + near_c, tolerance),
                    "read-only V1 point[2] is topRight");
    }
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release packed read-only result");

    result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_ex(detector, read_only.data, ZZT_QRCODE_PIXEL_GRAY,
                                                     kWidth, kHeight, kWidth, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, &result),
              ZZT_QRCODE_OK, "decode packed read-only gray with explicit stride");
    EXPECT_EQ(verify_decoded_qr(result, "HELLO", &reference.points[0], "explicit packed read-only"), 0,
              "explicit stride read-only match");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release explicit packed read-only result");

    // Strided gray: the final active row ends exactly at the buffer end, with
    // the guard page immediately behind it (no trailing padding allowed).
    const int strided_stride = kWidth + 64;
    std::vector<unsigned char> strided(static_cast<size_t>(strided_stride) * (kHeight - 1) + kWidth, 0xFF);
    render_qr_onto_canvas(strided, kWidth, kHeight, strided_stride, ZZT_QRCODE_PIXEL_GRAY, kQrV1Hello, 21,
                          kOffsetX, kOffsetY, kModule, kQuiet);
    const std::vector<unsigned char> strided_before = strided;

    GuardedReadOnlyCanvas guarded_strided;
    EXPECT_TRUE(guarded_strided.create(strided), "map strided gray canvas as read-only with guard page");
    result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_ex(detector, guarded_strided.data, ZZT_QRCODE_PIXEL_GRAY,
                                                     kWidth, kHeight, strided_stride,
                                                     ZZT_QRCODE_ROW_ORDER_TOP_DOWN, &result),
              ZZT_QRCODE_OK, "decode guarded strided gray without last-row padding");
    EXPECT_EQ(verify_decoded_qr(result, "HELLO", &reference.points[0], "guarded strided"), 0,
              "guarded strided decode match");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release guarded strided result");

    result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, strided.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                  kWidth, kHeight, strided_stride, &result),
              ZZT_QRCODE_OK, "decode strided gray in writable memory");
    EXPECT_EQ(verify_decoded_qr(result, "HELLO", &reference.points[0], "strided writable"), 0,
              "strided writable decode match");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release strided writable result");
    EXPECT_TRUE(std::memcmp(strided.data(), strided_before.data(), strided.size()) == 0,
                "strided gray input unchanged by decode");

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release zero-copy gray detector");
    return 0;
}

int test_pixels_ex_row_order_and_reentrancy() {
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create row-order detector");

    constexpr int kWidth = 320;
    constexpr int kHeight = 240;
    constexpr int kModule = 5;
    constexpr int kQuiet = 4;
    constexpr int kOffsetX = 24;
    constexpr int kOffsetY = 20;

    std::vector<unsigned char> top_down(static_cast<size_t>(kWidth) * kHeight, 0xFF);
    render_qr_onto_canvas(top_down, kWidth, kHeight, kWidth, ZZT_QRCODE_PIXEL_GRAY, kQrV1Hello, 21,
                          kOffsetX, kOffsetY, kModule, kQuiet);
    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_ex(detector, top_down.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                     kWidth, kHeight, 0, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, &result),
              ZZT_QRCODE_OK, "decode top-down reference QR");
    QrProbe reference;
    EXPECT_EQ(probe_qr_result(result, reference), 0, "probe top-down reference");
    EXPECT_EQ(reference.count, 1, "top-down reference count == 1");
    EXPECT_TRUE(reference.texts[0] == "HELLO", "top-down reference text == HELLO");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release top-down reference");

    struct Layout {
        zzt_qrcode_pixel_format_t format;
        int padding;
    };
    const Layout layouts[] = {
            {ZZT_QRCODE_PIXEL_GRAY, 0}, {ZZT_QRCODE_PIXEL_RGB, 0}, {ZZT_QRCODE_PIXEL_BGR, 0},
            {ZZT_QRCODE_PIXEL_RGBA, 0}, {ZZT_QRCODE_PIXEL_BGRA, 0}, {ZZT_QRCODE_PIXEL_ARGB, 0},
            {ZZT_QRCODE_PIXEL_ABGR, 0}, {ZZT_QRCODE_PIXEL_GRAY, 32}, {ZZT_QRCODE_PIXEL_RGBA, 24},
    };
    for (const Layout &layout : layouts) {
        const int bpp = bytes_per_pixel(layout.format);
        const int row_bytes = kWidth * bpp + layout.padding;
        std::vector<unsigned char> buffer(static_cast<size_t>(row_bytes) * (kHeight - 1) +
                                          static_cast<size_t>(kWidth) * bpp, 0xFF);
        render_qr_onto_canvas(buffer, kWidth, kHeight, row_bytes, layout.format, kQrV1Hello, 21,
                              kOffsetX, kOffsetY, kModule, kQuiet, false, false, true);
        const std::vector<unsigned char> before = buffer;

        result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_ex(detector, buffer.data(), layout.format,
                                                         kWidth, kHeight, row_bytes,
                                                         ZZT_QRCODE_ROW_ORDER_BOTTOM_UP, &result),
                  ZZT_QRCODE_OK, "decode bottom-up QR for every pixel format");
        EXPECT_EQ(verify_decoded_qr(result, "HELLO", &reference.points[0], "bottom-up layout", true), 0,
                  "bottom-up layout decode and top-down normalization match");
        EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release bottom-up layout result");
        EXPECT_TRUE(std::memcmp(buffer.data(), before.data(), buffer.size()) == 0,
                    "bottom-up input unchanged by decode");
    }

    zzt_qrcode_result_h invalid = reinterpret_cast<zzt_qrcode_result_h>(1);
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_ex(detector, top_down.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                     kWidth, kHeight, 0,
                                                     static_cast<zzt_qrcode_row_order_t>(-1), &invalid),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "reject row_order -1");
    EXPECT_TRUE(invalid == nullptr, "invalid row_order -1 clears out_result");
    invalid = reinterpret_cast<zzt_qrcode_result_h>(1);
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_ex(detector, top_down.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                     kWidth, kHeight, 0,
                                                     static_cast<zzt_qrcode_row_order_t>(2), &invalid),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "reject row_order 2");
    EXPECT_TRUE(invalid == nullptr, "invalid row_order 2 clears out_result");
    invalid = reinterpret_cast<zzt_qrcode_result_h>(1);
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_ex(detector, top_down.data(), ZZT_QRCODE_PIXEL_GRAY,
                                                     kWidth, kHeight, -1,
                                                     ZZT_QRCODE_ROW_ORDER_TOP_DOWN, &invalid),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "reject negative stride");
    EXPECT_TRUE(invalid == nullptr, "negative stride clears out_result");

    // Reentrant decode from a VERBOSE log callback on the same thread: the
    // outer BGRA conversion owns the scratch buffer, so the nested RGBA decode
    // must fall back safely and both results must stay correct.
    std::vector<unsigned char> inner_canvas(static_cast<size_t>(kWidth) * kHeight * 4, 0xFF);
    render_qr_onto_canvas(inner_canvas, kWidth, kHeight, kWidth * 4, ZZT_QRCODE_PIXEL_RGBA, kQrV2Test, 25,
                          30, 15, kModule, kQuiet, false, false, true);
    const int outer_stride = kWidth * 4 + 24;
    std::vector<unsigned char> outer(static_cast<size_t>(outer_stride) * (kHeight - 1) +
                                     static_cast<size_t>(kWidth) * 4, 0xFF);
    render_qr_onto_canvas(outer, kWidth, kHeight, outer_stride, ZZT_QRCODE_PIXEL_BGRA, kQrV1Hello, 21,
                          kOffsetX, kOffsetY, kModule, kQuiet, false, false, true);

    ReentrantDecodeJob job;
    job.detector = detector;
    job.pixels = inner_canvas.data();
    job.format = ZZT_QRCODE_PIXEL_RGBA;
    job.width = kWidth;
    job.height = kHeight;
    job.stride = 0;
    zzt_qrcode_log_sink_options_t sink = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
    sink.callback = reentrant_decode_log;
    sink.user_data = &job;
    sink.min_level = ZZT_QRCODE_LOG_LEVEL_VERBOSE;
    zzt_qrcode_log_sink_id_t sink_id = 0;
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink, &sink_id), ZZT_QRCODE_OK, "add reentrant decode sink");

    result = nullptr;
    const zzt_qrcode_error_t outer_error =
            zzt_qrcode_detect_and_decode_pixels_ex(detector, outer.data(), ZZT_QRCODE_PIXEL_BGRA,
                                                   kWidth, kHeight, outer_stride,
                                                   ZZT_QRCODE_ROW_ORDER_BOTTOM_UP, &result);
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(sink_id), ZZT_QRCODE_OK, "remove reentrant decode sink");
    EXPECT_EQ(outer_error, ZZT_QRCODE_OK, "outer reentrant decode succeeds");
    EXPECT_EQ(verify_decoded_qr(result, "HELLO", &reference.points[0], "outer reentrant", true), 0,
              "outer reentrant decode matches reference");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release outer reentrant result");
    EXPECT_TRUE(job.invocations.load() >= 1, "log sink observed outer decode events");
    EXPECT_EQ(job.inner_error, ZZT_QRCODE_OK, "nested decode from log callback succeeds");
    EXPECT_EQ(job.inner_count, 1, "nested decode count == 1");
    EXPECT_TRUE(job.inner_text_ok, "nested decode text matches V2 payload");

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release row-order detector");
    return 0;
}

struct RoiTarget {
    int x, y;
    bool v2;
    zzt_qrcode_region_t region;
};

struct RoiCanvas {
    int width, height, module;
    std::vector<RoiTarget> targets;

    std::vector<unsigned char> render(zzt_qrcode_pixel_format_t format, int padding,
                                      zzt_qrcode_row_order_t order) const {
        const int step = width * bytes_per_pixel(format) + padding;
        std::vector<unsigned char> pixels(size_t(step) * height - padding, 255);
        for (const auto &t : targets)
            render_qr_onto_canvas(pixels, width, height, step, format, t.v2 ? kQrV2Test : kQrV1Hello,
                                  t.v2 ? 25 : 21, t.x, t.y, module, 4, false, false,
                                  order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP);
        return pixels;
    }
};

// Match by location as well as text: opposite corners have identical payloads.
int verify_roi_targets(const QrProbe &probe, const RoiCanvas &canvas,
                       const std::vector<size_t> &indices, const QrProbe *reference) {
    EXPECT_EQ(probe.count, int(indices.size()), "ROI decoded count");
    for (size_t index : indices) {
        const auto &target = canvas.targets[index];
        auto locate = [&](const QrProbe &result) -> const std::vector<float> * {
            const float center = 7.5f * canvas.module; // quiet zone + top-left finder center
            for (int i = 0; i < result.count; ++i) {
                const auto &p = result.points[i];
                if (p.size() == (target.v2 ? 8u : 6u) &&
                    result.texts[i] == (target.v2 ? "ZZT-QRCODE-V2-TEST-001" : "HELLO") &&
                    point_near(p[2], p[3], target.x + center, target.y + center, 2.0f)) return &p;
            }
            return nullptr;
        };
        const auto *actual = locate(probe);
        EXPECT_TRUE(actual, "ROI text, point count and top-left finder match placement");
        if (!reference) continue;
        const auto *expected = locate(*reference);
        EXPECT_TRUE(expected, "full-frame QR reference found");
        for (size_t i = 0; i < actual->size(); i += 2) {
            EXPECT_TRUE(point_near((*actual)[i], (*actual)[i + 1], (*expected)[i], (*expected)[i + 1], 2.0f),
                        "translated ROI point matches full-frame point");
            if (canvas.targets.size() == 2)
                EXPECT_TRUE(target.v2 ? (*actual)[i + 1] > 260 : (*actual)[i + 1] < 210,
                            "asymmetric ROI normalized to top-down coordinates");
        }
    }
    return 0;
}

int test_pixel_roi_evaluation() {
    constexpr auto gray = ZZT_QRCODE_PIXEL_GRAY, rgba = ZZT_QRCODE_PIXEL_RGBA;
    constexpr auto top = ZZT_QRCODE_ROW_ORDER_TOP_DOWN, bottom = ZZT_QRCODE_ROW_ORDER_BOTTOM_UP;
    auto detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector, "create ROI evaluation detector");

    const RoiCanvas single{320, 240, 5, {{36, 28, false, {0, 0, 320, 240}}}};
    const RoiCanvas pair{640, 480, 5, {{45, 35, false, {25, 15, 195, 190}},
                                      {410, 275, true, {380, 250, 225, 215}}}};
    const RoiCanvas corners{400, 360, 4, {{12, 12, false, {0, 0, 160, 160}},
                                         {256, 12, true, {236, 0, 164, 164}},
                                         {12, 216, true, {0, 196, 164, 164}},
                                         {272, 232, false, {240, 200, 160, 160}}}};

    enum class Coverage { Full, Asymmetric, Guarded };
    auto exercise = [&](const RoiCanvas &canvas, Coverage coverage) {
        const auto packed = canvas.render(gray, 0, top);
        zzt_qrcode_result_h result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, packed.data(), gray, canvas.width, canvas.height,
                                                      0, &result), ZZT_QRCODE_OK, "decode full canvas");
        QrProbe reference;
        EXPECT_EQ(probe_qr_result(result, reference), 0, "read full-frame reference");
        EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release full-frame reference");
        std::vector<size_t> indices;
        for (size_t i = 0; i < canvas.targets.size(); ++i) indices.push_back(i);
        EXPECT_EQ(verify_roi_targets(reference, canvas, indices, nullptr), 0, "full canvas placements");

        auto layout = [&](zzt_qrcode_pixel_format_t format, int padding, zzt_qrcode_row_order_t order) {
            const int stride = padding ? canvas.width * bytes_per_pixel(format) + padding : 0;
            const auto padded = padding ? canvas.render(format, padding, order) : std::vector<unsigned char>{};
            const auto &pixels = padding ? padded : packed;
            GuardedReadOnlyCanvas guard;
            if (coverage == Coverage::Guarded) EXPECT_TRUE(guard.create(pixels), "guard exact last row of ROI canvas");
            const auto *data = guard.data ? guard.data : pixels.data();
            const auto before = guard.data ? std::vector<unsigned char>{} : pixels;
            auto check_view = [&](zzt_qrcode_region_t region, const std::vector<size_t> &targets) {
                zzt_qrcode_result_h view = nullptr;
                EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_roi(detector, data, format, canvas.width, canvas.height,
                                                          stride, order, &region, &view),
                          ZZT_QRCODE_OK, "decode ROI");
                QrProbe probe;
                EXPECT_EQ(probe_qr_result(view, probe), 0, "read ROI result");
                for (int i = 0; i < probe.count; ++i) {
                    float again[8];
                    int n = 8;
                    EXPECT_EQ(zzt_qrcode_get_result_points(view, i, again, &n), ZZT_QRCODE_OK, "reread points");
                    EXPECT_EQ(n, int(probe.points[i].size()), "stable point count");
                    EXPECT_TRUE(!std::memcmp(again, probe.points[i].data(), n * sizeof(float)), "stable coordinates");
                }
                EXPECT_EQ(zzt_qrcode_release_result(view), ZZT_QRCODE_OK, "release ROI result");
                return verify_roi_targets(probe, canvas, targets, &reference);
            };
            for (auto index : indices)
                EXPECT_EQ(check_view(canvas.targets[index].region, {index}), 0, "isolate QR in ROI");
            if (coverage == Coverage::Asymmetric && !stride) {
                EXPECT_EQ(check_view({230, 30, 130, 180}, {}), 0, "empty ROI");
                EXPECT_EQ(check_view({45, 35, 20, 20}, {}), 0, "20px ROI");
                EXPECT_EQ(check_view({45, 35, 12, 100}, {}), 0, "narrow ROI");
            }
            if (coverage == Coverage::Guarded && !stride)
                EXPECT_EQ(check_view({0, 196, 400, 164}, {2, 3}), 0, "packed full-width band ends at guard page");
            if (!guard.data)
                EXPECT_TRUE(std::memcmp(pixels.data(), before.data(), pixels.size()) == 0, "ROI input unchanged");
            return 0;
        };

        EXPECT_EQ(layout(gray, 0, top), 0, "packed top-down ROI");
        for (auto order : {top, bottom}) {
            if (coverage == Coverage::Asymmetric) {
                for (auto format : {gray, ZZT_QRCODE_PIXEL_RGB, ZZT_QRCODE_PIXEL_BGR, rgba,
                                    ZZT_QRCODE_PIXEL_BGRA, ZZT_QRCODE_PIXEL_ARGB, ZZT_QRCODE_PIXEL_ABGR})
                    EXPECT_EQ(layout(format, 37, order), 0, "padded asymmetric ROI");
            } else if (coverage == Coverage::Guarded) {
                for (auto format : {gray, rgba})
                    EXPECT_EQ(layout(format, 24, order), 0, "guarded corner ROIs");
            }
        }
        return 0;
    };
    EXPECT_EQ(exercise(single, Coverage::Full), 0, "full ROI equivalent to legacy API");
    EXPECT_EQ(exercise(pair, Coverage::Asymmetric), 0, "asymmetric mixed-version ROI");
    EXPECT_EQ(exercise(corners, Coverage::Guarded), 0, "read-only edge ROIs");

    for (auto order : {top, bottom}) {
        const auto pixels = single.render(gray, 7, order);
        zzt_qrcode_result_h a = nullptr, b = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_ex(detector, pixels.data(), gray, single.width, single.height,
                                                         single.width + 7, order, &a), ZZT_QRCODE_OK, "pixels_ex");
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_roi(detector, pixels.data(), gray, single.width, single.height,
                                                          single.width + 7, order, nullptr, &b), ZZT_QRCODE_OK, "null region");
        QrProbe full, implicit;
        EXPECT_EQ(probe_qr_result(a, full), 0, "read pixels_ex");
        EXPECT_EQ(probe_qr_result(b, implicit), 0, "read null region");
        EXPECT_TRUE(full.count == 1 && full.texts == implicit.texts && full.points == implicit.points,
                    "null region matches pixels_ex");
        zzt_qrcode_release_result(a);
        zzt_qrcode_release_result(b);
    }

    const auto shared = pair.render(gray, 0, bottom);
    auto decode = [&](size_t index) {
        zzt_qrcode_result_h result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_roi(detector, shared.data(), gray, pair.width, pair.height,
                                                          0, bottom, &pair.targets[index].region, &result),
                  ZZT_QRCODE_OK, "decode independent region");
        QrProbe probe;
        EXPECT_EQ(probe_qr_result(result, probe), 0, "read independent result");
        zzt_qrcode_release_result(result);
        return verify_roi_targets(probe, pair, {index}, nullptr);
    };
    int other = -1;
    std::thread worker([&] { other = decode(1); });
    const int first = decode(0);
    worker.join();
    EXPECT_TRUE(!first && !other, "concurrent region isolation");

    ReentrantDecodeJob job;
    job.detector = detector;
    job.pixels = shared.data();
    job.width = pair.width;
    job.height = pair.height;
    job.region = &pair.targets[1].region;
    Capture logs;
    auto sink = options(&logs, ZZT_QRCODE_LOG_LEVEL_VERBOSE);
    zzt_qrcode_log_sink_id_t id = 0;
    sink.callback = reentrant_decode_log;
    sink.user_data = &job;
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink, &id), ZZT_QRCODE_OK, "add ROI reentry");
    const int outer = decode(0);
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(id), ZZT_QRCODE_OK, "remove ROI reentry");
    EXPECT_TRUE(!outer && job.inner_text_ok, "nested V2 did not overwrite outer V1");

    sink = options(&logs, ZZT_QRCODE_LOG_LEVEL_VERBOSE);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink, &id), ZZT_QRCODE_OK, "capture ROI logs");
    EXPECT_EQ(decode(1), 0, "logged region");
    const zzt_qrcode_region_t empty{};
    auto bad = reinterpret_cast<zzt_qrcode_result_h>(1);
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_roi(detector, shared.data(), gray, pair.width, pair.height,
                                                      0, bottom, &empty, &bad), ZZT_QRCODE_ERROR_INVALID_ARGUMENT,
              "logged invalid region");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(id), ZZT_QRCODE_OK, "remove ROI log capture");
    const char *op = "zzt_qrcode_detect_and_decode_pixels_roi";
    const auto events = snapshot(logs);
    EXPECT_EQ(count_events(events, ZZT_QRCODE_LOG_LEVEL_DEBUG, op), 1u, "one ROI completion");
    EXPECT_EQ(count_events(events, ZZT_QRCODE_LOG_LEVEL_WARN, op), 1u, "one ROI warning");
    EXPECT_TRUE(count_events(events, ZZT_QRCODE_LOG_LEVEL_VERBOSE, op) && saw(logs, "pixel conversion/prep duration:") &&
                saw(logs, "roi=(380,250,225,215)"), "ROI preparation timing and bounds");
    for (const auto *area : {&empty, &pair.targets[0].region}) {
        bad = reinterpret_cast<zzt_qrcode_result_h>(1);
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_roi(nullptr, shared.data(), gray, pair.width, pair.height,
                                                          0, bottom, area, &bad),
                  area == &empty ? ZZT_QRCODE_ERROR_INVALID_ARGUMENT : ZZT_QRCODE_ERROR_INVALID_HANDLE,
                  "validate region before handle");
        EXPECT_TRUE(!bad, "clear output on rejected call");
    }

    const unsigned char pixel = 0;
    auto invalid = [&](zzt_qrcode_region_t region, const unsigned char *data, zzt_qrcode_pixel_format_t format,
                       zzt_qrcode_row_order_t order, int stride, int width = 320) {
        auto result = reinterpret_cast<zzt_qrcode_result_h>(1);
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_roi(detector, data, format, width, 240, stride, order, &region, &result),
                  ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "invalid ROI or pixel layout");
        EXPECT_TRUE(!result, "invalid ROI clears output");
        return 0;
    };
    const zzt_qrcode_region_t invalid_regions[] = {
        {-1, 0, 1, 1}, {0, -1, 1, 1}, {0, 0, 0, 1}, {0, 0, 1, 0}, {0, 0, -1, 1}, {0, 0, 1, -1},
        {1, 0, 320, 1}, {0, 1, 1, 240}, {320, 0, 1, 1}, {0, 240, 1, 1},
        {INT_MAX, 0, 1, 1}, {1, 0, INT_MAX, 1}, {0, INT_MAX, 1, 1}, {0, 1, 1, INT_MAX},
        {INT_MAX / 2 + 10, 0, INT_MAX / 2 + 10, 10}
    };
    for (auto region : invalid_regions)
        EXPECT_EQ(invalid(region, &pixel, gray, top, 0), 0, "reject invalid region");
    const zzt_qrcode_region_t unit{0, 0, 1, 1};
    EXPECT_EQ(invalid(unit, nullptr, gray, top, 0), 0, "null input");
    EXPECT_EQ(invalid(unit, &pixel, static_cast<zzt_qrcode_pixel_format_t>(99), top, 0), 0, "unknown format");
    EXPECT_EQ(invalid(unit, &pixel, gray, static_cast<zzt_qrcode_row_order_t>(2), 0), 0, "unknown row order");
    EXPECT_EQ(invalid(unit, &pixel, gray, top, -1), 0, "negative stride");
    EXPECT_EQ(invalid(unit, &pixel, rgba, top, 1279), 0, "stride shorter than parent row");
#if SIZE_MAX == UINT32_MAX
    EXPECT_EQ(invalid(unit, &pixel, rgba, top, 0, INT_MAX), 0, "parent pitch exceeds size_t");
    EXPECT_EQ(invalid(unit, &pixel, gray, top, INT_MAX), 0, "parent span exceeds size_t");
#endif
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels_roi(detector, &pixel, gray, 1, 1, 0, top, &unit, nullptr),
              ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "null ROI output");
    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release ROI evaluation detector");
    return 0;
}

int test_remove_updates_snapshot() {
    Capture verbose, warn;
    zzt_qrcode_log_sink_id_t verbose_id = 0, warn_id = 0;
    auto verbose_options = options(&verbose, ZZT_QRCODE_LOG_LEVEL_VERBOSE, true);
    auto warn_options = options(&warn, ZZT_QRCODE_LOG_LEVEL_WARN);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&verbose_options, &verbose_id), ZZT_QRCODE_OK, "add VERBOSE runtime sink");
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&warn_options, &warn_id), ZZT_QRCODE_OK, "add WARN runtime sink");

    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(verbose_id), ZZT_QRCODE_OK, "remove VERBOSE runtime sink");
    EXPECT_EQ(verbose.destroys, 1, "removed VERBOSE runtime sink destroyed once");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(verbose_id), ZZT_QRCODE_ERROR_INVALID_HANDLE,
              "removing already removed runtime sink returns INVALID_HANDLE");

    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    EXPECT_TRUE(detector != nullptr, "create detector after VERBOSE removal");
    clear(verbose); clear(warn);
    const unsigned char pixels[100] = {};
    zzt_qrcode_result_h result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, pixels, ZZT_QRCODE_PIXEL_GRAY, 10, 10, 10, &result),
              ZZT_QRCODE_OK, "valid decode after VERBOSE removal");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release valid decode result");
    EXPECT_TRUE(snapshot(verbose).empty(), "removed VERBOSE sink receives no events");
    EXPECT_TRUE(snapshot(warn).empty(), "remaining WARN sink receives no VERBOSE/DEBUG events");

    EXPECT_EQ(invalid_pixels(detector), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "invalid decode after VERBOSE removal");
    EXPECT_TRUE(snapshot(verbose).empty(), "removed VERBOSE sink still receives no events");
    EXPECT_TRUE(!snapshot(warn).empty(), "remaining WARN sink receives WARN event");

    EXPECT_EQ(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK, "release detector after snapshot test");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(warn_id), ZZT_QRCODE_OK, "remove WARN runtime sink");
    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(warn_id), ZZT_QRCODE_ERROR_INVALID_HANDLE,
              "removing already removed WARN runtime sink returns INVALID_HANDLE");

    // Repeat add/remove on a custom logger instance.
    Capture custom_verbose, custom_warn;
    zzt_qrcode_logger_h logger = nullptr;
    EXPECT_EQ(zzt_qrcode_create_logger(&logger), ZZT_QRCODE_OK, "create custom logger for snapshot test");
    zzt_qrcode_log_sink_id_t cv_id = 0, cw_id = 0;
    auto cv_options = options(&custom_verbose, ZZT_QRCODE_LOG_LEVEL_VERBOSE, true);
    auto cw_options = options(&custom_warn, ZZT_QRCODE_LOG_LEVEL_WARN);
    EXPECT_EQ(zzt_qrcode_logger_add_sink(logger, &cv_options, &cv_id), ZZT_QRCODE_OK, "add custom VERBOSE sink");
    EXPECT_EQ(zzt_qrcode_logger_add_sink(logger, &cw_options, &cw_id), ZZT_QRCODE_OK, "add custom WARN sink");
    EXPECT_EQ(zzt_qrcode_logger_remove_sink(logger, cv_id), ZZT_QRCODE_OK, "remove custom VERBOSE sink");
    EXPECT_EQ(custom_verbose.destroys, 1, "removed custom VERBOSE sink destroyed once");
    EXPECT_EQ(zzt_qrcode_logger_remove_sink(logger, cv_id), ZZT_QRCODE_ERROR_INVALID_HANDLE,
              "removing already removed custom sink returns INVALID_HANDLE");

    zzt_qrcode_detector_options_t det_opts = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    det_opts.logger = logger;
    zzt_qrcode_detector_h custom_det = nullptr;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&det_opts, &custom_det), ZZT_QRCODE_OK, "create custom snapshot detector");
    clear(custom_verbose); clear(custom_warn);
    result = nullptr;
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(custom_det, pixels, ZZT_QRCODE_PIXEL_GRAY, 10, 10, 10, &result),
              ZZT_QRCODE_OK, "custom valid decode after VERBOSE removal");
    EXPECT_EQ(zzt_qrcode_release_result(result), ZZT_QRCODE_OK, "release custom valid decode result");
    EXPECT_TRUE(snapshot(custom_verbose).empty(), "removed custom VERBOSE sink receives no events");
    EXPECT_TRUE(snapshot(custom_warn).empty(), "remaining custom WARN sink receives no VERBOSE/DEBUG events");
    EXPECT_EQ(invalid_pixels(custom_det), ZZT_QRCODE_ERROR_INVALID_ARGUMENT, "custom invalid decode after VERBOSE removal");
    EXPECT_TRUE(snapshot(custom_verbose).empty(), "removed custom VERBOSE sink receives no events on warn");
    EXPECT_TRUE(!snapshot(custom_warn).empty(), "remaining custom WARN sink receives WARN event");

    EXPECT_EQ(zzt_qrcode_release_detector(custom_det), ZZT_QRCODE_OK, "release custom snapshot detector");
    EXPECT_EQ(zzt_qrcode_logger_remove_sink(logger, cw_id), ZZT_QRCODE_OK, "remove custom WARN sink");
    EXPECT_EQ(zzt_qrcode_release_logger(logger), ZZT_QRCODE_OK, "release custom snapshot logger");
    return 0;
}

int test_qrcode_logging_edge_cases() {
    Capture capture;
    zzt_qrcode_log_sink_id_t sink_id = 0;
    auto sink_options = options(&capture, ZZT_QRCODE_LOG_LEVEL_VERBOSE);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_options, &sink_id), ZZT_QRCODE_OK, "add edge case runtime sink");

    clear(capture);
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(nullptr, nullptr), ZZT_QRCODE_ERROR_INVALID_ARGUMENT,
              "create_detector_with_options rejects null out_detector");
    {
        const auto events = snapshot(capture);
        EXPECT_EQ(events.size(), static_cast<size_t>(1), "null out_detector emits 1 WARN event");
        EXPECT_EQ(events[0].level, ZZT_QRCODE_LOG_LEVEL_WARN, "null out_detector event is WARN");
        EXPECT_EQ(events[0].error, ZZT_QRCODE_ERROR_INVALID_ARGUMENT,
                  "null out_detector event has INVALID_ARGUMENT error");
    }

    const unsigned char pixels[4] = {0, 0, 0, 0};
    const unsigned char data[4] = {1, 2, 3, 4};
    const char path[] = "nonexistent_file_edge_case.png";
    zzt_qrcode_result_h result = nullptr;

    clear(capture);
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(nullptr, pixels, ZZT_QRCODE_PIXEL_GRAY, 2, 2, 2, &result),
              ZZT_QRCODE_ERROR_INVALID_HANDLE, "pixels rejects null detector before conversion");
    EXPECT_EQ(zzt_qrcode_detect_and_decode_data(nullptr, data, sizeof(data), &result),
              ZZT_QRCODE_ERROR_INVALID_HANDLE, "data rejects null detector before imdecode");
    EXPECT_EQ(zzt_qrcode_detect_and_decode_path_u8(nullptr, reinterpret_cast<const char8_t *>(path), &result),
              ZZT_QRCODE_ERROR_INVALID_HANDLE, "path_u8 rejects null detector before imread");
    {
        const auto events = snapshot(capture);
        EXPECT_EQ(events.size(), static_cast<size_t>(3), "null detector decodes emit 3 WARN events");
        EXPECT_EQ(count_events(events, ZZT_QRCODE_LOG_LEVEL_VERBOSE), static_cast<size_t>(0),
                  "null detector decodes emit zero VERBOSE timing events");
        for (const auto &ev : events) {
            EXPECT_EQ(ev.level, ZZT_QRCODE_LOG_LEVEL_WARN, "null detector event is WARN");
            EXPECT_EQ(ev.error, ZZT_QRCODE_ERROR_INVALID_HANDLE, "null detector event has INVALID_HANDLE error");
        }
    }

    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(sink_id), ZZT_QRCODE_OK, "remove edge case runtime sink");
    return 0;
}

zzt_qrcode_logger_h g_exit_logger = nullptr;
zzt_qrcode_detector_h g_exit_detector = nullptr;
zzt_qrcode_result_h g_exit_result = nullptr;

void cleanup_handles_at_exit() {
    if (g_exit_result != nullptr) {
        if (zzt_qrcode_release_result(g_exit_result) != ZZT_QRCODE_OK) {
            std::cerr << "FAIL: exit-time release_result failed\n";
            std::_Exit(1);
        }
        g_exit_result = nullptr;
    }
    if (g_exit_detector != nullptr) {
        if (zzt_qrcode_release_detector(g_exit_detector) != ZZT_QRCODE_OK) {
            std::cerr << "FAIL: exit-time release_detector failed\n";
            std::_Exit(1);
        }
        g_exit_detector = nullptr;
    }
    if (g_exit_logger != nullptr) {
        if (zzt_qrcode_release_logger(g_exit_logger) != ZZT_QRCODE_OK) {
            std::cerr << "FAIL: exit-time release_logger failed\n";
            std::_Exit(1);
        }
        g_exit_logger = nullptr;
    }
}

int test_handle_concurrency_and_null_fast_path() {
    Capture capture;
    zzt_qrcode_log_sink_id_t sink_id = 0;
    auto sink_options = options(&capture, ZZT_QRCODE_LOG_LEVEL_INFO);
    EXPECT_EQ(zzt_qrcode_add_runtime_log_sink(&sink_options, &sink_id), ZZT_QRCODE_OK, "add handle concurrency sink");

    clear(capture);
    EXPECT_EQ(zzt_qrcode_release_detector(nullptr), ZZT_QRCODE_ERROR_INVALID_HANDLE, "null detector release rejected");
    EXPECT_EQ(zzt_qrcode_release_result(nullptr), ZZT_QRCODE_ERROR_INVALID_HANDLE, "null result release rejected");
    EXPECT_EQ(zzt_qrcode_release_logger(nullptr), ZZT_QRCODE_ERROR_INVALID_HANDLE, "null logger release rejected");
    int out_size = 42;
    EXPECT_EQ(zzt_qrcode_get_result_size(nullptr, &out_size), ZZT_QRCODE_ERROR_INVALID_HANDLE, "null result size rejected");
    EXPECT_EQ(out_size, 0, "null result size clears output");
    out_size = 42;
    EXPECT_EQ(zzt_qrcode_get_result_text(nullptr, 0, nullptr, &out_size), ZZT_QRCODE_ERROR_INVALID_HANDLE,
              "null result text rejected");
    EXPECT_EQ(out_size, 0, "null result text clears output");
    out_size = 42;
    EXPECT_EQ(zzt_qrcode_get_result_points(nullptr, 0, nullptr, &out_size), ZZT_QRCODE_ERROR_INVALID_HANDLE,
              "null result points rejected");
    EXPECT_EQ(out_size, 0, "null result points clears output");

    constexpr int kThreads = 8;
    constexpr int kRounds = 16;
    const unsigned char pixel[1] = {0};

    for (int round = 0; round < kRounds; ++round) {
        zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
        EXPECT_TRUE(detector != nullptr, "create detector for concurrent release");
        zzt_qrcode_result_h result = nullptr;
        EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(detector, pixel, ZZT_QRCODE_PIXEL_GRAY, 1, 1, 1, &result),
                  ZZT_QRCODE_OK, "create result for concurrent release");
        EXPECT_TRUE(result != nullptr, "non-null result for concurrent release");

        clear(capture);
        {
            std::atomic<int> ready{0};
            std::atomic<bool> go{false};
            std::atomic<int> ok_count{0};
            std::atomic<int> invalid_count{0};
            std::vector<std::thread> workers;
            workers.reserve(kThreads);
            for (int t = 0; t < kThreads; ++t) {
                workers.emplace_back([&] {
                    ready.fetch_add(1, std::memory_order_release);
                    while (!go.load(std::memory_order_acquire)) std::this_thread::yield();
                    const zzt_qrcode_error_t err = zzt_qrcode_release_detector(detector);
                    if (err == ZZT_QRCODE_OK) ok_count.fetch_add(1, std::memory_order_relaxed);
                    else if (err == ZZT_QRCODE_ERROR_INVALID_HANDLE) invalid_count.fetch_add(1, std::memory_order_relaxed);
                });
            }
            while (ready.load(std::memory_order_acquire) < kThreads) std::this_thread::yield();
            go.store(true, std::memory_order_release);
            for (auto &w : workers) w.join();

            EXPECT_EQ(ok_count.load(), 1, "concurrent detector release succeeds once");
            EXPECT_EQ(invalid_count.load(), kThreads - 1, "concurrent detector release losers get INVALID_HANDLE");

            const auto events = snapshot(capture);
            EXPECT_EQ(count_events(events, ZZT_QRCODE_LOG_LEVEL_INFO, "zzt_qrcode_release_detector"),
                      static_cast<size_t>(1), "concurrent detector release emits one INFO event");
            EXPECT_EQ(count_events(events, ZZT_QRCODE_LOG_LEVEL_WARN, "zzt_qrcode_release_detector"),
                      static_cast<size_t>(kThreads - 1), "concurrent detector release losers emit WARN events");
            for (const auto &ev : events) {
                if (ev.operation == "zzt_qrcode_release_detector" && ev.level == ZZT_QRCODE_LOG_LEVEL_INFO) {
                    EXPECT_TRUE(ev.detector != 0, "winning detector release keeps detector ID");
                } else if (ev.operation == "zzt_qrcode_release_detector" && ev.level == ZZT_QRCODE_LOG_LEVEL_WARN) {
                    EXPECT_EQ(ev.error, ZZT_QRCODE_ERROR_INVALID_HANDLE, "losing detector release has INVALID_HANDLE");
                    EXPECT_EQ(ev.detector, static_cast<uint64_t>(0), "losing detector release has zero detector ID");
                }
            }
        }

        clear(capture);
        {
            std::atomic<int> ready{0};
            std::atomic<bool> go{false};
            std::atomic<int> ok_count{0};
            std::atomic<int> invalid_count{0};
            std::vector<std::thread> workers;
            workers.reserve(kThreads);
            for (int t = 0; t < kThreads; ++t) {
                workers.emplace_back([&] {
                    ready.fetch_add(1, std::memory_order_release);
                    while (!go.load(std::memory_order_acquire)) std::this_thread::yield();
                    const zzt_qrcode_error_t err = zzt_qrcode_release_result(result);
                    if (err == ZZT_QRCODE_OK) ok_count.fetch_add(1, std::memory_order_relaxed);
                    else if (err == ZZT_QRCODE_ERROR_INVALID_HANDLE) invalid_count.fetch_add(1, std::memory_order_relaxed);
                });
            }
            while (ready.load(std::memory_order_acquire) < kThreads) std::this_thread::yield();
            go.store(true, std::memory_order_release);
            for (auto &w : workers) w.join();

            EXPECT_EQ(ok_count.load(), 1, "concurrent result release succeeds once");
            EXPECT_EQ(invalid_count.load(), kThreads - 1, "concurrent result release losers get INVALID_HANDLE");

            const auto events = snapshot(capture);
            EXPECT_EQ(count_events(events, ZZT_QRCODE_LOG_LEVEL_WARN, "zzt_qrcode_release_result"),
                      static_cast<size_t>(kThreads - 1), "concurrent result release losers emit WARN events");
            for (const auto &ev : events) {
                if (ev.operation == "zzt_qrcode_release_result" && ev.level == ZZT_QRCODE_LOG_LEVEL_WARN) {
                    EXPECT_EQ(ev.error, ZZT_QRCODE_ERROR_INVALID_HANDLE, "losing result release has INVALID_HANDLE");
                    EXPECT_EQ(ev.result, static_cast<uint64_t>(0), "losing result release has zero result ID");
                }
            }
        }
    }

    EXPECT_EQ(zzt_qrcode_remove_runtime_log_sink(sink_id), ZZT_QRCODE_OK, "remove handle concurrency sink");
    return 0;
}

int test_handle_exit_teardown() {
    EXPECT_EQ(zzt_qrcode_create_logger(&g_exit_logger), ZZT_QRCODE_OK, "create exit-teardown logger");
    zzt_qrcode_detector_options_t det_opts = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    det_opts.logger = g_exit_logger;
    det_opts.log_flags = ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME;
    EXPECT_EQ(zzt_qrcode_create_detector_with_options(&det_opts, &g_exit_detector), ZZT_QRCODE_OK,
              "create exit-teardown detector");
    const unsigned char pixel[1] = {0};
    EXPECT_EQ(zzt_qrcode_detect_and_decode_pixels(g_exit_detector, pixel, ZZT_QRCODE_PIXEL_GRAY, 1, 1, 1, &g_exit_result),
              ZZT_QRCODE_OK, "create exit-teardown result");
    EXPECT_EQ(std::atexit(cleanup_handles_at_exit), 0, "register atexit handle cleanup");
    return 0;
}
}  // namespace

int main() {
    std::cout << "Starting structured logger validation tests...\n";
    if (int result = test_runtime_sinks()) return result;
    if (int result = test_quiescent_removal_and_reentry()) return result;
    if (int result = test_nested_and_routes()) return result;
    if (int result = test_options_handles_and_result_lifetime()) return result;
    if (int result = test_enum_abi_and_invalid_values()) return result;
    if (int result = test_decode_completion()) return result;
    if (int result = test_decode_filter_boundaries()) return result;
    if (int result = test_detector_lifecycle()) return result;
    if (int result = test_timing_and_privacy()) return result;
    if (int result = test_pixel_formats()) return result;
    if (int result = test_unicode_paths()) return result;
    if (int result = test_real_qrcode_decode()) return result;
    if (int result = test_qrcode_variants_and_scaling()) return result;
    if (int result = test_gray8_zero_copy_and_immutability()) return result;
    if (int result = test_pixels_ex_row_order_and_reentrancy()) return result;
    if (int result = test_pixel_roi_evaluation()) return result;
    if (int result = test_remove_updates_snapshot()) return result;
    if (int result = test_qrcode_logging_edge_cases()) return result;
    if (int result = test_handle_concurrency_and_null_fast_path()) return result;
    if (int result = test_handle_exit_teardown()) return result;
    std::cout << "All structured logger validation tests passed successfully!\n";
    return 0;
}
