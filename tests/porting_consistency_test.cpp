#include "inference_profile.h"
#include "porting_eval_hooks.h"
#include "qr_test_fixtures.h"
#include "opencv2/wechat_qrcode.hpp"

#include "decodermgr.hpp"
#include "detector/align.hpp"
#include "imgsource.hpp"
#include "scale/super_scale.hpp"
#include "zxing/common/binarizer/global_histogram_binarizer.hpp"
#include "zxing/common/binarizer/fast_window_binarizer.hpp"
#include "zxing/common/unicomblock.hpp"
#include "zxing/decodehints.hpp"
#include "zxing/qrcode/detector/finder_pattern_finder.hpp"

#include <algorithm>
#include <array>
#include <climits>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <future>
#include <initializer_list>
#include <iostream>
#include <iterator>
#include <limits>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

namespace {
using namespace zzt::test_fixtures;
using zzt::qrcode::eval_hooks::adaptive_threshold_gaussian;
using zzt::qrcode::eval_hooks::convert_rgb_to_gray_u8;
using zzt::qrcode::eval_hooks::ssd_forward_from_f32;
using zzt::qrcode::eval_hooks::ssd_resize_bicubic_gray_u8_to_f32;
using zzt::qrcode::profile::CaptureScope;
using zzt::qrcode::profile::Profile;

constexpr auto gray = ZZT_QRCODE_PIXEL_GRAY;

#define CHECK(expr)                                       \
    do {                                                  \
        if (!(expr))                                      \
            throw std::runtime_error(std::string("line ") + \
                                     std::to_string(__LINE__) + ": " #expr); \
    } while (false)

struct Detector {
    zzt_qrcode_detector_h handle = nullptr;
    explicit Detector() {
        zzt_qrcode_detector_options_t opts = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
        CHECK(zzt_qrcode_create_detector_with_options(&opts, &handle) == ZZT_QRCODE_OK);
    }
    Detector(const Detector &) = delete;
    Detector &operator=(const Detector &) = delete;
    ~Detector() { zzt_qrcode_release_detector(handle); }
};

struct Result {
    zzt_qrcode_result_h handle = nullptr;
    ~Result() {
        if (handle) zzt_qrcode_release_result(handle);
    }
    int size() const {
        int count = -1;
        CHECK(zzt_qrcode_get_result_size(handle, &count) == ZZT_QRCODE_OK);
        return count;
    }
    std::string text(int index = 0) const {
        char buffer[64];
        int len = static_cast<int>(sizeof(buffer));
        CHECK(zzt_qrcode_get_result_text(handle, index, buffer, &len) == ZZT_QRCODE_OK);
        CHECK(len > 0 && len <= static_cast<int>(sizeof(buffer)));
        return std::string(buffer, static_cast<size_t>(len - 1));
    }
    // Returns the point array (6 floats for V1: BL, TL, TR).
    std::vector<float> points(int index = 0) const {
        std::vector<float> pts(8, 0.0f);
        int len = static_cast<int>(pts.size());
        CHECK(zzt_qrcode_get_result_points(handle, index, pts.data(), &len) == ZZT_QRCODE_OK);
        CHECK(len == 6 || len == 8);
        pts.resize(static_cast<size_t>(len));
        return pts;
    }
};

struct FailMaskGuard {
    ~FailMaskGuard() { zzt_qrcode_test_set_model_init_fail_mask(0); }
};

enum class Pattern { Checker, Impulse, HorizontalRamp, VerticalRamp, Noise };

uint32_t xorshift32(uint32_t &state) {
    state ^= state << 13;
    state ^= state >> 17;
    state ^= state << 5;
    return state;
}

std::vector<unsigned char> make_pattern(int w, int h, Pattern kind, uint32_t seed = 0x5A5A1234u) {
    std::vector<unsigned char> pixels(static_cast<size_t>(w) * static_cast<size_t>(h), 0);
    uint32_t state = seed;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            unsigned char v = 0;
            switch (kind) {
                case Pattern::Checker:
                    v = ((x + y) & 1) ? 255 : 0;
                    break;
                case Pattern::Impulse:
                    v = (x == w / 2 && y == h / 2) ? 255 : 0;
                    break;
                case Pattern::HorizontalRamp:
                    v = static_cast<unsigned char>(w > 1 ? (x * 255) / (w - 1) : 0);
                    break;
                case Pattern::VerticalRamp:
                    v = static_cast<unsigned char>(h > 1 ? (y * 255) / (h - 1) : 0);
                    break;
                case Pattern::Noise:
                    v = static_cast<unsigned char>(xorshift32(state) >> 24);
                    break;
            }
            pixels[static_cast<size_t>(y) * static_cast<size_t>(w) + static_cast<size_t>(x)] = v;
        }
    }
    return pixels;
}

const Pattern kAllPatterns[] = {Pattern::Checker, Pattern::Impulse, Pattern::HorizontalRamp,
                                Pattern::VerticalRamp, Pattern::Noise};

cv::Mat gray_mat(std::vector<unsigned char> &pixels, int w, int h) {
    return cv::Mat(h, w, CV_8UC1, static_cast<void *>(pixels.data()));
}

unsigned char area2x2(const std::vector<unsigned char> &src, int w, int x, int y) {
    const unsigned char *r0 = src.data() + static_cast<size_t>(2 * y) * static_cast<size_t>(w) + 2 * x;
    const unsigned char *r1 = r0 + static_cast<size_t>(w);
    const int sum = static_cast<int>(r0[0]) + r0[1] + r1[0] + r1[1];
    return static_cast<unsigned char>((sum + 2) >> 2);
}

void check_decode_points_in_bounds(const Result &result, int w, int h) {
    const auto pts = result.points(0);
    CHECK(pts.size() == 6 || pts.size() == 8);
    for (size_t i = 0; i + 1 < pts.size(); i += 2) {
        CHECK(std::isfinite(pts[i]) && std::isfinite(pts[i + 1]));
        CHECK(pts[i] >= 0.0f && pts[i] <= static_cast<float>(w));
        CHECK(pts[i + 1] >= 0.0f && pts[i + 1] <= static_cast<float>(h));
    }
}

// ---------------------------------------------------------------------------
// 1. Align crop evenness + half-scale math
// ---------------------------------------------------------------------------

// Box width (with the box at the image origin, so crop_x == 0) whose raw
// cropped span (width + one-sided padding) is exactly `target`.
int box_width_for_raw_span(int target) {
    for (int width = 6; width <= target; ++width) {
        const float padded = std::max(0.1f * static_cast<float>(width), 15.0f);
        const int padx = static_cast<int>(padded);
        if (width + padx == target) return width;
    }
    return -1;
}

cv::Mat box_points(int box_w, int box_h) {
    cv::Mat pts(4, 2, CV_32FC1);
    auto *p0 = pts.ptr<float>(0);
    auto *p1 = pts.ptr<float>(1);
    auto *p2 = pts.ptr<float>(2);
    auto *p3 = pts.ptr<float>(3);
    p0[0] = 0.0f;       p0[1] = 0.0f;
    p1[0] = box_w - 1;  p1[1] = 0.0f;
    p2[0] = box_w - 1;  p2[1] = box_h - 1;
    p3[0] = 0.0f;       p3[1] = box_h - 1;
    return pts;
}

void check_crop_span(cv::wechat_qrcode::Align &aligner, const cv::Mat &img, int raw_w, int raw_h) {
    const int bw = box_width_for_raw_span(raw_w);
    const int bh = box_width_for_raw_span(raw_h);
    CHECK(bw > 0 && bh > 0);
    const cv::Mat cropped = aligner.crop(img, box_points(bw, bh), 0.1f, 0.1f, 15);
    CHECK(!cropped.empty());
    CHECK(aligner.cropX() == 0 && aligner.cropY() == 0);
    CHECK(cropped.cols == (raw_w & -2));
    CHECK(cropped.rows == (raw_h & -2));
    CHECK(cropped.cols % 2 == 0 && cropped.rows % 2 == 0);
    CHECK(aligner.cropX() + cropped.cols <= img.cols);
    CHECK(aligner.cropY() + cropped.rows <= img.rows);
}

void test_even_crop_and_half_scale_math() {
    std::vector<unsigned char> big(1100u * 1100u, 255);
    const cv::Mat big_img = gray_mat(big, 1100, 1100);
    cv::wechat_qrcode::Align aligner;
    for (int span : {319, 320, 321, 639, 640, 641, 642, 643, 644, 1023, 1024, 1025}) {
        check_crop_span(aligner, big_img, span, span);
    }
    // Mixed odd/even spans.
    check_crop_span(aligner, big_img, 641, 640);
    check_crop_span(aligner, big_img, 640, 641);
    check_crop_span(aligner, big_img, 755, 754);
    check_crop_span(aligner, big_img, 754, 755);
    // SR-threshold spans: 163 -> 162, 159 -> 158.
    check_crop_span(aligner, big_img, 163, 159);

    cv::wechat_qrcode::SuperScale scaler;
    const int even_sizes[][2] = {{640, 640}, {320, 240}};
    for (const auto &size : even_sizes) {
        const int w = size[0];
        const int h = size[1];
        for (Pattern kind : kAllPatterns) {
            auto src = make_pattern(w, h, kind);
            cv::Mat src_img = gray_mat(src, w, h);
            const cv::Mat dst = scaler.processImageScale(src_img, 0.5f, false);
            CHECK(!dst.empty());
            CHECK(dst.cols == w / 2 && dst.rows == h / 2);
            for (int y = 0; y < h / 2; ++y) {
                for (int x = 0; x < w / 2; ++x) {
                    const unsigned char got =
                        dst.data[static_cast<size_t>(y) * static_cast<size_t>(dst.cols) + x];
                    CHECK(got == area2x2(src, w, x, y));
                }
            }
        }
    }

    // Odd dimensions truncate to w/2 x h/2, and the bilinear sampler drifts
    // measurably from the naive 2x2 area model: a lone impulse in the last
    // (dropped) column/row still bleeds into the final output pixel.
    for (int odd : {641, 643}) {
        std::vector<unsigned char> src(static_cast<size_t>(odd) * static_cast<size_t>(odd), 0);
        src[static_cast<size_t>(odd - 1) * static_cast<size_t>(odd) + (odd - 1)] = 255;
        cv::Mat src_img = gray_mat(src, odd, odd);
        const cv::Mat dst = scaler.processImageScale(src_img, 0.5f, false);
        const int expect = odd / 2;  // 320 for 641, 321 for 643
        CHECK(!dst.empty());
        CHECK(dst.cols == expect && dst.rows == expect);
        int max_diff = 0;
        for (int y = 0; y < expect; ++y) {
            for (int x = 0; x < expect; ++x) {
                const int got =
                    dst.data[static_cast<size_t>(y) * static_cast<size_t>(dst.cols) + x];
                const int want = area2x2(src, odd, x, y);
                max_diff = std::max(max_diff, std::abs(got - want));
            }
        }
        CHECK(max_diff > 0);
        // The impulse sits outside every 2x2 block, so the area model predicts
        // 0 in the last pixel while bilinear bleeds it in.
        CHECK(area2x2(src, odd, expect - 1, expect - 1) == 0);
        const unsigned char last =
            dst.data[static_cast<size_t>(expect - 1) * static_cast<size_t>(dst.cols) + (expect - 1)];
        CHECK(last != 0);
    }
}

// ---------------------------------------------------------------------------
// 2. Odd/even decode-path stability across canvas sizes
// ---------------------------------------------------------------------------

struct GrayFrame {
    int w = 0;
    int h = 0;
    std::vector<unsigned char> pixels;

    GrayFrame(int width, int height, const char *const *matrix, int dim)
        : w(width), h(height), pixels(static_cast<size_t>(width) * static_cast<size_t>(height), 255) {
        const int quiet = 4;
        const int mods = dim + 2 * quiet;
        const int min_dim = std::min(w, h);
        // ~90% of the smaller canvas, integer math only.
        int module = (min_dim * 9 / 10) / mods;
        if (module < 1) module = 1;
        const int box = mods * module;
        const int ox = (w - box) / 2;
        const int oy = (h - box) / 2;
        render_qr_onto_canvas(pixels, w, h, w, gray, matrix, dim, ox, oy, module, quiet);
    }
};

void check_decode(zzt_qrcode_detector_h detector, const GrayFrame &frame, const char *expected) {
    Result result;
    CHECK(zzt_qrcode_detect_and_decode_pixels(detector, frame.pixels.data(), gray, frame.w, frame.h, 0,
                                              &result.handle) == ZZT_QRCODE_OK);
    CHECK(result.size() == 1);
    CHECK(result.text() == expected);
    check_decode_points_in_bounds(result, frame.w, frame.h);
}

void test_odd_even_decode_path_stability() {
    FailMaskGuard guard;
    std::vector<std::pair<int, int>> canvases;
    for (int s : {319, 320, 321, 639, 640, 641, 642, 643, 644, 753, 754, 755, 1023, 1024, 1025}) {
        canvases.emplace_back(s, s);
    }
    canvases.emplace_back(641, 640);
    canvases.emplace_back(640, 641);
    canvases.emplace_back(755, 754);
    canvases.emplace_back(754, 755);

    struct Version {
        const char *const *matrix;
        int dim;
        const char *text;
    };
    const Version versions[] = {{kQrV1Hello, 21, "HELLO"}, {kQrV2Test, 25, "ZZT-QRCODE-V2-TEST-001"}};

    for (unsigned mask : {0u, 1u}) {
        zzt_qrcode_test_set_model_init_fail_mask(mask);
        Detector detector;
        for (const auto &canvas : canvases) {
            for (const auto &version : versions) {
                GrayFrame frame(canvas.first, canvas.second, version.matrix, version.dim);
                Profile p;
                CaptureScope capture(&p);
                check_decode(detector.handle, frame, version.text);
                CHECK(p.candidate_trace_count >= 1);
                CHECK(p.scale_event_count >= 1);
                CHECK(!p.candidate_trace_dropped && !p.scale_event_dropped);

                // The decoded candidate.
                const zzt_qrcode_profile_candidate_t *decoded = nullptr;
                uint32_t decoded_index = 0;
                for (uint32_t i = 0; i < p.candidate_trace_count; ++i) {
                    if (p.candidates[i].decoded) {
                        decoded = &p.candidates[i];
                        decoded_index = i;
                        break;
                    }
                }
                CHECK(decoded != nullptr);
                CHECK(decoded->winning_binarizer >= 0 && decoded->winning_binarizer <= 3);

                if (mask == 0) {
                    // NN-SSD crops are always even.
                    CHECK(decoded->used_nn_detector == 1);
                    CHECK(decoded->crop_width % 2 == 0 && decoded->crop_height % 2 == 0);
                } else {
                    CHECK(decoded->used_nn_detector == 0);
                    CHECK(decoded->crop_x == 0 && decoded->crop_y == 0);
                    CHECK(decoded->crop_width == frame.w && decoded->crop_height == frame.h);
                }
                if (decoded->crop_width >= 640 && decoded->crop_height >= 640) {
                    CHECK(decoded->winning_scale == 0.5f && decoded->scale_attempts == 1);
                    bool saw_half = false;
                    for (uint32_t i = 0; i < p.scale_event_count; ++i) {
                        const auto &event = p.scale_events[i];
                        if (event.candidate_index != decoded_index) continue;
                        CHECK(event.scale == 0.5f && event.scale_mode == ZZT_PROFILE_SCALE_MODE_BILINEAR);
                        CHECK(event.binarizer_attempts == 1 && event.winning_binarizer == 0);
                        CHECK(event.decoded_count == 1);
                        saw_half = true;
                    }
                    CHECK(saw_half);
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 3. SSD bicubic resize + forward hooks
// ---------------------------------------------------------------------------

void check_f32_range(const ncnn::Mat &m, int expect_w, int expect_h) {
    CHECK(!m.empty());
    CHECK(m.w == expect_w && m.h == expect_h);
    const float *values = m.channel(0);
    const size_t total = static_cast<size_t>(expect_w) * static_cast<size_t>(expect_h);
    for (size_t i = 0; i < total; ++i) {
        CHECK(std::isfinite(values[i]));
        CHECK(values[i] >= 0.0f && values[i] <= 1.0f);
    }
}

void test_ssd_bicubic_and_forward_hooks() {
    // Non-identity resizes: only finiteness and range are pinned.
    for (Pattern kind : kAllPatterns) {
        auto src = make_pattern(256, 256, kind);
        const ncnn::Mat dst = ssd_resize_bicubic_gray_u8_to_f32(src.data(), 256, 256, 133, 97);
        check_f32_range(dst, 133, 97);
    }

    // Identity: exact binary32 multiplication by (1.f / 255.f).
    //
    // Production stores the product into float storage, so its output is the
    // exact product rounded (round-to-nearest) to binary32. The reference
    // must apply that same rounding before `==`; a bare `float * float`
    // expression does not guarantee it. On 32-bit x86 FLT_EVAL_METHOD == 2
    // (x87 80-bit evaluation, and GCC's -fexcess-precision=fast default for
    // GNU++ keeps excess precision even across float assignments), so the
    // unrounded reference can differ from the correctly stored float by
    // <1 binary32 ulp and fail spuriously, while ARM/SSE evaluate in
    // binary32 and pass. Hence:
    //   * an integer <= 255 (8 bits) times a binary32 value (24-bit
    //     significand) needs <= 31 significand bits, so the product formed
    //     in double (53 bits) is exact -- converting it to float is a single
    //     rounding of the exact product, never double rounding; and
    //   * storing that result through a volatile float forces the binary32
    //     rounding that production's store performs (the store cannot be
    //     elided or kept in an excess-precision register).
    // The reference is thus bit-identical to a hardware binary32 multiply
    // (SSE mulss / ARM fmuls / x87-rounded store), and `==` stays exact --
    // no tolerance, skip, or weakening.
    {
        constexpr double kInv255 = static_cast<double>(1.f / 255.f);
        for (Pattern kind : kAllPatterns) {
            auto src = make_pattern(256, 256, kind);
            const ncnn::Mat dst =
                ssd_resize_bicubic_gray_u8_to_f32(src.data(), 256, 256, 256, 256);
            CHECK(!dst.empty());
            const float *values = dst.channel(0);
            for (size_t i = 0; i < src.size(); ++i) {
                volatile float expected32 =
                    static_cast<float>(static_cast<double>(src[i]) * kInv255);
                CHECK(values[i] == expected32);
            }
        }
    }

    // 1920x1080 V1 QR -> 533x300, plus forward-hook parity with forward().
    std::vector<unsigned char> qr(1920u * 1080u, 255);
    render_qr_onto_canvas(qr, 1920, 1080, 1920, gray, kQrV1Hello, 21, 219, 279, 18, 4);
    const ncnn::Mat resized = ssd_resize_bicubic_gray_u8_to_f32(qr.data(), 1920, 1080, 533, 300);
    check_f32_range(resized, 533, 300);

    cv::wechat_qrcode::SSDDetector detector;
    CHECK(detector.init() == 0);
    cv::Mat img = gray_mat(qr, 1920, 1080);
    const std::vector<cv::Mat> boxes = detector.forward(img, 533, 300);
    CHECK(!boxes.empty());

    const auto detections = ssd_forward_from_f32(detector, resized, 1920, 1080);
    CHECK(detections.size() == boxes.size());
    for (size_t i = 0; i < boxes.size(); ++i) {
        const float *pt0 = boxes[i].ptr<float>(0);
        const float *pt1 = boxes[i].ptr<float>(1);
        const float *pt2 = boxes[i].ptr<float>(2);
        CHECK(detections[i].score > 1E-5f);
        CHECK(std::isfinite(detections[i].score));
        CHECK(detections[i].x0 == pt0[0]);  // exact, delta == 0.0f
        CHECK(detections[i].y0 == pt0[1]);
        CHECK(detections[i].x1 == pt2[0]);
        CHECK(detections[i].y1 == pt2[1]);
        CHECK(pt1[0] == pt2[0] && pt1[1] == pt0[1]);
    }
}

void bicubic_coeffs(double frac, double coeffs[4]) {
    const double a = -0.75;
    const double f0 = frac + 1.0;
    const double f2 = 1.0 - frac;
    coeffs[0] = a * f0 * f0 * f0 - 5.0 * a * f0 * f0 + 8.0 * a * f0 - 4.0 * a;
    coeffs[1] = (a + 2.0) * frac * frac * frac - (a + 3.0) * frac * frac + 1.0;
    coeffs[2] = (a + 2.0) * f2 * f2 * f2 - (a + 3.0) * f2 * f2 + 1.0;
    coeffs[3] = 1.0 - coeffs[0] - coeffs[1] - coeffs[2];
}

// Use exactly representable sample positions for the independent double-precision
// reference. Non-dyadic scales are checked for bitwise repeatability below.
void check_bicubic_parity(const unsigned char *src, int src_w, int src_h, int dst_w, int dst_h) {
    const ncnn::Mat dst = ssd_resize_bicubic_gray_u8_to_f32(src, src_w, src_h, dst_w, dst_h);
    check_f32_range(dst, dst_w, dst_h);
    const double scale_x = static_cast<double>(src_w) / static_cast<double>(dst_w);
    const double scale_y = static_cast<double>(src_h) / static_cast<double>(dst_h);
    const float *values = dst.channel(0);
    for (int dy = 0; dy < dst_h; ++dy) {
        const double fy = (dy + 0.5) * scale_y - 0.5;
        const int sy = static_cast<int>(std::floor(fy));
        double cy[4];
        bicubic_coeffs(fy - sy, cy);
        int yidx[4];
        for (int t = 0; t < 4; ++t) yidx[t] = std::clamp(sy - 1 + t, 0, src_h - 1);
        for (int dx = 0; dx < dst_w; ++dx) {
            const double fx = (dx + 0.5) * scale_x - 0.5;
            const int sx = static_cast<int>(std::floor(fx));
            double cx[4];
            bicubic_coeffs(fx - sx, cx);
            double acc = 0.0;
            for (int ty = 0; ty < 4; ++ty) {
                for (int tx = 0; tx < 4; ++tx) {
                    const int ix = std::clamp(sx - 1 + tx, 0, src_w - 1);
                    acc += cy[ty] * cx[tx] * src[yidx[ty] * src_w + ix];
                }
            }
            const double expected = std::clamp(acc * (1.0 / 255.0), 0.0, 1.0);
            CHECK(std::abs(values[dy * dst_w + dx] - expected) <= 1e-6);
        }
    }
}

void check_mat_bit_exact(const ncnn::Mat &a, const ncnn::Mat &b) {
    CHECK(!a.empty() && !b.empty());
    CHECK(a.w == b.w && a.h == b.h && a.c == b.c);
    CHECK(std::memcmp(a.data, b.data, static_cast<size_t>(a.w) * a.h * sizeof(float)) == 0);
}

void test_ssd_bicubic_reference_parity() {
    const int cases[][4] = {{256, 192, 128, 64}, {39, 31, 32, 16}, {9, 13, 16, 32},
                             {3, 2, 8, 4}, {2, 3, 4, 1}, {7, 5, 1, 1}, {1, 1, 8, 4}};
    for (const auto &[sw, sh, dw, dh] : cases) {
        for (auto kind : kAllPatterns) {
            auto pixels = make_pattern(sw, sh, kind);
            check_bicubic_parity(pixels.data(), sw, sh, dw, dh);
        }
    }
    for (unsigned char v : {0, 128, 255}) {
        const std::vector<unsigned char> flat(37 * 19, v);
        check_bicubic_parity(flat.data(), 37, 19, 32, 32);
    }
}

void test_ssd_bicubic_cache_isolation_and_concurrency() {
    struct Frame {
        int sw, sh, dw, dh;
        std::vector<unsigned char> pixels;
        ncnn::Mat resize() const {
            return ssd_resize_bicubic_gray_u8_to_f32(pixels.data(), sw, sh, dw, dh);
        }
    };
    const Frame frames[] = {
        {640, 480, 461, 346, make_pattern(640, 480, Pattern::Noise)},
        {640, 480, 461, 346, make_pattern(640, 480, Pattern::Noise, 123)},
        {640, 480, 320, 240, make_pattern(640, 480, Pattern::Noise)},
        {1920, 1080, 533, 300, make_pattern(1920, 1080, Pattern::Noise)},
        {3840, 2160, 533, 300, make_pattern(3840, 2160, Pattern::Noise)},
        {320, 320, 320, 320, make_pattern(320, 320, Pattern::Checker)},
        {4000, 8, 5000, 8, make_pattern(4000, 8, Pattern::Noise)},  // transient workspace
    };
    // Cold references: force a different plan before each resize. A saved
    // output must remain intact even when the next call has the same shape.
    std::vector<ncnn::Mat> expected;
    for (const auto &frame : frames) {
        const unsigned char zero = 0;
        ssd_resize_bicubic_gray_u8_to_f32(&zero, 1, 1, 2, 2);
        auto m = frame.resize();
        check_f32_range(m, frame.dw, frame.dh);
        expected.push_back(m.clone());
    }
    auto first = frames[0].resize();
    check_mat_bit_exact(frames[1].resize(), expected[1]);
    check_mat_bit_exact(first, expected[0]);
    for (int i : {0, 2, 0, 3, 4, 3, 5, 3, 6, 3}) check_mat_bit_exact(frames[i].resize(), expected[i]);

    cv::wechat_qrcode::SSDDetector ssd;
    CHECK(ssd.init() == 0);
    GrayFrame qr[] = {{1920, 1080, kQrV1Hello, 21}, {1280, 720, kQrV2Test, 25}};
    const auto forward = [&](int i) {
        auto &f = qr[i];
        return ssd.forward(gray_mat(f.pixels, f.w, f.h), 533, 300);
    };
    const std::vector<cv::Mat> boxes[] = {forward(0), forward(1)};
    CHECK(!boxes[0].empty() && !boxes[1].empty());
    std::array<std::future<void>, 4> workers;
    for (size_t t = 0; t < workers.size(); ++t) {
        workers[t] = std::async(std::launch::async, [&, t] {
            for (size_t k = 0; k < expected.size(); ++k) {
                const size_t i = (t + k) % expected.size();
                check_mat_bit_exact(frames[i].resize(), expected[i]);
                const int j = (t + k) % 2;
                const auto got = forward(j);
                CHECK(got.size() == boxes[j].size());
                for (size_t b = 0; b < got.size(); ++b)
                    CHECK(std::memcmp(got[b].data, boxes[j][b].data, 8 * sizeof(float)) == 0);
            }
        });
    }
    for (auto &worker : workers) worker.get();
}

// Full-image reference: no padding buffers, row reuse, tiling or tap grouping.
void check_gaussian(const std::vector<unsigned char> &pixels, int w, int h, int size, int bias) {
    const int radius = size / 2;
    const double sigma = 0.3 * (radius - 1) + 0.8;
    std::vector<double> weights(size);
    double norm = 0;
    for (int k = 0; k < size; ++k) {
        const double t = (k - radius) / sigma;
        weights[k] = std::exp(-0.5 * std::pow(t, 2));
        norm += weights[k];
    }
    for (double &weight : weights) weight /= norm;

    std::vector<double> rows(pixels.size());
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            double sum = 0;
            for (int k = 0; k < size; ++k)
                sum += pixels[y * w + std::clamp(x + k - radius, 0, w - 1)] * weights[k];
            rows[y * w + x] = sum;
        }
    }
    std::vector<unsigned char> got(pixels.size(), 0xff);
    adaptive_threshold_gaussian(pixels.data(), got.data(), h, w, size, bias);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            double sum = 0;
            for (int k = 0; k < size; ++k)
                sum += rows[std::clamp(y + radius - k, 0, h - 1) * w + x] * weights[k];
            CHECK(got[y * w + x] == (pixels[y * w + x] > sum - bias ? 0 : 1));
        }
    }
}

void test_gaussian_borders_and_concurrency() {
    const int shapes[][3] = {{1, 1, 3}, {1, 1, 11}, {40, 1, 9}, {1, 40, 9}, {60, 5, 11}, {5, 60, 11},
                             {255, 25, 25}, {256, 26, 25}, {257, 51, 25}, {320, 67, 31}, {512, 65, 63}};
    for (const auto &[w, h, size] : shapes) {
        check_gaussian(make_pattern(w, h, Pattern::Noise), w, h, size, w * h == 1 ? 10 : 0);
        check_gaussian(make_pattern(w, h, Pattern::Checker), w, h, size, -3);
        check_gaussian(make_pattern(w, h, Pattern::HorizontalRamp), w, h, size, 1);
        check_gaussian(make_pattern(w, h, Pattern::VerticalRamp), w, h, size, 1);
    }
    check_gaussian({0}, 1, 1, 3, 0);  // Equality is black, not white.
    check_gaussian({0, 0, 0}, 3, 1, 3, 0);
    // Odd widths just past the 256-wide SIMD tile (1-wide tail, two tiles plus
    // tail), with rows < K so the ring buffer never fills, at bias zero.
    check_gaussian(make_pattern(257, 3, Pattern::Noise), 257, 3, 31, 0);
    check_gaussian(make_pattern(513, 2, Pattern::Checker), 513, 2, 25, 0);
    check_gaussian(make_pattern(255, 4, Pattern::Noise), 255, 4, 31, 1);
    // Near-threshold: a lone impulse on a flat field straddles the threshold.
    {
        std::vector<unsigned char> impulse(257 * 3, 128);
        impulse[257 + 128] = 255;
        impulse[257 + 129] = 0;
        check_gaussian(impulse, 257, 3, 31, 0);
    }
    std::vector<unsigned char> dots(257 * 47, 255);
    dots[0] = dots.back() = 0;
    check_gaussian(dots, 257, 47, 31, 10);

    const int sizes[] = {80, 160, 320, 512, 80, 160, 320};
    std::array<std::future<void>, 3> workers;
    for (size_t t = 0; t < workers.size(); ++t) {
        workers[t] = std::async(std::launch::async, [&, t] {
            for (size_t i = 0; i < std::size(sizes); ++i) {
                const int side = sizes[(i + t) % std::size(sizes)];
                auto pixels = make_pattern(side, side, Pattern::Noise, static_cast<uint32_t>(17 * t + i + 1));
                check_gaussian(pixels, side, side, side / 10 + (side / 10) % 2 - 1, 10);
            }
        });
    }
    for (auto &worker : workers) worker.get();
}

void test_decode_log_reentrancy() {
    struct State {
        zzt_qrcode_detector_h detector;
        const GrayFrame &small, &large;
        bool fired = false;
        std::exception_ptr failure;
        static void ZZT_QRCODE_CALLBACK callback(const zzt_qrcode_log_event_t *event, void *user) noexcept {
            auto &s = *static_cast<State *>(user);
            if (s.fired || event->level != ZZT_QRCODE_LOG_LEVEL_VERBOSE) return;
            s.fired = true;
            try {
                check_gaussian(make_pattern(81, 57, Pattern::Noise), 81, 57, 7, 10);
                check_decode(s.detector, s.small, "ZZT-QRCODE-V2-TEST-001");
                check_decode(s.detector, s.large, "HELLO");
            } catch (...) {
                s.failure = std::current_exception();
            }
        }
    };
    Detector detector;
    GrayFrame small(1280, 720, kQrV2Test, 25), large(1920, 1080, kQrV1Hello, 21);
    State state{detector.handle, small, large};
    zzt_qrcode_log_sink_options_t options = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
    options.callback = State::callback;
    options.user_data = &state;
    options.min_level = ZZT_QRCODE_LOG_LEVEL_VERBOSE;
    struct SinkGuard {
        zzt_qrcode_log_sink_id_t id = 0;
        ~SinkGuard() { if (id) zzt_qrcode_remove_runtime_log_sink(id); }
    } guard;
    CHECK(zzt_qrcode_add_runtime_log_sink(&options, &guard.id) == ZZT_QRCODE_OK);
    check_decode(detector.handle, large, "HELLO");
    if (state.failure) std::rethrow_exception(state.failure);
    CHECK(state.fired);
}

// ---------------------------------------------------------------------------
// 4. SuperScale SR boundary + bicubic fallback
// ---------------------------------------------------------------------------

std::vector<unsigned char> make_gradient(int w, int h) {
    std::vector<unsigned char> pixels(static_cast<size_t>(w) * static_cast<size_t>(h), 0);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            pixels[static_cast<size_t>(y) * w + x] = static_cast<unsigned char>(32 + x + y / 4);
        }
    }
    return pixels;
}

void check_bicubic_monotonic(const cv::Mat &dst) {
    CHECK(!dst.empty());
    const int y = dst.rows / 2;
    const unsigned char *row = dst.data + static_cast<size_t>(y) * static_cast<size_t>(dst.cols);
    // Interior of a linear ramp stays monotonic under bicubic interpolation.
    for (int x = 3; x + 3 < dst.cols; ++x) {
        CHECK(row[x] <= row[x + 1]);
    }
    CHECK(row[dst.cols / 4] < row[(3 * dst.cols) / 4]);
}

// Evaluate the cubic polynomial at each sample rather than using phase tables.
// ncnn folds repeated border taps unless either axis is shorter than the kernel.
struct ReferenceTaps {
    int index[4];
    float weight[4];
};

std::vector<ReferenceTaps> reference_axis_2x(int size, bool fold) {
    std::vector<ReferenceTaps> axis(2 * size);
    for (int d = 0; d < 2 * size; ++d) {
        const double pos = (d + 0.5) / 2 - 0.5;
        const int base = static_cast<int>(std::floor(pos));
        double weights[4];
        bicubic_coeffs(pos - base, weights);
        auto &t = axis[d];
        for (int i = 0; i < 4; ++i) {
            t.index[i] = std::clamp(base + i - 1, 0, size - 1);
            t.weight[i] = static_cast<float>(weights[i]);
            if (fold && i && t.index[i] == t.index[i - 1]) {
                t.weight[i] += t.weight[i - 1];
                t.weight[i - 1] = 0;
            }
        }
    }
    return axis;
}

void check_bicubic_2x(cv::wechat_qrcode::SuperScale &scaler, int w, int h,
                      std::vector<unsigned char> pixels) {
    const bool fold = w >= 4 && h >= 4;
    const auto xs = reference_axis_2x(w, fold);
    const auto ys = reference_axis_2x(h, fold);
    std::vector<unsigned char> expected(4 * w * h);
    for (int y = 0; y < 2 * h; ++y) {
        for (int x = 0; x < 2 * w; ++x) {
            float sum = 0;
            for (int i = 0; i < 4; ++i) {
                const auto *row = pixels.data() + ys[y].index[i] * w;
                float horizontal = 0;
                for (int j = 0; j < 4; ++j)
                    horizontal += row[xs[x].index[j]] * xs[x].weight[j];
                sum += horizontal * ys[y].weight[i];
            }
            expected[y * 2 * w + x] = static_cast<unsigned char>(std::clamp(sum, 0.f, 255.f));
        }
    }
    const auto dst = scaler.processImageScale(gray_mat(pixels, w, h), 2.f, false);
    CHECK(!dst.empty() && dst.cols == 2 * w && dst.rows == 2 * h && dst.channels() == 1);
    CHECK(std::memcmp(dst.data, expected.data(), expected.size()) == 0);
}

void test_bicubic_2x_parity_and_concurrency() {
    cv::wechat_qrcode::SuperScale scaler;
    const int sizes[][2] = {{1, 1}, {2, 2}, {3, 3}, {1, 5}, {5, 1}, {3, 11}, {11, 3}, {4, 4},
                            {7, 19}, {32, 24}, {160, 160}, {163, 159}, {255, 64}, {256, 64},
                            {257, 64}, {318, 160}, {320, 240}, {512, 64}};
    for (const auto &[w, h] : sizes) {
        for (auto kind : kAllPatterns)
            check_bicubic_2x(scaler, w, h, make_pattern(w, h, kind));
        for (unsigned char v : {0, 255})
            check_bicubic_2x(scaler, w, h, std::vector<unsigned char>(w * h, v));
    }
    std::vector<unsigned char> qr(145 * 145, 255);
    render_qr_onto_canvas(qr, 145, 145, 145, gray, kQrV1Hello, 21, 0, 0, 5, 4);
    check_bicubic_2x(scaler, 145, 145, std::move(qr));
    // A vertical partial sum overshoots 256; exact fixed-point arithmetic
    // would truncate the center sample one gray level below binary32.
    check_bicubic_2x(scaler, 4, 4, {255, 0, 1, 255, 0, 255, 255, 0,
                                    214, 0, 7, 253, 242, 254, 0, 254});

    std::array<std::future<void>, 4> workers;
    for (size_t i = 0; i < workers.size(); ++i) {
        workers[i] = std::async(std::launch::async, [&, i] {
            for (int w : {256, 257, 255, 318})
                check_bicubic_2x(scaler, w, 47, make_pattern(w, 47, Pattern::Noise, 1u + static_cast<uint32_t>(i)));
        });
    }
    for (auto &worker : workers) worker.get();
}

void test_superscale_sr_boundary_and_bicubic_fallback() {
    cv::wechat_qrcode::SuperScale scaler;
    CHECK(scaler.init() == 0);

    {  // sqrt(162*158) = 159.99 < 160 -> SR: 2w-1 x 2h-1.
        auto src = make_gradient(162, 158);
        cv::Mat src_img = gray_mat(src, 162, 158);
        const cv::Mat dst = scaler.processImageScale(src_img, 2.0f, true);
        CHECK(!dst.empty());
        CHECK(dst.cols == 323 && dst.rows == 315);
    }
    {  // sqrt(160*160) = 160.0, not < 160 -> bicubic.
        auto src = make_gradient(160, 160);
        cv::Mat src_img = gray_mat(src, 160, 160);
        const cv::Mat dst = scaler.processImageScale(src_img, 2.0f, true);
        CHECK(!dst.empty());
        CHECK(dst.cols == 320 && dst.rows == 320);
        check_bicubic_monotonic(dst);
    }
    {  // sqrt(163*159) = 160.99 > 160 -> bicubic.
        auto src = make_gradient(163, 159);
        cv::Mat src_img = gray_mat(src, 163, 159);
        const cv::Mat dst = scaler.processImageScale(src_img, 2.0f, true);
        CHECK(!dst.empty());
        CHECK(dst.cols == 326 && dst.rows == 318);
        check_bicubic_monotonic(dst);
    }
}

// ---------------------------------------------------------------------------
// 5. Small-kernel adaptive Gaussian threshold
// ---------------------------------------------------------------------------

void test_adaptive_threshold_small_kernels() {
    const int widths[] = {36, 56, 76, 96, 116};
    const int kernels[] = {3, 5, 7, 9, 11};
    for (size_t wi = 0; wi < 5; ++wi) {
        const int w = widths[wi];
        const int h = w;
        const int bs = kernels[wi];
        const size_t total = static_cast<size_t>(w) * static_cast<size_t>(h);
        std::vector<unsigned char> out(total, 0xFF);

        // Flat gray -> all 0 (constant image is brighter than mean - bias).
        {
            std::vector<unsigned char> flat(total, 128);
            adaptive_threshold_gaussian(flat.data(), out.data(), h, w, bs, 10);
            for (unsigned char v : out) CHECK(v == 0);
        }

        // 2x2 dark square on bright surround: the dark pixels are pulled up
        // by their white neighbours yet still read as dark (1); every bright
        // pixel reads as light (0).
        {
            std::vector<unsigned char> img(total, 255);
            const int dx = w / 2 - 1;
            const int dy = h / 2 - 1;
            for (int yy = dy; yy < dy + 2; ++yy) {
                for (int xx = dx; xx < dx + 2; ++xx) {
                    img[static_cast<size_t>(yy) * static_cast<size_t>(w) + static_cast<size_t>(xx)] = 0;
                }
            }
            adaptive_threshold_gaussian(img.data(), out.data(), h, w, bs, 10);
            for (size_t i = 0; i < total; ++i) {
                CHECK(out[i] == (img[i] == 0 ? 1 : 0));
            }
        }

        // Low-contrast noise and QR against the full-image reference.
        for (bool use_qr : {false, true}) {
            auto img = make_pattern(w, h, Pattern::Noise);
            if (use_qr) {
                const int module = w / 29, offset = (w - 29 * module) / 2;
                render_qr_onto_canvas(img, w, h, w, gray, kQrV1Hello, 21, offset, offset, module, 4);
            }
            for (auto &pixel : img) pixel = static_cast<unsigned char>(104 + (pixel >> 2));
            check_gaussian(img, w, h, bs, 10);
        }
    }
}

// ---------------------------------------------------------------------------
// 6. Colored QR grayscale conversion
// ---------------------------------------------------------------------------

struct Rgb {
    unsigned char r, g, b;
};

void write_colored_pixel(unsigned char *px, zzt_qrcode_pixel_format_t format, Rgb c) {
    switch (format) {
        case ZZT_QRCODE_PIXEL_RGB:
            px[0] = c.r; px[1] = c.g; px[2] = c.b;
            break;
        case ZZT_QRCODE_PIXEL_BGR:
            px[0] = c.b; px[1] = c.g; px[2] = c.r;
            break;
        case ZZT_QRCODE_PIXEL_RGBA:
            px[0] = c.r; px[1] = c.g; px[2] = c.b; px[3] = 255;
            break;
        case ZZT_QRCODE_PIXEL_BGRA:
            px[0] = c.b; px[1] = c.g; px[2] = c.r; px[3] = 255;
            break;
        case ZZT_QRCODE_PIXEL_ARGB:
            px[0] = 255; px[1] = c.r; px[2] = c.g; px[3] = c.b;
            break;
        case ZZT_QRCODE_PIXEL_ABGR:
            px[0] = 255; px[1] = c.b; px[2] = c.g; px[3] = c.r;
            break;
        default:
            px[0] = px[1] = px[2] = 0;
            break;
    }
}

void test_colored_qr_grayscale_conversion() {
    // Pin the exact (R*77 + G*150 + B*29) >> 8 conversion.
    {
        const unsigned char rgb[] = {0, 0, 0,        255, 255, 255, 128, 128, 128,
                                     255, 0, 0,      0, 255, 0,     0, 0, 255};
        const unsigned char expect[] = {0, 255, 128, 76, 149, 28};
        unsigned char out[6] = {0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};
        convert_rgb_to_gray_u8(rgb, 6, 1, out);
        CHECK(std::memcmp(out, expect, sizeof(expect)) == 0);
    }

    struct ColorPair {
        Rgb dark;
        Rgb light;
    };
    const ColorPair pairs[] = {
        {{10, 20, 180}, {250, 240, 40}},    // dark blue on yellow
        {{180, 10, 10}, {40, 245, 245}},    // dark red on cyan
        {{10, 120, 20}, {245, 80, 245}},    // dark green on magenta
    };
    const zzt_qrcode_pixel_format_t formats[] = {ZZT_QRCODE_PIXEL_RGB, ZZT_QRCODE_PIXEL_BGR,
                                                 ZZT_QRCODE_PIXEL_RGBA, ZZT_QRCODE_PIXEL_BGRA,
                                                 ZZT_QRCODE_PIXEL_ARGB, ZZT_QRCODE_PIXEL_ABGR};

    Detector detector;
    const int canvas = 384;
    const int module = 10;
    const int quiet = 4;
    const int dim = 21;
    const int box = (dim + 2 * quiet) * module;  // 290
    const int offset = (canvas - box) / 2;       // 47
    const float origin = static_cast<float>(offset + quiet * module);
    const float finder_lo = origin + 3.5f * static_cast<float>(module);
    const float finder_hi = origin + (dim - 4 + 0.5f) * static_cast<float>(module);
    const float tolerance = static_cast<float>(module);

    for (const auto &pair : pairs) {
        for (zzt_qrcode_pixel_format_t format : formats) {
            const int bpp = bytes_per_pixel(format);
            for (int order = 0; order < 2; ++order) {
                const bool bottom_up = order == 1;
                std::vector<unsigned char> buffer(
                    static_cast<size_t>(canvas) * static_cast<size_t>(canvas) *
                        static_cast<size_t>(bpp),
                    0);
                std::vector<unsigned char> mask(canvas * canvas, 255);
                render_qr_onto_canvas(mask, canvas, canvas, canvas, gray, kQrV1Hello, dim,
                                      offset, offset, module, quiet, false, false, bottom_up);
                for (size_t i = 0; i < mask.size(); ++i)
                    write_colored_pixel(buffer.data() + i * bpp, format, mask[i] ? pair.light : pair.dark);

                Result result;
                const zzt_qrcode_row_order_t row_order =
                    bottom_up ? ZZT_QRCODE_ROW_ORDER_BOTTOM_UP : ZZT_QRCODE_ROW_ORDER_TOP_DOWN;
                CHECK(zzt_qrcode_detect_and_decode_pixels_ex(detector.handle, buffer.data(), format,
                                                             canvas, canvas, 0, row_order,
                                                             &result.handle) == ZZT_QRCODE_OK);
                CHECK(result.size() == 1);
                CHECK(result.text(0) == "HELLO");

                const auto pts = result.points(0);
                CHECK(pts.size() == 6);
                // Order: bottomLeft, topLeft, topRight finder centres.
                CHECK(std::abs(pts[0] - finder_lo) <= tolerance);
                CHECK(std::abs(pts[1] - finder_hi) <= tolerance);
                CHECK(std::abs(pts[2] - finder_lo) <= tolerance);
                CHECK(std::abs(pts[3] - finder_lo) <= tolerance);
                CHECK(std::abs(pts[4] - finder_hi) <= tolerance);
                CHECK(std::abs(pts[5] - finder_lo) <= tolerance);
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 7. ImgSource compact storage, crops, and snapshot independence
// ---------------------------------------------------------------------------

void test_imgsource_storage_and_crop() {
    using ImgSource = cv::wechat_qrcode::ImgSource;
    const char kData[] = "ABCDEFGH" "IJKLMNOP" "QRSTUVWX" "YZabcdef" "ghijklmn";
    const auto *letters = reinterpret_cast<const unsigned char *>(kData);
    constexpr int kW = 8, kH = 5;
    const std::initializer_list<const char *> kRows = {"ABCDEFGH", "IJKLMNOP", "QRSTUVWX", "YZabcdef", "ghijklmn"};
    const auto check_rows = [](const zxing::LuminanceSource &s, std::initializer_list<const char *> rows) {
        const int w = s.getWidth(), h = s.getHeight();
        CHECK(h == static_cast<int>(rows.size()));
        const auto matrix = s.getMatrix();
        CHECK(matrix && matrix->size() == w * h);
        const auto bytes = s.getByteMatrix();
        CHECK(!bytes.empty() && bytes->getWidth() == w && bytes->getHeight() == h);
        zxing::ErrorHandler err;
        int y = 0;
        for (const char *row : rows) {
            CHECK(std::strlen(row) == static_cast<size_t>(w));
            CHECK(std::memcmp(matrix->data() + y * w, row, static_cast<size_t>(w)) == 0);
            CHECK(std::memcmp(bytes->bytes + y * w, row, static_cast<size_t>(w)) == 0);
            const auto got = s.getRow(y, zxing::ArrayRef<char>(), err);
            CHECK(got && got->size() == w && std::memcmp(got->data(), row, static_cast<size_t>(w)) == 0);
            ++y;
        }
    };

    auto src = ImgSource::create(letters, kW, kH);
    CHECK(src != nullptr);
    check_rows(*src, kRows);

    zxing::ErrorHandler err;
    for (int size : {0, kW - 1}) {
        auto row = src->getRow(1, zxing::ArrayRef<char>(size), err);
        CHECK(!err.ErrCode() && row && row->size() == kW && std::memcmp(row->data(), "IJKLMNOP", kW) == 0);
    }
    zxing::ArrayRef<char> big(kW + 3);
    for (int i = 0; i < big->size(); ++i) big[i] = '?';
    const auto wide = src->getRow(2, big, err);
    CHECK(wide && wide->data() == big->data() && std::memcmp(wide->data(), "QRSTUVWX", kW) == 0);
    CHECK(big[kW] == '?' && big[kW + 2] == '?');  // Oversized scratch tail untouched.
    for (int bad_y : {-1, kH}) {
        zxing::ErrorHandler row_err;
        CHECK(!src->getRow(bad_y, zxing::ArrayRef<char>(), row_err));
        CHECK(row_err.ErrCode() != 0);
    }
    {  // operator std::string(): luminance bands map to '#', '+', '.', ' '.
        const unsigned char px[] = {0, 64, 128, 255, 255, 128, 64, 0};
        const auto s = ImgSource::create(px, 4, 2);
        const zxing::LuminanceSource &base = *s;
        CHECK(static_cast<std::string>(base) == "#+. \n .+#\n");
    }

    CHECK(src->isCropSupported());
    const auto parent = src->crop(2, 1, 4, 3, err);
    CHECK(!parent.empty());
    check_rows(*parent, {"KLMN", "STUV", "abcd"});
    const auto nested = parent->crop(1, 1, 2, 2, err);
    CHECK(!nested.empty());
    check_rows(*nested, {"TU", "bc"});
    const auto full_width = src->crop(0, 2, kW, 2, err);
    CHECK(!full_width.empty());
    check_rows(*full_width, {"QRSTUVWX", "YZabcdef"});
    {  // Outside parent (3+2 > 4) but inside original (2+3+2 <= 8): must fail.
        zxing::ErrorHandler nerr;
        CHECK(parent->crop(3, 0, 2, 1, nerr).empty());
        CHECK(nerr.ErrCode() != 0);
    }
    for (const auto &bad : std::initializer_list<std::array<int, 4>>{
             {-1, 0, 1, 1}, {0, -1, 1, 1}, {0, 0, 0, 1}, {0, 0, 1, 0}, {0, 0, -2, 1},
             {7, 0, 2, 1}, {0, 4, 1, 2}, {INT_MAX, 0, 1, 1}, {0, 0, INT_MAX, 1}, {1, 0, INT_MAX, INT_MAX}}) {
        zxing::ErrorHandler berr;
        CHECK(src->crop(bad[0], bad[1], bad[2], bad[3], berr).empty());
        CHECK(berr.ErrCode() != 0);
    }

    {  // Invalid direct construction: non-null object, 0x0, empty matrix/ByteMatrix.
        ImgSource bad(nullptr, 4, 4);
        CHECK(bad.getWidth() == 0 && bad.getHeight() == 0 && !bad.getMatrix() && bad.getByteMatrix().empty());
        ImgSource overflow(letters, INT_MAX, 2);  // Overflow-safe area check.
        CHECK(overflow.getWidth() == 0 && overflow.getHeight() == 0 && !overflow.getMatrix());
        zxing::ErrorHandler berr;
        ImgSource bad_crop(letters, kW, kH, 6, 0, 3, 1, berr);
        CHECK(bad_crop.getWidth() == 0 && bad_crop.getHeight() == 0 && !bad_crop.getMatrix());
        CHECK(bad_crop.getByteMatrix().empty());
        CHECK(berr.ErrCode() != 0);
    }

    {  // Caller mutation after construction must not leak into the snapshot.
        unsigned char buf[kW * kH];
        std::memcpy(buf, letters, sizeof(buf));
        auto owned = ImgSource::create(buf, kW, kH);
        std::memset(buf, 'z', sizeof(buf));
        check_rows(*owned, kRows);
    }
    zxing::Ref<zxing::LuminanceSource> orphan;
    {
        std::vector<unsigned char> tmp(letters, letters + kW * kH);
        auto owned = ImgSource::create(tmp.data(), kW, kH);
        orphan = owned->crop(2, 1, 4, 3, err);
    }  // Caller buffer and parent destroyed; compact copies must stay valid.
    CHECK(!orphan.empty());
    check_rows(*orphan, {"KLMN", "STUV", "abcd"});

    // A caller passing the whole matrix as scratch must not overwrite the first row.
    auto aliased = src->getRow(1, src->getMatrix(), err);
    CHECK(aliased && std::memcmp(aliased->data(), "IJKLMNOP", kW) == 0);
    check_rows(*src, kRows);

    CHECK(!src->isRotateSupported());
    zxing::ErrorHandler rerr;
    CHECK(src->rotateCounterClockwise(rerr).empty() && rerr.ErrCode() != 0);
    {  // 32x32 bimodal image through GlobalHistogramBinarizer (getRow-driven).
        std::vector<unsigned char> bimodal(32 * 32);
        for (int i = 0; i < 32 * 32; ++i) bimodal[i] = (i % 32 < 16) ? 0 : 255;
        auto s = ImgSource::create(bimodal.data(), 32, 32);
        zxing::GlobalHistogramBinarizer binarizer(s);
        zxing::ErrorHandler berr;
        const auto black = binarizer.getBlackMatrix(berr);
        CHECK(!black.empty() && berr.ErrCode() == 0);
        CHECK(black->getWidth() == 32 && black->getHeight() == 32);
        for (int y = 0; y < 32; ++y)
            for (int x = 0; x < 32; ++x) CHECK(black->get(x, y) == (x < 16 ? 1 : 0));
    }
}

// Exercise a source whose returned pixels live only as long as the returned handle.
class MaterializedSource : public cv::wechat_qrcode::ImgSource {
    int length_;

public:
    MaterializedSource(const unsigned char *pixels, int length)
        : ImgSource(pixels, 40, 40), length_(length) {}

    zxing::ArrayRef<char> getMatrix() const override {
        if (length_ == 0) return zxing::ArrayRef<char>();
        return zxing::ArrayRef<char>(ImgSource::getMatrix()->data(), length_);
    }
};

void test_small_size_fallback_and_binarizer_immutability() {
    using namespace cv::wechat_qrcode;
    auto pixels = make_pattern(40, 40, Pattern::Checker);
    for (int length : {0, 1599, 1600}) {
        zxing::Ref<zxing::LuminanceSource> source(new MaterializedSource(pixels.data(), length));
        zxing::AdaptiveThresholdMeanBinarizer adaptive(source);
        zxing::ErrorHandler err;
        auto bits = adaptive.getBlackMatrix(err);
        if (length < 1600) {
            CHECK(err.ErrCode() != 0 && bits.empty());
            err.Reset();
            CHECK(adaptive.getBlackRow(0, zxing::Ref<zxing::BitArray>(), err).empty());
            CHECK(err.ErrCode() != 0);
        } else {
            CHECK(!err.ErrCode() && bits);
            for (int i = 0; i < length; ++i) CHECK(bits->getPtr()[i] == (pixels[i] == 0));
        }
    }

    // The base implementation can return an empty matrix without setting an error.
    {
        zxing::Binarizer empty(ImgSource::create(pixels.data(), 40, 40));
        zxing::ErrorHandler err;
        CHECK(empty.getBlackRow(0, zxing::Ref<zxing::BitArray>(), err).empty());
    }

    const int sizes[][2] = {{20, 20}, {21, 21}, {24, 24}, {25, 25}, {26, 40}, {27, 25}, {28, 31},
                            {29, 29}, {29, 100}, {29, 24}, {30, 25}, {30, 30},
                            {39, 39}, {40, 40}, {41, 41}, {24, 100}, {100, 24}, {39, 100}, {100, 39}};
    for (const auto &[w, h] : sizes) {
        auto input = make_pattern(w, h, Pattern::Checker);
        auto source = ImgSource::create(input.data(), w, h);
        BinarizerMgr manager;
        for (int attempt = 0; attempt < 4; ++attempt) {
            auto bin = manager.Binarize(source);
            zxing::ErrorHandler err;
            auto bits = bin->getBlackMatrix(err);
            CHECK(std::memcmp(source->getMatrix()->data(), input.data(), input.size()) == 0);
            const int method = manager.GetCurBinarizer();
            if (method == BinarizerMgr::AdaptiveThreshold && w >= 25 && w < 30 && h >= 25) {
                CHECK(err.ErrCode() != 0 && bits.empty());
                err.Reset();
                CHECK(bin->getBlackRow(0, zxing::Ref<zxing::BitArray>(), err).empty() && err.ErrCode() != 0);

                // The failed fourth attempt must still be a normal decode miss.
                DecoderMgr decoder;
                std::vector<std::string> texts;
                std::vector<std::vector<cv::Point2f>> points;
                CHECK(decoder.decodeImage(gray_mat(input, w, h), false, texts, points) == -1);
                CHECK(texts.empty() && points.empty());
            } else {
                CHECK(!err.ErrCode() && bits && bits->getWidth() == w && bits->getHeight() == h);
                if (method == BinarizerMgr::Hybrid || method == BinarizerMgr::AdaptiveThreshold) {
                    for (int i = 0; i < w * h; ++i) CHECK(bits->getPtr()[i] == (input[i] == 0));
                }
            }
            manager.SwitchBinarizer();
        }
    }

    for (int side : {20, 29, 35, 39, 40}) {
        GrayFrame frame(side, side, kQrV1Hello, 21);
        DecoderMgr decoder;
        std::vector<std::string> texts;
        std::vector<std::vector<cv::Point2f>> points;
        int status = decoder.decodeImage(gray_mat(frame.pixels, side, side), false, texts, points);
        if (side == 20) {
            CHECK(status == -1 && texts.empty() && points.empty());
        } else {
            CHECK(status == 0 && texts.size() == 1 && texts[0] == "HELLO");
            CHECK(decoder.lastBinarizer() == BinarizerMgr::Hybrid);
        }
    }
}

void test_fast_window_and_inversion() {
    using namespace cv::wechat_qrcode;

    // --- FastWindowBinarizer: parity vs independent 6x6 integral reference ---
    // Block (ai,aj) averages the window [top,bottom)x[left,right) recomputed by
    // brute force; pixels outside the aw*6 x ah*6 block grid stay 0.
    auto fast_window_ref = [](const std::vector<unsigned char> &src, int w, int h) {
        constexpr int kBlock = 6;
        const int r = static_cast<int>(std::min(w, h) * 0.13f / kBlock / 2 + 1);
        std::vector<unsigned char> want(w * h, 0);
        for (int ai = 0, ah = h / kBlock; ai < ah; ++ai) {
            const int top = std::max(0, (ai - r + 1) * kBlock);
            const int bottom = std::min(h, (ai + r) * kBlock);
            for (int aj = 0, aw = w / kBlock; aj < aw; ++aj) {
                const int left = std::max(0, (aj - r + 1) * kBlock);
                const int right = std::min(w, (aj + r) * kBlock);
                int sum = 0;
                for (int y = top; y < bottom; ++y)
                    for (int x = left; x < right; ++x) sum += src[y * w + x];
                const int avg = sum / ((bottom - top) * (right - left));
                for (int y = ai * kBlock; y < (ai + 1) * kBlock; ++y)
                    for (int x = aj * kBlock; x < (aj + 1) * kBlock; ++x)
                        want[y * w + x] = src[y * w + x] < avg;
            }
        }
        return want;
    };
    const int sizes[][2] = {{37, 41}, {43, 59}, {100, 73}, {127, 129},
                            {256, 256}, {20, 20}, {24, 100}, {100, 24}};
    for (const auto &[w, h] : sizes) {
        const auto check = [&](const std::vector<unsigned char> &pixels) {
            auto source = ImgSource::create(pixels.data(), w, h);
            zxing::FastWindowBinarizer bin(source);
            zxing::ErrorHandler err;
            CHECK(bin.getInvertedMatrix(err).empty());
            const auto bits = bin.getBlackMatrix(err);
            CHECK(!err.ErrCode() && bits && bits->getWidth() == w && bits->getHeight() == h);
            const auto want = fast_window_ref(pixels, w, h);
            const auto inverted = bin.getInvertedMatrix(err);
            CHECK(!err.ErrCode() && inverted && inverted->getWidth() == w && inverted->getHeight() == h);
            CHECK(bin.getInvertedMatrix(err)->getPtr() == inverted->getPtr());
            zxing::BitMatrix copy(1, err);
            copy.copyOf(bits, err);
            CHECK(!err.ErrCode() && copy.getWidth() == w && copy.getHeight() == h);
            copy.flipAll();
            for (size_t i = 0; i < want.size(); ++i) {
                CHECK(inverted->getPtr()[i] == !want[i]);
                CHECK(copy.getPtr()[i] == !want[i]);
            }
            CHECK(std::memcmp(bits->getPtr(), want.data(), want.size()) == 0);
            CHECK(std::memcmp(source->getMatrix()->data(), pixels.data(), pixels.size()) == 0);
        };
        check(std::vector<unsigned char>(w * h, 0));
        check(std::vector<unsigned char>(w * h, 255));
        check(make_pattern(w, h, Pattern::Checker));
        check(make_pattern(w, h, Pattern::Noise));
        check(GrayFrame(w, h, kQrV1Hello, 21).pixels);
    }

    // --- DecoderMgr end-to-end: black-on-white and inverted white-on-black V1/V2 ---
    // Inverted cases decode through QRCodeReader's getInvertedMatrix fallback,
    // with no SSD involvement (use_nn_detector=false).
    auto decode_qr = [](const char *const *matrix, int dim, const char *expected, bool inverted) {
        constexpr int side = 192;
        GrayFrame frame(side, side, matrix, dim);
        if (inverted)
            for (auto &p : frame.pixels) p = static_cast<unsigned char>(255 - p);
        DecoderMgr decoder;
        std::vector<std::string> texts;
        std::vector<std::vector<cv::Point2f>> points;
        CHECK(decoder.decodeImage(gray_mat(frame.pixels, side, side), false, texts, points) == 0);
        CHECK(texts.size() == 1 && texts[0] == expected && points.size() == 1);
    };
    decode_qr(kQrV1Hello, 21, "HELLO", false);
    decode_qr(kQrV1Hello, 21, "HELLO", true);
    decode_qr(kQrV2Test, 25, "ZZT-QRCODE-V2-TEST-001", false);
    decode_qr(kQrV2Test, 25, "ZZT-QRCODE-V2-TEST-001", true);
}

zxing::Ref<zxing::BitMatrix> make_matrix(int w, int h, const std::vector<unsigned char> &bits) {
    zxing::ErrorHandler err;
    zxing::Ref<zxing::BitMatrix> m(new zxing::BitMatrix(w, h, err));
    CHECK(!err.ErrCode() && bits.size() == static_cast<size_t>(w * h));
    std::memcpy(m->getPtr(), bits.data(), bits.size());
    return m;
}

void test_row_counters() {
    auto check_row = [](zxing::BitMatrix &bm, int y, const std::vector<int> &counters,
                        const std::vector<int> &offsets) {
        CHECK(bm.getRowCounterOffsetEnd(y) == static_cast<int>(counters.size()));
        const auto *rec = bm.getRowRecords(y);
        const auto *off = bm.getRowRecordsOffset(y);
        int sum = 0;
        for (size_t i = 0; i < counters.size(); ++i) {
            CHECK(rec[i] == counters[i] && off[i] == offsets[i]);
            sum += counters[i];
        }
        CHECK(sum == bm.getWidth());
        CHECK(bm.getRowFirstIsWhite(y) == (bm.get(0, y) == 0));
        CHECK(bm.getRowLastIsWhite(y) == (bm.get(bm.getWidth() - 1, y) == 0));
    };
    {
        // Rows: all-white, all-black, alternating 0/1, finder 1:1:3:1:1, alternating 1/0, all-white.
        auto bm = make_matrix(7, 6, {0, 0, 0, 0, 0, 0, 0,  1, 1, 1, 1, 1, 1, 1,
                                     0, 1, 0, 1, 0, 1, 0,  1, 0, 1, 1, 1, 0, 1,
                                     1, 0, 1, 0, 1, 0, 1,  0, 0, 0, 0, 0, 0, 0});
        bm->initRowCounters();
        check_row(*bm, 3, {1, 1, 3, 1, 1}, {0, 1, 2, 5, 6});  // queried first: rows 0-2 still lazy
        const auto *finder_rec = bm->getRowRecords(3);
        check_row(*bm, 5, {7}, {0});
        check_row(*bm, 0, {7}, {0});
        check_row(*bm, 4, {1, 1, 1, 1, 1, 1, 1}, {0, 1, 2, 3, 4, 5, 6});
        check_row(*bm, 1, {7}, {0});
        check_row(*bm, 2, {1, 1, 1, 1, 1, 1, 1}, {0, 1, 2, 3, 4, 5, 6});
        CHECK(bm->getRowRecords(3) == finder_rec);  // repeated query: cached, runs not recomputed
        check_row(*bm, 3, {1, 1, 3, 1, 1}, {0, 1, 2, 5, 6});
    }
    {
        auto bm = make_matrix(1, 3, {0, 1, 1});  // width=1 rows
        bm->initRowCounters();
        check_row(*bm, 0, {1}, {0});
        check_row(*bm, 2, {1}, {0});
        check_row(*bm, 1, {1}, {0});
        CHECK(bm->getRowFirstIsWhite(0) && bm->getRowLastIsWhite(0));
        CHECK(!bm->getRowFirstIsWhite(1) && !bm->getRowLastIsWhite(1));
    }
}

void test_connected_components() {
    auto check_comp = [](zxing::UnicomBlock &ub, int y, int x, int index, int size,
                         int min_y, int min_x, int max_y, int max_x) {
        CHECK(ub.GetUnicomBlockIndex(y, x) == index);
        CHECK(ub.GetUnicomBlockSize(y, x) == size);  // historical pixel count + 1
        int got_min_y = -1, got_min_x = -1, got_max_y = -1, got_max_x = -1;
        CHECK(ub.GetMinPoint(y, x, got_min_y, got_min_x) == 0 && got_min_y == min_y && got_min_x == min_x);
        CHECK(ub.GetMaxPoint(y, x, got_max_y, got_max_x) == 0 && got_max_y == max_y && got_max_x == max_x);
    };
    {
        auto mat_a = make_matrix(5, 4, {1, 1, 0, 0, 1,  1, 0, 0, 0, 1,
                                       0, 0, 1, 1, 0,  0, 0, 1, 0, 0});
        auto mat_zero = make_matrix(5, 4, std::vector<unsigned char>(5 * 4, 0));
        zxing::UnicomBlock ub(4, 5);
        ub.Init();
        for (int cycle = 0; cycle < 12; ++cycle) {  // >10 Reset cycles, alternating matrices
            ub.Reset(cycle % 2 == 0 ? mat_a : mat_zero);
            if (cycle % 2 == 0) {
                check_comp(ub, 0, 0, 1, 4, 0, 0, 1, 1);
                CHECK(ub.GetUnicomBlockIndex(1, 0) == 1 && ub.GetUnicomBlockSize(1, 0) == 4);
                check_comp(ub, 0, 4, 2, 3, 0, 4, 1, 4);
                check_comp(ub, 0, 2, 3, 10, 0, 0, 3, 3);
                check_comp(ub, 2, 2, 4, 4, 2, 2, 3, 3);
                check_comp(ub, 2, 4, 5, 4, 2, 3, 3, 4);
            } else {
                check_comp(ub, 2, 2, 1, 21, 0, 0, 3, 4);
            }
        }
        ub.Reset(mat_a);
        int lo_y = 0, lo_x = 0;
        CHECK(ub.GetUnicomBlockIndex(4, 0) == 0 && ub.GetUnicomBlockIndex(0, 5) == 0);
        CHECK(ub.GetUnicomBlockSize(4, 0) == 0 && ub.GetUnicomBlockSize(0, 5) == 0);
        CHECK(ub.GetMinPoint(4, 0, lo_y, lo_x) == -1 && ub.GetMaxPoint(0, 5, lo_y, lo_x) == -1);
    }
    {
        // 260x260 checkerboard: 67600 isolated components; the ushort index wraps past 65535.
        std::vector<unsigned char> checker(260 * 260);
        for (int y = 0; y < 260; ++y)
            for (int x = 0; x < 260; ++x)
                checker[y * 260 + x] = (x + y) & 1;
        auto big = make_matrix(260, 260, checker);
        zxing::UnicomBlock ub(260, 260);
        ub.Init();
        ub.Reset(big);
        for (int y = 0; y < 260; ++y)
            for (int x = 0; x < 260; ++x) {
                const int n = y * 260 + x + 1;
                CHECK(ub.GetUnicomBlockIndex(y, x) == static_cast<unsigned short>(n));
            }
        CHECK(ub.GetUnicomBlockSize(0, 0) == 2 && ub.GetUnicomBlockSize(259, 259) == 2);
        int lo_y = -1, lo_x = -1, hi_y = -1, hi_x = -1;
        CHECK(ub.GetMinPoint(259, 259, lo_y, lo_x) == 0 && lo_y == 259 && lo_x == 259);
        CHECK(ub.GetMaxPoint(259, 259, hi_y, hi_x) == 0 && hi_y == 259 && hi_x == 259);
        // Visit the complement in reverse order, including inverse ID 65536
        // (public ID zero). Its metadata must still use the full original ID.
        zxing::ErrorHandler err;
        ub.ResetInverted(big->createInverted(err));
        CHECK(!err.ErrCode());
        for (int pos = 260 * 260 - 1; pos >= 0; --pos) {
            const int y = pos / 260, x = pos % 260;
            check_comp(ub, y, x, static_cast<unsigned short>(260 * 260 - pos), 2, y, x, y, x);
        }
        // Single 67600-pixel component: size caps at 0xFFFF.
        auto ones = make_matrix(260, 260, std::vector<unsigned char>(260 * 260, 1));
        ub.Reset(ones);
        CHECK(ub.GetUnicomBlockIndex(0, 0) == 1);
        CHECK(ub.GetUnicomBlockSize(0, 0) == 0xFFFF);
        CHECK(ub.GetMinPoint(0, 0, lo_y, lo_x) == 0 && lo_y == 0 && lo_x == 0);
        CHECK(ub.GetMaxPoint(0, 0, hi_y, hi_x) == 0 && hi_y == 259 && hi_x == 259);
    }
    {
        // The middle run joins three teeth on each side. The right column
        // is a separate component. All nonzero bytes have the same polarity.
        auto mat = make_matrix(7, 3, {  1, 0, 1,   0, 1, 0, 255,
                                      255, 7, 1, 255, 1, 0, 255,
                                        1, 0, 1,   0, 1, 0,   0});
        zxing::ErrorHandler err;
        auto inverse = mat->createInverted(err);
        CHECK(!err.ErrCode());
        zxing::UnicomBlock ub(3, 7);
        ub.Init();
        for (int pass = 0; pass < 2; ++pass) {
            ub.Reset(mat);
            check_comp(ub, 0, 2, 1, 12, 0, 0, 2, 4);
            check_comp(ub, 2, 0, 1, 12, 0, 0, 2, 4);
            check_comp(ub, 0, 6, 2, 3, 0, 6, 1, 6);

            // Interleave reused and unseen components. Bounds and size
            // queries must consume IDs even before the first index query.
            ub.ResetInverted(inverse);
            int y, x;
            CHECK(ub.GetMaxPoint(1, 6, y, x) == 0 && y == 1 && x == 6);
            CHECK(ub.GetUnicomBlockSize(2, 6) == 5);
            CHECK(ub.GetMinPoint(0, 1, y, x) == 0 && y == 0 && x == 1);
            check_comp(ub, 2, 4, 4, 12, 0, 0, 2, 4);
            check_comp(ub, 0, 6, 1, 3, 0, 6, 1, 6);
            check_comp(ub, 0, 5, 2, 5, 0, 5, 2, 6);
            check_comp(ub, 0, 1, 3, 2, 0, 1, 0, 1);
        }
    }
    {
        zxing::UnicomBlock row(1, 5), col(5, 1);
        row.Init();
        col.Init();
        row.Reset(make_matrix(5, 1, {255, 1, 2, 0, 1}));
        col.Reset(make_matrix(1, 5, {255, 1, 2, 0, 1}));
        check_comp(row, 0, 1, 1, 4, 0, 0, 0, 2);
        check_comp(col, 1, 0, 1, 4, 0, 0, 2, 0);
        check_comp(row, 0, 4, 2, 2, 0, 4, 0, 4);
        check_comp(col, 4, 0, 2, 2, 4, 0, 4, 0);
    }
}

using Finder = zxing::qrcode::FinderPatternFinder;
using Centers = std::vector<zxing::Ref<zxing::qrcode::FinderPattern>>;

struct TestableFinderPatternFinder : Finder {
    using Finder::Finder;
    using Finder::findRowSkip;
    using Finder::hasSkipped_;
    using Finder::possibleCenters_;
    using Finder::tryToPushToCenters;
};

// Reference the original insertion-order search, independent of spatial buckets.
bool ref_try_to_push(Centers &centers, float y, float x, float size,
                     Finder::CrossCheckState h, Finder::CrossCheckState v) {
    for (auto &center : centers) {
        if (!center->aboutEquals(size, y, x)) continue;
        auto merged = center->combineEstimate(y, x, size);
        merged->setHorizontalCheckState(h == Finder::NORMAL ? center->getHorizontalCheckState() : h);
        merged->setVerticalCheckState(v == Finder::NORMAL ? center->getVerticalCheckState() : v);
        center = merged;
        return false;
    }
    centers.emplace_back(new zxing::qrcode::FinderPattern(x, y, size));
    centers.back()->setHorizontalCheckState(h);
    centers.back()->setVerticalCheckState(v);
    return true;
}

// Original pair order and comparison boundary, without confirmed-index bounds.
int ref_find_row_skip(const Centers &centers, int &compared, bool &skipped) {
    const int count = static_cast<int>(centers.size());
    if (count <= 1 || count <= compared) return 0;
    for (int i = 0; i < count - 1; ++i) {
        const auto &a = centers[i];
        if (a->getCount() < 2) continue;
        for (int j = i < compared ? compared : i + 1; j < count; ++j) {
            const auto &b = centers[j];
            if (b->getCount() >= 2 &&
                std::abs(a->getEstimatedModuleSize() - b->getEstimatedModuleSize()) < 1.f) {
                skipped = true;
                return static_cast<int>(std::abs(a->getX() - b->getX()) -
                                        std::abs(a->getY() - b->getY())) / 2;
            }
        }
    }
    compared = count;
    return 0;
}

struct FinderReplay {
    zxing::ErrorHandler error;
    TestableFinderPatternFinder finder;
    Centers reference;
    int compared = 0;
    bool skipped = false;

    int skip() {
        const int expected = ref_find_row_skip(reference, compared, skipped);
        CHECK(finder.findRowSkip() == expected);
        CHECK(finder.hasSkipped_ == skipped);
        return expected;
    }

    explicit FinderReplay(int width = 512, int height = 512)
        : finder(zxing::Ref<zxing::BitMatrix>(width ? new zxing::BitMatrix(width, height, error)
                                                    : nullptr),
                 zxing::Ref<zxing::UnicomBlock>()) {
        CHECK(!error.ErrCode());
    }

    void push(float y, float x, float size, Finder::CrossCheckState h = Finder::NORMAL,
              Finder::CrossCheckState v = Finder::NORMAL) {
        const bool added = ref_try_to_push(reference, y, x, size, h, v);
        CHECK(finder.tryToPushToCenters(y, x, size, h, v) == added);
        CHECK(finder.possibleCenters_.size() == reference.size());
        for (size_t i = 0; i < reference.size(); ++i) {
            const auto &a = reference[i], &b = finder.possibleCenters_[i];
            const float expected[] = {a->getX(), a->getY(), a->getEstimatedModuleSize()};
            const float actual[] = {b->getX(), b->getY(), b->getEstimatedModuleSize()};
            CHECK(std::memcmp(expected, actual, sizeof(actual)) == 0);
            CHECK(a->getCount() == b->getCount());
            CHECK(a->getHorizontalCheckState() == b->getHorizontalCheckState());
            CHECK(a->getVerticalCheckState() == b->getVerticalCheckState());
        }
    }
};

void test_finder_pattern_spatial_index() {
    FinderReplay replay;
    replay.push(15.8f, 15.8f, 4);
    replay.push(50, 34, 2);
    replay.push(50, 37, 2);
    replay.push(90, 33, 2);
    replay.push(90, 30, 2);
    while (replay.reference.size() < 64)
        replay.push(130, 5.f * replay.reference.size(), 2);
    replay.push(50, 36, 2);  // Same cell, newer candidate is closer.
    replay.push(90, 31, 2);  // Earlier candidate in a later cell.
    CHECK(replay.reference[1]->getCount() == 2 && replay.reference[3]->getCount() == 2);
    replay.push(19.6f, 19.6f, 4);
    replay.push(20.5f, 20.5f, 3);  // Query excludes the old cell on both axes.
    CHECK(replay.reference.front()->getCount() == 3);
    replay.push(15.8f, 63.8f, 1.5f);
    replay.push(16.6f, 64.6f, 1.5f);
    replay.push(17.5f, 65.5f, 1.5f);

    FinderReplay wide(1200000, 1), noImage(0);
    for (int i = 0; i < 100; ++i) {
        wide.push(0, 32.f * i + 31, 2);
        noImage.push(0, 32.f * i + 31, 2);
    }
    for (int i = 0; i < 50; ++i) {
        wide.push(0, 32.f * i + 33, 2);
        noImage.push(0, 32.f * i + 33, 2);
    }

    replay.push(-3, 518, 4);
    replay.push(-2, 519, 3);
    replay.push(256, 256, 400);
    replay.push(256, 256, 2);
    replay.push(256, 256, 2);
    replay.push(256, 256, -1);
    for (float f : {std::numeric_limits<float>::quiet_NaN(), std::numeric_limits<float>::infinity()}) {
        replay.push(f, 5, 1);
        replay.push(5, f, 1);
        replay.push(5, 5, f);
    }
    uint32_t seed = 137;
    for (int i = 0; i < 600; ++i) {
        const auto coord = [&] { return (xorshift32(seed) % 32) * 16.f + (i % 7 - 3) * .25f; };
        const float y = coord(), x = coord();
        replay.push(y, x, 1.f + xorshift32(seed) % 8, static_cast<Finder::CrossCheckState>(i % 5),
                    static_cast<Finder::CrossCheckState>(i / 5 % 5));
    }
}

void test_finder_pattern_row_skip() {
    FinderReplay suffix;
    CHECK(suffix.skip() == 0);
    for (int i = 0; i < 200; ++i) {
        suffix.push(20.f + 20 * (i / 20), 20.f + 20 * (i % 20), 2);
        CHECK(suffix.skip() == 0);
    }
    // These two confirm behind the comparison boundary. A new singleton
    // cannot make them an eligible pair, even after it confirms in place.
    suffix.push(20, 20, 2);
    suffix.push(20, 40, 2);
    CHECK(suffix.skip() == 0);
    suffix.push(20, 460, 2);
    CHECK(suffix.skip() == 0);
    suffix.push(20, 460, 2);
    CHECK(suffix.skip() == 0 && !suffix.skipped);

    auto twice = [](FinderReplay &r, float y, float x, float size) {
        r.push(y, x, size);
        r.push(y, x, size);
    };
    FinderReplay single;
    single.push(10, 10, 2);
    twice(single, 10, 50, 2);
    CHECK(single.skip() == 0);
    single.push(10, 10, 2);
    CHECK(single.skip() == 0 && !single.skipped);
    twice(single, 10, 80, 3);  // Exactly one module apart: still not a pair.
    CHECK(single.skip() == 0 && !single.skipped);
    single.push(10, 80, 2);
    single.push(10, 100, 2);
    CHECK(single.skip() == 0 && !single.skipped);

    FinderReplay ordered;
    twice(ordered, 10, 10, 2);
    CHECK(ordered.skip() == 0);
    twice(ordered, 11, 54, 2.5f);
    twice(ordered, 80, 10, 2);
    CHECK(ordered.skip() == 21 && ordered.skipped);
    CHECK(ordered.skip() == 21);  // A hit does not consume the pair.
    FinderReplay negative;
    twice(negative, 80, 10, 2);
    twice(negative, 10, 11, 2);
    CHECK(negative.skip() == -34 && negative.skipped);
    FinderReplay zero;
    twice(zero, 10, 10, 2);
    twice(zero, 30, 30, 2);
    CHECK(zero.skip() == 0 && zero.skipped);

    for (uint32_t seed : {1u, 742u, 1193u, 22091u}) {
        FinderReplay r;
        for (int i = 0; i < 320; ++i) {
            const int cell = static_cast<int>(xorshift32(seed) % 400);
            const float y = 16.f * (cell / 20 + 1) - .25f;
            const float x = 16.f * (cell % 20 + 1) - .25f;
            const float size = 1.f + (xorshift32(seed) % 12) * .25f;
            r.push(y, x, size);
            if (i > 80 && i % 4 == 0) r.push(y + 1, x + 1, size);
            r.skip();
        }
    }
}

void check_dense_finder() {
    constexpr int w = 360, h = 216;
    std::vector<unsigned char> pixels(w * h, 255);
    render_qr_onto_canvas(pixels, w, h, w, gray, kQrV1Hello, 21, 16, 16, 6, 4);
    // Tile the top-left 7x7 finder alone: 300 independent 1:1:3:1:1 crosses.
    for (int y = 4; y < 204; y += 10)
        for (int x = 204; x < 354; x += 10)
            render_qr_onto_canvas(pixels, w, h, w, gray, kQrV1Hello, 7, x, y, 1, 0);

    std::vector<unsigned char> bits(pixels.size());
    std::transform(pixels.begin(), pixels.end(), bits.begin(), [](unsigned char p) { return !p; });
    auto matrix = make_matrix(w, h, bits);
    zxing::Ref<zxing::UnicomBlock> block(new zxing::UnicomBlock(h, w));
    block->Init();
    block->Reset(matrix);
    zxing::ErrorHandler error;
    Finder finder(matrix, block);
    auto infos = finder.find(zxing::DecodeHints(), error);
    CHECK(!error.ErrCode() && !infos.empty());
    CHECK(infos.front()->getTopLeft()->getX() == 61 && infos.front()->getTopLeft()->getY() == 61);

    cv::wechat_qrcode::WeChatQRCode detector;
    auto image = gray_mat(pixels, w, h);
    std::vector<cv::Mat> points;
    auto texts = detector.detectAndDecode(image, points);
    CHECK(texts.size() == 1 && texts[0] == "HELLO");
    CHECK(points.size() == 1 && points[0].rows == 3 && points[0].cols == 2);
    const float expected[] = {61, 145, 61, 61, 145, 61};
    CHECK(std::memcmp(points[0].data, expected, sizeof(expected)) == 0);
}

void test_dense_finder_concurrency() {
    FailMaskGuard guard;
    zzt_qrcode_test_set_model_init_fail_mask(3);  // Scan the full frame, not an SSD crop.
    std::array<std::future<void>, 4> jobs;
    for (auto &job : jobs) job = std::async(std::launch::async, check_dense_finder);
    for (auto &job : jobs) job.get();
}

void test_zxing_working_memory() {
    test_fast_window_and_inversion();
    test_row_counters();
    test_connected_components();
}

}  // namespace

int main() try {
    test_even_crop_and_half_scale_math();
    test_odd_even_decode_path_stability();
    test_ssd_bicubic_and_forward_hooks();
    test_ssd_bicubic_reference_parity();
    test_ssd_bicubic_cache_isolation_and_concurrency();
    test_decode_log_reentrancy();
    test_gaussian_borders_and_concurrency();
    test_superscale_sr_boundary_and_bicubic_fallback();
    test_bicubic_2x_parity_and_concurrency();
    test_adaptive_threshold_small_kernels();
    test_colored_qr_grayscale_conversion();
    test_imgsource_storage_and_crop();
    test_small_size_fallback_and_binarizer_immutability();
    test_zxing_working_memory();
    test_finder_pattern_spatial_index();
    test_finder_pattern_row_skip();
    test_dense_finder_concurrency();
    std::cout << "All porting consistency tests passed.\n";
    return 0;
} catch (const std::exception &e) {
    std::cerr << "FAIL: " << e.what() << '\n';
    return 1;
}
