#include "inference_profile.h"
#include "qr_test_fixtures.h"
#include "opencv2/wechat_qrcode.hpp"

#include <array>
#include <cstdio>
#include <cstring>
#include <exception>
#include <fstream>
#include <future>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using namespace zzt::test_fixtures;
using zzt::qrcode::profile::CaptureScope;
using zzt::qrcode::profile::Profile;
using zzt::qrcode::profile::sum_stage_ns;
constexpr auto gray = ZZT_QRCODE_PIXEL_GRAY;
constexpr auto rgba = ZZT_QRCODE_PIXEL_RGBA;

#define CHECK(expr) do { if (!(expr)) throw std::runtime_error(\
    std::string("line ") + std::to_string(__LINE__) + ": " #expr); } while (false)

struct Detector {
    zzt_qrcode_detector_h handle = nullptr;
    explicit Detector(zzt_qrcode_logger_h logger = nullptr) {
        zzt_qrcode_detector_options_t opts = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
        opts.logger = logger;
        CHECK(zzt_qrcode_create_detector_with_options(&opts, &handle) == ZZT_QRCODE_OK);
    }
    Detector(const Detector&) = delete;
    Detector& operator=(const Detector&) = delete;
    ~Detector() { zzt_qrcode_release_detector(handle); }
};

struct Result {
    zzt_qrcode_result_h handle = nullptr;
    ~Result() { if (handle) zzt_qrcode_release_result(handle); }
    void check(int expected) const {
        int count = -1;
        CHECK(zzt_qrcode_get_result_size(handle, &count) == ZZT_QRCODE_OK);
        CHECK(count == expected);
        if (expected == 1) {
            char text[16];
            int len = sizeof(text);
            CHECK(zzt_qrcode_get_result_text(handle, 0, text, &len) == ZZT_QRCODE_OK);
            CHECK(std::strcmp(text, "HELLO") == 0);
        }
    }
};

struct Frame {
    int w, h;
    zzt_qrcode_pixel_format_t format;
    std::vector<unsigned char> pixels;
    Frame(int width, int height, zzt_qrcode_pixel_format_t fmt = gray)
        : w(width), h(height), format(fmt), pixels(size_t(w) * h * bytes_per_pixel(fmt), 255) {}

    void hello(int module, bool corrupt = false) {
        const int x = (w - 29 * module) / 2, y = (h - 29 * module) / 2;
        const int stride = w * bytes_per_pixel(format);
        render_qr_onto_canvas(pixels, w, h, stride, format, kQrV1Hello, 21, x, y, module, 4);
        if (corrupt) corrupt_qr_payload_on_canvas(pixels, w, h, stride, format, 21, x, y, module, 4);
    }
};

void decode(zzt_qrcode_detector_h detector, const Frame& f, int expected,
            const zzt_qrcode_region_t* region = nullptr) {
    Result result;
    const auto status = region ? zzt_qrcode_detect_and_decode_pixels_roi(detector, f.pixels.data(), f.format,
            f.w, f.h, 0, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, region, &result.handle)
        : zzt_qrcode_detect_and_decode_pixels(detector, f.pixels.data(), f.format, f.w, f.h, 0, &result.handle);
    CHECK(status == ZZT_QRCODE_OK);
    result.check(expected);
}

void check_profile_trace(const Profile& p) {
    CHECK(p.candidate_trace_count <= ZZT_PROFILE_MAX_CANDIDATES);
    CHECK(p.scale_event_count <= ZZT_PROFILE_MAX_SCALE_EVENTS);
    uint64_t event_binarizer_sum = 0;
    for (uint32_t i = 0; i < p.scale_event_count; ++i) {
        const auto& event = p.scale_events[i];
        CHECK(event.scale_mode <= ZZT_PROFILE_SCALE_MODE_BILINEAR);
        CHECK(event.binarizer_attempts <= 4);
        CHECK(event.winning_binarizer >= -1 && event.winning_binarizer <= 3);
        if (event.decoded_count) CHECK(event.winning_binarizer >= 0);
        event_binarizer_sum += event.binarizer_attempts;
    }
    uint32_t decoded_candidates = 0;
    for (uint32_t i = 0; i < p.candidate_trace_count; ++i) {
        const auto& candidate = p.candidates[i];
        CHECK(candidate.crop_width > 0 && candidate.crop_height > 0);
        if (candidate.used_nn_detector)
            CHECK(candidate.crop_width % 2 == 0 && candidate.crop_height % 2 == 0);
        CHECK(candidate.winning_binarizer >= -1 && candidate.winning_binarizer <= 3);
        if (candidate.decoded) {
            ++decoded_candidates;
            CHECK(candidate.winning_binarizer >= 0 && candidate.winning_scale > 0.0f);
        } else {
            CHECK(candidate.winning_binarizer == -1);
        }
    }
    if (!p.candidate_trace_dropped && !p.scale_event_dropped) {
        CHECK(event_binarizer_sum == p.binarizer_attempts);
        CHECK(decoded_candidates == p.decoded_count);
    } else {
        CHECK(event_binarizer_sum <= p.binarizer_attempts);
        CHECK(decoded_candidates <= p.decoded_count);
    }
}

void check_first_candidate_scale_modes(const Profile& p, const std::vector<uint8_t>& expected) {
    std::vector<uint8_t> modes;
    for (uint32_t i = 0; i < p.scale_event_count; ++i) {
        const auto& event = p.scale_events[i];
        if (event.candidate_index != 0) continue;
        modes.push_back(event.scale_mode);
        CHECK(event.binarizer_attempts == 4);
        CHECK(event.winning_binarizer == -1);
        CHECK(event.decoded_count == 0);
    }
    CHECK(modes == expected);
}

void check_profile(const Profile& p, int width, int height, uint32_t count) {
    CHECK(p.struct_size == sizeof(p));
    CHECK(sum_stage_ns(p) <= p.total_ns && p.total_ns > 0);
    CHECK(p.ssd_input_width == width && p.ssd_input_height == height);
    CHECK(p.decoded_count == count);
    CHECK(p.binarizer_attempts <= 4 * p.zxing_calls);
    if (width) CHECK(p.ssd_resize_ns > 0 && p.ssd_infer_ns > 0);
    if (count) {
        CHECK(p.scale_attempts >= 1 && p.zxing_calls >= 1 && p.binarizer_attempts >= 1);
        CHECK(p.zxing_ns > 0 && p.result_ns > 0);
    }
    check_profile_trace(p);
}

std::vector<unsigned char> encode_gray_bmp(const Frame& f) {
    const int pitch = (f.w * 3 + 3) & ~3;
    std::vector<unsigned char> bmp(54 + size_t(pitch) * f.h);
    auto put32 = [&](int offset, uint32_t value) {
        for (int i = 0; i < 4; ++i) bmp[offset + i] = static_cast<unsigned char>(value >> (8 * i));
    };
    bmp[0] = 'B'; bmp[1] = 'M';
    put32(2, static_cast<uint32_t>(bmp.size()));
    put32(10, 54); put32(14, 40); put32(18, f.w); put32(22, f.h);
    bmp[26] = 1; bmp[28] = 24;
    for (int y = 0; y < f.h; ++y) {
        auto* row = bmp.data() + 54 + (f.h - 1 - y) * pitch;
        for (int x = 0; x < f.w; ++x)
            row[3 * x] = row[3 * x + 1] = row[3 * x + 2] = f.pixels[y * f.w + x];
    }
    return bmp;
}

void test_encoded(zzt_qrcode_detector_h detector) {
    Frame f(256, 256);
    f.hello(6);
    const auto bmp = encode_gray_bmp(f);
    struct TempFileGuard {
        std::string path = "profile-" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()) + ".bmp";
        ~TempFileGuard() { std::remove(path.c_str()); }
    } file;
    {
        std::ofstream out(file.path, std::ios::binary);
        CHECK(out.write(reinterpret_cast<const char*>(bmp.data()), bmp.size()));
    }
    const std::u16string wide(file.path.begin(), file.path.end());
    Profile p;
    CaptureScope capture(&p);
    for (int mode : {0, 1, 2}) {
        Result result;
        if (mode == 0)
            CHECK(zzt_qrcode_detect_and_decode_data(detector, bmp.data(), int(bmp.size()), &result.handle) == ZZT_QRCODE_OK);
        else if (mode == 1)
            CHECK(zzt_qrcode_detect_and_decode_path_u8(detector, reinterpret_cast<const char8_t*>(file.path.c_str()),
                                                       &result.handle) == ZZT_QRCODE_OK);
        else
            CHECK(zzt_qrcode_detect_and_decode_path_u16(detector, wide.c_str(), &result.handle) == ZZT_QRCODE_OK);
        result.check(1);
        check_profile(p, 256, 256, 1);
        CHECK(p.prep_ns > 0);
        p = {};
    }
}

void test_normal_stages_and_workloads() {
    Detector detector;
    Profile p;
    CaptureScope capture(&p);
    Frame canvas(1920, 1080);
    decode(detector.handle, canvas, 0);
    check_profile(p, 533, 300, 0);
    CHECK(!p.candidate_trace_count && !p.scale_event_count &&
          !p.candidate_trace_dropped && !p.scale_event_dropped);
    CHECK(!p.ssd_candidate_count && !p.crop_pixels && !p.scale_attempts && !p.sr_calls);
    CHECK(!p.zxing_calls && !p.binarizer_attempts && !p.zxing_ns);
    render_qr_onto_canvas(canvas.pixels, 1920, 1080, 1920, gray, kQrV1Hello, 21, 219, 279, 18, 4);
    decode(detector.handle, canvas, 1);
    check_profile(p, 533, 300, 1);
    CHECK(p.candidate_trace_count >= 1 && p.scale_event_count >= 1 &&
          !p.candidate_trace_dropped && !p.scale_event_dropped);
    for (uint32_t i = 0; i < p.candidate_trace_count; ++i) {
        const auto& candidate = p.candidates[i];
        if (!candidate.decoded) continue;
        CHECK(candidate.crop_width % 2 == 0 && candidate.crop_height % 2 == 0);
        CHECK(candidate.winning_binarizer >= 0 && candidate.winning_binarizer <= 3);
    }
    CHECK(p.ssd_candidate_count >= 1 && p.crop_pixels > 0 && p.crop_ns > 0 && p.ssd_postprocess_ns > 0);
    const auto single_crop = p.crop_pixels;
    render_qr_onto_canvas(canvas.pixels, 1920, 1080, 1920, gray, kQrV2Test, 25, 1143, 243, 18, 4);
    decode(detector.handle, canvas, 2);
    check_profile(p, 533, 300, 2);
    CHECK(p.ssd_candidate_count >= 2 && p.crop_pixels > single_crop && p.zxing_calls >= 2);
    Frame color(1920, 1080, rgba);
    color.hello(6);
    for (int side : {320, 256}) {
        const zzt_qrcode_region_t region{960 - side / 2, 540 - side / 2, side, side};
        decode(detector.handle, color, 1, &region);
        check_profile(p, side, side, 1);
        CHECK(p.prep_ns > 0);
    }
    test_encoded(detector.handle);
}

void test_early_exit_stale_reset_and_null_suppression() {
    Detector detector;
    Profile p;
    CaptureScope capture(&p);
    Frame tiny(16, 16);
    auto check_reset = [&] {
        CHECK(p.struct_size == sizeof(p) && sum_stage_ns(p) <= p.total_ns);
        CHECK(!p.ssd_input_width && !p.ssd_input_height && !p.ssd_candidate_count && !p.crop_pixels);
        CHECK(!p.scale_attempts && !p.sr_calls && !p.sr_input_pixels && !p.zxing_calls && !p.binarizer_attempts);
        CHECK(!p.candidate_trace_count && !p.scale_event_count &&
              !p.candidate_trace_dropped && !p.scale_event_dropped);
        CHECK(!p.decoded_count && sum_stage_ns(p) == p.prep_ns + p.result_ns);
    };
    std::memset(&p, 0xa5, sizeof(p));
    decode(detector.handle, tiny, 0);
    check_reset(); // A valid tiny frame still has preparation and an empty result handle.
    const zzt_qrcode_region_t invalid{1, 0, 16, 16};
    Result result;
    std::memset(&p, 0xa5, sizeof(p));
    CHECK(zzt_qrcode_detect_and_decode_pixels_roi(detector.handle, tiny.pixels.data(), gray, 16, 16, 0,
          ZZT_QRCODE_ROW_ORDER_TOP_DOWN, &invalid, &result.handle) == ZZT_QRCODE_ERROR_INVALID_ARGUMENT);
    check_reset();
    CHECK(!sum_stage_ns(p) && !result.handle);
    std::memset(&p, 0xa5, sizeof(p));
    CHECK(zzt_qrcode_detect_and_decode_pixels_ex(nullptr, tiny.pixels.data(), gray, 16, 16, 0,
          ZZT_QRCODE_ROW_ORDER_BOTTOM_UP, &result.handle) == ZZT_QRCODE_ERROR_INVALID_HANDLE);
    check_reset();
    CHECK(!sum_stage_ns(p) && !result.handle);
    Frame qr(256, 256);
    qr.hello(6);
    decode(detector.handle, qr, 1);
    const auto saved = p;
    {
        CaptureScope suppress(nullptr);
        decode(detector.handle, tiny, 0);
    }
    CHECK(p.total_ns == saved.total_ns && p.decoded_count == 1 && p.ssd_input_width == 256);
    CHECK(p.candidate_trace_count == saved.candidate_trace_count &&
          p.scale_event_count == saved.scale_event_count);
    decode(detector.handle, tiny, 0);
    check_reset();
}

void test_sr_activation_and_model_fallbacks() {
    struct FailMaskGuard {
        ~FailMaskGuard() { zzt_qrcode_test_set_model_init_fail_mask(0); }
    } reset;
    Frame damaged(400, 400);
    damaged.hello(2, true);
    Profile p;
    CaptureScope capture(&p);
    for (unsigned mask : {0u, 2u}) {
        zzt_qrcode_test_set_model_init_fail_mask(mask);
        Detector detector;
        decode(detector.handle, damaged, 0);
        check_profile(p, 400, 400, 0);
        CHECK(p.ssd_candidate_count >= 1 && p.crop_pixels > 0 && p.scale_attempts >= 3);
        CHECK(p.scale_ns > 0 && p.zxing_calls >= 3 && p.binarizer_attempts == 4 * p.zxing_calls);
        CHECK(!p.candidate_trace_dropped && !p.scale_event_dropped &&
              p.candidate_trace_count >= 1 && p.scale_event_count >= 3);
        CHECK(!p.candidates[0].decoded && p.candidates[0].scale_attempts >= 3 &&
              p.candidates[0].winning_binarizer == -1);
        if (mask == 0) {
            check_first_candidate_scale_modes(p, {ZZT_PROFILE_SCALE_MODE_IDENTITY,
                                                  ZZT_PROFILE_SCALE_MODE_SR,
                                                  ZZT_PROFILE_SCALE_MODE_BILINEAR});
        } else {
            check_first_candidate_scale_modes(p, {ZZT_PROFILE_SCALE_MODE_IDENTITY,
                                                  ZZT_PROFILE_SCALE_MODE_BICUBIC,
                                                  ZZT_PROFILE_SCALE_MODE_BILINEAR});
        }
        if (mask == 0) {
            CHECK(p.sr_calls >= 1 && p.sr_input_pixels > 0 && p.sr_infer_ns > 0);
            CHECK(p.sr_prepare_ns > 0 && p.sr_output_ns > 0);
        } else {
            CHECK(!p.sr_calls && !p.sr_input_pixels && !p.sr_prepare_ns && !p.sr_infer_ns && !p.sr_output_ns);
        }
    }
    zzt_qrcode_test_set_model_init_fail_mask(1);
    Detector fallback;
    Frame clean(232, 232);
    clean.hello(8);
    decode(fallback.handle, clean, 1);
    check_profile(p, 0, 0, 1);
    CHECK(!p.ssd_candidate_count && !p.ssd_resize_ns && !p.ssd_infer_ns && !p.ssd_postprocess_ns);
    CHECK(!p.crop_ns && !p.crop_pixels);
    CHECK(p.candidate_trace_count == 1 && p.scale_event_count >= 1 &&
          !p.candidate_trace_dropped && !p.scale_event_dropped);
    {
        const auto& candidate = p.candidates[0];
        CHECK(!candidate.used_nn_detector && candidate.crop_x == 0 && candidate.crop_y == 0);
        CHECK(candidate.crop_width == 232 && candidate.crop_height == 232 && candidate.decoded == 1);
        CHECK(candidate.winning_binarizer >= 0 && candidate.winning_binarizer <= 3);
        CHECK(p.scale_events[0].candidate_index == 0);
    }
}

void test_multithread_isolation() {
    Frame frames[] = {{1920, 1080}, {320, 320}, {256, 256}, {400, 400}};
    frames[1].hello(6);
    frames[2].hello(6);
    frames[3].hello(2, true);
    Detector detectors[4];
    for (bool shared : {true, false}) {
        std::array<std::future<void>, 4> workers;
        for (int i = 0; i < 4; ++i) {
            workers[i] = std::async(std::launch::async, [&, i] {
                const Frame& frame = frames[i];
                const int count = i == 1 || i == 2;
                Profile p;
                CaptureScope capture(&p);
                for (int n = 0; n < 10; ++n) {
                    decode(detectors[shared ? 0 : i].handle, frame, count);
                    check_profile(p, i == 0 ? 533 : frame.w, i == 0 ? 300 : frame.h, count);
                    CHECK((p.sr_calls > 0) == (i == 3));
                    CHECK(!p.candidate_trace_dropped && !p.scale_event_dropped);
                    CHECK((p.candidate_trace_count > 0) == (count > 0 || i == 3));
                }
            });
        }
        for (auto& worker : workers) worker.get();
    }
}

struct ReentrantJob {
    const Frame& frame;
    bool capture_inner;
    zzt_qrcode_detector_h detector = nullptr;
    bool fired = false;
    Profile inner{};
    std::exception_ptr failure;

    static void ZZT_QRCODE_CALLBACK callback(const zzt_qrcode_log_event_t* event, void* user) noexcept {
        auto& job = *static_cast<ReentrantJob*>(user);
        if (job.fired || event->level != ZZT_QRCODE_LOG_LEVEL_VERBOSE) return;
        job.fired = true;
        try {
            if (job.capture_inner) {
                CaptureScope capture(&job.inner);
                decode(job.detector, job.frame, 0);
            } else {
                decode(job.detector, job.frame, 0);
            }
        } catch (...) {
            job.failure = std::current_exception();
        }
    }
};

void test_reentrant_log_callback_isolation() {
    Frame clean(320, 320), damaged(400, 400);
    clean.hello(6);
    damaged.hello(2, true);
    for (int mode : {0, 1, 2}) {
        ReentrantJob job{damaged, mode != 0};
        struct Logger {
            zzt_qrcode_logger_h handle = nullptr;
            ~Logger() { if (handle) zzt_qrcode_release_logger(handle); }
        } logger;
        CHECK(zzt_qrcode_create_logger(&logger.handle) == ZZT_QRCODE_OK);
        zzt_qrcode_log_sink_options_t sink = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
        sink.callback = ReentrantJob::callback;
        sink.user_data = &job;
        sink.min_level = ZZT_QRCODE_LOG_LEVEL_VERBOSE;
        zzt_qrcode_log_sink_id_t id;
        CHECK(zzt_qrcode_logger_add_sink(logger.handle, &sink, &id) == ZZT_QRCODE_OK);
        Detector detector(logger.handle);
        job.detector = detector.handle;
        Profile outer;
        const bool have_outer = mode != 2;
        if (mode == 2) {
            decode(detector.handle, clean, 1);
        } else {
            CaptureScope capture(&outer);
            decode(detector.handle, clean, 1);
            check_profile(outer, 320, 320, 1);
            CHECK(!outer.sr_calls && !outer.sr_infer_ns && outer.zxing_calls == 1);
            CHECK(!outer.candidate_trace_dropped && !outer.scale_event_dropped &&
                  outer.candidate_trace_count >= 1 && outer.scale_event_count >= 1);
            CHECK(outer.candidates[0].decoded == 1 && outer.candidates[0].crop_width % 2 == 0 &&
                  outer.candidates[0].crop_height % 2 == 0 &&
                  outer.candidates[0].winning_binarizer >= 0 && outer.candidates[0].winning_binarizer <= 3);
            for (uint32_t i = 0; i < outer.scale_event_count; ++i) {
                CHECK(outer.scale_events[i].candidate_index == 0);
                CHECK(outer.scale_events[i].scale_mode != ZZT_PROFILE_SCALE_MODE_SR);
            }
        }
        if (job.failure) std::rethrow_exception(job.failure);
        CHECK(job.fired);
        if (job.capture_inner) {
            check_profile(job.inner, 400, 400, 0);
            CHECK(job.inner.sr_calls >= 1);
            CHECK(!job.inner.candidate_trace_dropped && !job.inner.scale_event_dropped &&
                  job.inner.candidate_trace_count >= 1 && job.inner.scale_event_count >= 3);
            CHECK(!job.inner.candidates[0].decoded && job.inner.candidates[0].winning_binarizer == -1);
            check_first_candidate_scale_modes(job.inner, {ZZT_PROFILE_SCALE_MODE_IDENTITY,
                                                          ZZT_PROFILE_SCALE_MODE_SR,
                                                          ZZT_PROFILE_SCALE_MODE_BILINEAR});
            if (have_outer) {
                CHECK(outer.candidates[0].decoded == 1 && !job.inner.candidates[0].decoded);
                CHECK(outer.scale_events[0].scale_mode != ZZT_PROFILE_SCALE_MODE_SR);
                CHECK(job.inner.scale_events[0].scale_mode == ZZT_PROFILE_SCALE_MODE_IDENTITY);
            }
        }
    }
}
}  // namespace

int main() try {
    test_normal_stages_and_workloads();
    test_early_exit_stale_reset_and_null_suppression();
    test_sr_activation_and_model_fallbacks();
    test_multithread_isolation();
    test_reentrant_log_callback_isolation();
    std::cout << "All inference profiling tests passed.\n";
    return 0;
} catch (const std::exception& e) {
    std::cerr << "FAIL: " << e.what() << '\n';
    return 1;
}
