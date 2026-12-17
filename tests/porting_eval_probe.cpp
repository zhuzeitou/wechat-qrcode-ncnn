// Private diagnostic tool. Only built with ZZT_BUILD_PORTING_EVAL.
#include <algorithm>
#include <array>
#include <charconv>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <limits>
#include <numeric>
#include <sstream>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

#include "precomp.hpp"
#include "opencv2/wechat_qrcode.hpp"
#include "porting_eval_hooks.h"
#include "inference_profile.h"
#include "qr_test_fixtures.h"
#include "decodermgr.hpp"
#include "detector/align.hpp"
#include "scale/super_scale.hpp"

namespace {
using namespace zzt::test_fixtures;
namespace hooks = zzt::qrcode::eval_hooks;
namespace prof = zzt::qrcode::profile;
using prof::Profile;
using prof::CaptureScope;
using Bytes = std::vector<unsigned char>;
using Format = zzt_qrcode_pixel_format_t;
constexpr auto gray = ZZT_QRCODE_PIXEL_GRAY;
constexpr auto variant = ZZT_PORTING_MODEL_VARIANT;

struct Frame {
    std::string name;
    int w, h;
    Format format;
    zzt_qrcode_row_order_t order = ZZT_QRCODE_ROW_ORDER_TOP_DOWN;
    Bytes pixels;
    zzt_qrcode_region_t roi{};
    Frame(std::string label, int width, int height, Format fmt = gray)
        : name(std::move(label)), w(width), h(height), format(fmt),
          pixels(size_t(w) * h * bytes_per_pixel(fmt), 255) {}
};

struct Run { int iters = 30, warmup = 5; };
struct Result {
    std::vector<std::string> texts;
    std::vector<std::vector<float>> points;
};

void require(bool ok, const char* reason) {
    if (!ok) throw std::runtime_error(reason);
}

void read_bytes(const char* path, void* data, size_t bytes) {
    std::ifstream in(path, std::ios::binary | std::ios::ate);
    require(in && in.tellg() == std::streamoff(bytes), "missing input or wrong byte count");
    require(bool(in.seekg(0).read(static_cast<char*>(data), bytes)), "input read failed");
}

void write_bytes(const char* path, const void* data, size_t bytes) {
    std::ofstream out(path, std::ios::binary);
    out.write(static_cast<const char*>(data), bytes);
    out.close();
    require(bool(out), "output write failed");
}

void json_text(std::ostream& out, const std::string& text) {
    out << '"';
    for (unsigned char c : text) {
        if (c < 32) {
            constexpr char hex[] = "0123456789abcdef";
            out << "\\u00" << hex[c >> 4] << hex[c & 15];
        } else {
            if (c == '"' || c == '\\') out << '\\';
            out << char(c);
        }
    }
    out << '"';
}

void write_trace(std::ostream& out, const Profile& p) {
    out << ",\"candidate_trace_dropped\":" << p.candidate_trace_dropped
        << ",\"scale_event_dropped\":" << p.scale_event_dropped << ",\"candidates\":[";
    for (uint32_t i = 0; i < p.candidate_trace_count; ++i) {
        const auto& c = p.candidates[i];
        if (i) out << ',';
        out << "{\"crop_x\":" << c.crop_x << ",\"crop_y\":" << c.crop_y
            << ",\"crop_width\":" << c.crop_width << ",\"crop_height\":" << c.crop_height
            << ",\"used_nn_detector\":" << +c.used_nn_detector << ",\"decoded\":" << +c.decoded
            << ",\"winning_scale\":" << c.winning_scale << ",\"winning_binarizer\":" << +c.winning_binarizer
            << ",\"scale_attempts\":" << +c.scale_attempts << '}';
    }
    out << "],\"scale_events\":[";
    for (uint32_t i = 0; i < p.scale_event_count; ++i) {
        const auto& e = p.scale_events[i];
        if (i) out << ',';
        out << "{\"candidate_index\":" << e.candidate_index << ",\"scale\":" << e.scale
            << ",\"scale_mode\":" << +e.scale_mode << ",\"scaled_width\":" << e.scaled_width
            << ",\"scaled_height\":" << e.scaled_height << ",\"decoded_count\":" << +e.decoded_count
            << ",\"binarizer_attempts\":" << +e.binarizer_attempts << ",\"winning_binarizer\":" << +e.winning_binarizer
            << ",\"scale_or_sr_ns\":" << e.scale_or_sr_ns << ",\"zxing_ns\":" << e.zxing_ns << '}';
    }
    out << ']';
}

template<class F>
void measure(std::ostream& out, Run run, F decode) {
    struct Stage { const char* name; uint64_t Profile::*field; uint64_t sum = 0; };
    Stage stages[] = {{"prep", &Profile::prep_ns}, {"ssd_resize", &Profile::ssd_resize_ns},
        {"ssd_infer", &Profile::ssd_infer_ns}, {"ssd_postprocess", &Profile::ssd_postprocess_ns},
        {"crop", &Profile::crop_ns}, {"scale", &Profile::scale_ns}, {"sr_prepare", &Profile::sr_prepare_ns},
        {"sr_infer", &Profile::sr_infer_ns}, {"sr_output", &Profile::sr_output_ns},
        {"zxing", &Profile::zxing_ns}, {"result", &Profile::result_ns}, {"total", &Profile::total_ns}};
    std::vector<double> samples(run.iters);
    Profile p{};
    Result result;
    CaptureScope capture(&p);
    for (int i = -run.warmup; i < run.iters; ++i) {
        decode(p, i == run.iters - 1 ? &result : nullptr);
        if (i < 0) continue;
        require(prof::sum_stage_ns(p) <= p.total_ns, "overlapping profile stages");
        samples[i] = prof::ns_to_ms(p.total_ns);
        for (auto& s : stages) s.sum += p.*s.field;
    }
    std::sort(samples.begin(), samples.end());
    auto pct = [&](double q) { return samples[size_t(std::ceil(q * run.iters)) - 1]; };
    out << ",\"iterations\":" << run.iters << ",\"p50_ms\":" << pct(.50) << ",\"p95_ms\":" << pct(.95)
        << ",\"p99_ms\":" << pct(.99) << ",\"max_ms\":" << samples.back()
        << ",\"mean_ms\":" << std::accumulate(samples.begin(), samples.end(), 0.) / run.iters;
    for (const auto& s : stages) out << ",\"" << s.name << "_ms\":" << prof::ns_to_ms(s.sum) / run.iters;
    out << ",\"ssd_input_width\":" << p.ssd_input_width << ",\"ssd_input_height\":" << p.ssd_input_height
        << ",\"ssd_candidate_count\":" << p.ssd_candidate_count << ",\"crop_pixels\":" << p.crop_pixels
        << ",\"sr_calls\":" << p.sr_calls << ",\"sr_input_pixels\":" << p.sr_input_pixels
        << ",\"scale_attempts\":" << p.scale_attempts << ",\"zxing_calls\":" << p.zxing_calls
        << ",\"binarizer_attempts\":" << p.binarizer_attempts << ",\"decoded_count\":" << result.texts.size()
        << ",\"texts\":[";
    for (size_t i = 0; i < result.texts.size(); ++i) {
        if (i) out << ',';
        json_text(out, result.texts[i]);
    }
    out << "],\"points\":[";
    for (size_t i = 0; i < result.points.size(); ++i) {
        if (i) out << ',';
        out << '[';
        for (size_t j = 0; j < result.points[i].size(); ++j) {
            if (j) out << ',';
            out << result.points[i][j];
        }
        out << ']';
    }
    out << ']';
    write_trace(out, p);
}

void decode_frame(std::ostream& out, const Frame& frame, Run run, unsigned mask = 0) {
    struct Detector {
        zzt_qrcode_detector_h handle = nullptr;
        ~Detector() { if (handle) zzt_qrcode_release_detector(handle); }
    } detector;
    zzt_qrcode_test_set_model_init_fail_mask(mask);
    zzt_qrcode_detector_options_t opts = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    const auto status = zzt_qrcode_create_detector_with_options(&opts, &detector.handle);
    zzt_qrcode_test_set_model_init_fail_mask(0);
    require(status == ZZT_QRCODE_OK, "detector initialization failed");
    out << "{\"model_variant\":\"" << variant << "\",\"scenario\":";
    json_text(out, frame.name);
    out << ",\"width\":" << frame.w << ",\"height\":" << frame.h << ",\"format\":" << int(frame.format)
        << ",\"bottom_up\":" << (frame.order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP)
        << ",\"roi\":[" << frame.roi.x << ',' << frame.roi.y << ',' << frame.roi.width << ',' << frame.roi.height << ']';
    measure(out, run, [&](Profile&, Result* result) {
        struct Handle {
            zzt_qrcode_result_h h = nullptr;
            ~Handle() { if (h) zzt_qrcode_release_result(h); }
        } r;
        const auto rc = frame.roi.width ? zzt_qrcode_detect_and_decode_pixels_roi(detector.handle,
            frame.pixels.data(), frame.format, frame.w, frame.h, 0, frame.order, &frame.roi, &r.h)
            : zzt_qrcode_detect_and_decode_pixels_ex(detector.handle, frame.pixels.data(), frame.format,
                                                    frame.w, frame.h, 0, frame.order, &r.h);
        require(rc == ZZT_QRCODE_OK, "decode failed");
        if (!result) return;
        int count = 0;
        require(zzt_qrcode_get_result_size(r.h, &count) == ZZT_QRCODE_OK, "missing result");
        for (int i = 0; i < count; ++i) {
            int n = 0;
            require(zzt_qrcode_get_result_text(r.h, i, nullptr, &n) == ZZT_QRCODE_OK && n > 0, "text size");
            auto& text = result->texts.emplace_back(size_t(n), '\0');
            require(zzt_qrcode_get_result_text(r.h, i, text.data(), &n) == ZZT_QRCODE_OK, "text read");
            text.resize(n - 1);
            n = 8;
            auto& pts = result->points.emplace_back(8);
            require(zzt_qrcode_get_result_points(r.h, i, pts.data(), &n) == ZZT_QRCODE_OK, "points read");
            pts.resize(n);
        }
    });
    out << '}';
}


// OpenCV fx=fy=.5 keeps a stride of two even for odd source sizes.
// Both output dimensions and partial edge averages round ties to even.
int crop_exp_round_even_half(int n) {
    return n / 2 + (n % 4 == 3);
}

cv::Mat crop_exp_resize_area_half_fx(const cv::Mat& src) {
    const int dst_w = crop_exp_round_even_half(src.cols);
    const int dst_h = crop_exp_round_even_half(src.rows);
    if (dst_w <= 0 || dst_h <= 0) return cv::Mat();
    cv::Mat dst(dst_h, dst_w, CV_8UC1);
    for (int dy = 0; dy < dst_h; ++dy) {
        const int sy0 = 2 * dy;
        const int sy1 = std::min(sy0 + 1, src.rows - 1);
        const unsigned char* r0 = src.ptr<unsigned char>(sy0);
        const unsigned char* r1 = src.ptr<unsigned char>(sy1);
        unsigned char* out = dst.ptr<unsigned char>(dy);
        for (int dx = 0; dx < dst_w; ++dx) {
            const int sx0 = 2 * dx;
            const int sx1 = std::min(sx0 + 1, src.cols - 1);
            const int sum = r0[sx0] + r0[sx1] + r1[sx0] + r1[sx1];
            out[dx] = (sx1 > sx0 && sy1 > sy0) ? (sum + 2) >> 2 : crop_exp_round_even_half(sum / 2);
        }
    }
    return dst;
}

static cv::Mat crop_exp_resize_area_half_dsize(const cv::Mat& src) {
    const int dst_w = crop_exp_round_even_half(src.cols);
    const int dst_h = crop_exp_round_even_half(src.rows);
    if (dst_w <= 0 || dst_h <= 0) return cv::Mat();
    if (src.cols == 2 * dst_w && src.rows == 2 * dst_h) return crop_exp_resize_area_half_fx(src);
    cv::Mat dst(dst_h, dst_w, CV_8UC1);
    const double scale_x = static_cast<double>(src.cols) / static_cast<double>(dst_w);
    const double scale_y = static_cast<double>(src.rows) / static_cast<double>(dst_h);
    for (int dy = 0; dy < dst_h; ++dy) {
        const double y0 = dy * scale_y;
        const double y1 = (dy + 1) * scale_y;
        const int iy0 = std::max(0, static_cast<int>(std::floor(y0)));
        const int iy1 = std::min(src.rows - 1, static_cast<int>(std::ceil(y1)) - 1);
        unsigned char* out = dst.ptr<unsigned char>(dy);
        for (int dx = 0; dx < dst_w; ++dx) {
            const double x0 = dx * scale_x;
            const double x1 = (dx + 1) * scale_x;
            const int ix0 = std::max(0, static_cast<int>(std::floor(x0)));
            const int ix1 = std::min(src.cols - 1, static_cast<int>(std::ceil(x1)) - 1);
            double sum = 0.0;
            for (int iy = iy0; iy <= iy1; ++iy) {
                const double wy = std::min(y1, static_cast<double>(iy) + 1.0) -
                                  std::max(y0, static_cast<double>(iy));
                if (wy <= 0.0) continue;
                const unsigned char* row = src.ptr<unsigned char>(iy);
                for (int ix = ix0; ix <= ix1; ++ix) {
                    const double wx = std::min(x1, static_cast<double>(ix) + 1.0) -
                                      std::max(x0, static_cast<double>(ix));
                    if (wx <= 0.0) continue;
                    sum += wx * wy * static_cast<double>(row[ix]);
                }
            }
            const double v = std::nearbyint(sum / (scale_x * scale_y));
            out[dx] = static_cast<unsigned char>(
                static_cast<int>(std::clamp(v, 0.0, 255.0)));
        }
    }
    return dst;
}

static std::vector<float> crop_exp_scale_list(int width, int height) {
    if (width < 320 || height < 320) return {1.0f, 2.0f, 0.5f};
    if (width < 640 && height < 640) return {1.0f, 0.5f};
    return {0.5f, 1.0f};
}

void crop_experiment(std::ostream& out, cv::Mat img, int x0, int y0, int x1, int y1,
                     const std::string& mode, Run run, const char* dump) {
    const bool is_even = (mode == "even");
    const bool is_raw_bilinear = (mode == "raw_bilinear");
    const bool is_raw_area = (mode == "raw_area");
    const bool is_raw_area_dsize = (mode == "raw_area_dsize");
    if (!is_even && !is_raw_bilinear && !is_raw_area && !is_raw_area_dsize) {
        throw std::invalid_argument("crop_experiment: unknown mode '" + mode + "'");
    }
    if (img.empty() || img.cols <= 0 || img.rows <= 0 || img.channels() != 1) {
        throw std::invalid_argument("crop_experiment: image must be non-empty single-channel");
    }
    if (x0 < 0 || y0 < 0 || x1 < x0 || y1 < y0 || x1 >= img.cols || y1 >= img.rows) {
        throw std::invalid_argument("crop_experiment: box out of bounds");
    }
    if (run.iters <= 0 || run.warmup < 0) {
        throw std::invalid_argument("crop_experiment: invalid run counts");
    }
    const int box_w = x1 - x0 + 1;
    const int box_h = y1 - y0 + 1;
    if (box_w < 3 || box_h < 3) {
        throw std::invalid_argument("crop_experiment: box too small");
    }

    cv::Mat pts(4, 2, CV_32FC1);
    pts.ptr<float>(0)[0] = static_cast<float>(x0);
    pts.ptr<float>(0)[1] = static_cast<float>(y0);
    pts.ptr<float>(1)[0] = static_cast<float>(x1);
    pts.ptr<float>(1)[1] = static_cast<float>(y0);
    pts.ptr<float>(2)[0] = static_cast<float>(x1);
    pts.ptr<float>(2)[1] = static_cast<float>(y1);
    pts.ptr<float>(3)[0] = static_cast<float>(x0);
    pts.ptr<float>(3)[1] = static_cast<float>(y1);

    const int pad_x = std::max(int(0.1f * box_w), 15);
    const int pad_y = std::max(int(0.1f * box_h), 15);
    const int crop_x = std::max(x0 - pad_x, 0);
    const int crop_y = std::max(y0 - pad_y, 0);
    const int raw_w = std::min(x1 + pad_x, img.cols - 1) - crop_x + 1;
    const int raw_h = std::min(y1 + pad_y, img.rows - 1) - crop_y + 1;
    const int crop_w = is_even ? raw_w & -2 : raw_w;
    const int crop_h = is_even ? raw_h & -2 : raw_h;
    require(crop_w > 20 && crop_h > 20, "crop too small");
    const auto crop = [&] {
        if (!is_even) return img(cv::Rect(crop_x, crop_y, crop_w, crop_h));
        cv::wechat_qrcode::Align aligner;
        auto image = aligner.crop(img, pts, 0.1f, 0.1f, 15);
        require(aligner.cropX() == crop_x && aligner.cropY() == crop_y &&
                image.cols == crop_w && image.rows == crop_h, "production crop mismatch");
        return image;
    };
    const auto half_dim = [&](int d) {
        return is_raw_area || is_raw_area_dsize ? crop_exp_round_even_half(d) : d / 2;
    };
    const int scaled05_w = half_dim(crop_w), scaled05_h = half_dim(crop_h);
    cv::wechat_qrcode::SuperScale superscale;
    require(superscale.init() == 0, "SR model initialization failed");

    float top_winning_scale = 0.0f;
    int top_winning_binarizer = -1;

    const auto make_half = [&](const cv::Mat& src) {
        if (is_raw_area) return crop_exp_resize_area_half_fx(src);
        if (is_raw_area_dsize) return crop_exp_resize_area_half_dsize(src);
        return superscale.processImageScale(src, 0.5f, true);
    };

    if (dump != nullptr && dump[0] != '\0') {
        cv::Mat half = make_half(crop());
        if (half.empty() || half.cols != scaled05_w || half.rows != scaled05_h) {
            throw std::runtime_error("crop_experiment: half-scale dump size mismatch");
        }
        write_bytes(dump, half.data, static_cast<size_t>(half.rows) * static_cast<size_t>(half.cols));
    }

    out << "{\"model_variant\":\"" << variant << "\",";
    out << "\"mode\":\"" << mode << '"'
        << ",\"crop_x\":" << crop_x
        << ",\"crop_y\":" << crop_y
        << ",\"crop_w\":" << crop_w
        << ",\"crop_h\":" << crop_h
        << ",\"scaled05_w\":" << scaled05_w
        << ",\"scaled05_h\":" << scaled05_h;

    measure(out, run, [&](Profile& p, Result* result) {
        prof::CallGuard guard;
        top_winning_scale = 0.0f;
        top_winning_binarizer = -1;

        cv::Mat iter_cropped;
        {
            prof::StageTimer crop_timer(&Profile::crop_ns);
            iter_cropped = crop();
        }
        p.crop_pixels = uint64_t(crop_w) * crop_h;
        auto& cand = p.candidates[p.candidate_trace_count++];
        cand = {crop_x, crop_y, crop_w, crop_h, 1, 0, -1, 0, 0.f};
        for (float cur_scale : crop_exp_scale_list(crop_w, crop_h)) {
            ++p.scale_attempts;
            ++cand.scale_attempts;
            const auto scale_start = prof::Clock::now();
            cv::Mat scaled_img;
            if (cur_scale == 0.5f && (is_raw_area || is_raw_area_dsize)) {
                scaled_img = make_half(iter_cropped);
                // Probe-only modes: 4 = fixed scale, 5 = explicit destination size.
                prof::set_last_scale_mode(is_raw_area ? 4 : 5);
                if (!scaled_img.empty()) {
                    p.scale_ns += prof::elapsed_ns(scale_start);
                }
            } else {
                scaled_img = superscale.processImageScale(iter_cropped, cur_scale, true);
            }
            if (scaled_img.empty()) continue;
            const uint64_t scale_or_sr_ns = prof::elapsed_ns(scale_start);
            const uint8_t scale_mode = prof::last_scale_mode();
            const uint32_t binarizer_before = p.binarizer_attempts;
            const uint64_t zxing_before = p.zxing_ns;

            std::vector<std::string> candidate_results;
            std::vector<std::vector<cv::Point2f>> zxing_points;
            int ret = -1;
            int8_t winner = -1;
            {
                prof::StageTimer zxing_timer(&Profile::zxing_ns);
                ++p.zxing_calls;
                cv::wechat_qrcode::DecoderMgr decodemgr;
                ret = decodemgr.decodeImage(scaled_img, true, candidate_results, zxing_points);
                if (ret == 0) winner = static_cast<int8_t>(decodemgr.lastBinarizer());
            }
            const size_t decoded_n = (ret == 0)
                ? std::min(candidate_results.size(), zxing_points.size()) : 0;

            {
                auto& event = p.scale_events[p.scale_event_count++];
                event.candidate_index = 0;
                event.scale_mode = scale_mode;
                event.binarizer_attempts = static_cast<uint8_t>(
                    std::min(p.binarizer_attempts - binarizer_before, 255u));
                event.winning_binarizer = winner;
                event.decoded_count = static_cast<uint8_t>(std::min<size_t>(decoded_n, 255));
                event.reserved = 0;
                event.scale = cur_scale;
                event.scaled_width = scaled_img.cols;
                event.scaled_height = scaled_img.rows;
                event.scale_or_sr_ns = scale_or_sr_ns;
                event.zxing_ns = p.zxing_ns - zxing_before;
            }

            if (ret == 0) {
                cand.decoded = 1;
                top_winning_scale = cand.winning_scale = cur_scale;
                top_winning_binarizer = cand.winning_binarizer = winner;
                p.decoded_count = static_cast<uint32_t>(decoded_n);
                if (result != nullptr) {
                    result->texts = std::move(candidate_results);
                    for (size_t i = 0; i < decoded_n; ++i) {
                        std::vector<float> flat;
                        flat.reserve(zxing_points[i].size() * 2);
                        for (auto pt : zxing_points[i]) {
                            flat.push_back(pt.x / cur_scale + crop_x);
                            flat.push_back(pt.y / cur_scale + crop_y);
                        }
                        result->points.push_back(std::move(flat));
                    }
                }
                break;
            }
        }
    });

    out << ",\"winning_scale\":" << top_winning_scale
        << ",\"winning_binarizer\":" << top_winning_binarizer
        << "}\n";
}


template <class F>
void corpus(F visit) {
    auto paint = [&](Frame &f, const char *const *matrix, int dim, int ox, int oy, int module,
                     bool gradient = false) {
        render_qr_onto_canvas(f.pixels, f.w, f.h, f.w * bytes_per_pixel(f.format), f.format, matrix, dim,
                              ox, oy, module, 4, false, gradient,
                              f.order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP);
    };
    auto centered = [&](Frame &f, const char *const *matrix, int dim, int cx, int cy, int module,
                        bool gradient = false) {
        const int half = (dim + 8) * module / 2;
        paint(f, matrix, dim, cx - half, cy - half, module, gradient);
    };
    auto corrupt = [&](Frame &f, int dim, int ox, int oy, int module) {
        corrupt_qr_payload_on_canvas(f.pixels, f.w, f.h, f.w * bytes_per_pixel(f.format), f.format, dim,
                                     ox, oy, module, 4, f.order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP);
    };
    auto suffix = [&](const char *base, int w, int h, const char *v) {
        return std::string(base) + std::to_string(w) + "x" + std::to_string(h) + "_" + v;
    };

    // infer_fixed_1080p_* (benchmark placement defaults: centered V1, module 18).
    { Frame f("infer_fixed_1080p_none", 1920, 1080, gray); visit(f); }
    { Frame f("infer_fixed_1080p_single", 1920, 1080, gray); centered(f, kQrV1Hello, 21, 960, 540, 18); visit(f); }
    {
        Frame f("infer_fixed_1080p_multi", 1920, 1080, gray);
        paint(f, kQrV2Test, 25, 120, 120, 8);
        paint(f, kQrV1Hello, 21, 815, 395, 10);
        paint(f, kQrV2Test, 25, 1520, 720, 8);
        visit(f);
    }
    { Frame f("infer_fixed_1080p_rgba_single", 1920, 1080, ZZT_QRCODE_PIXEL_RGBA); centered(f, kQrV1Hello, 21, 960, 540, 18); visit(f); }
    {
        Frame f("infer_fixed_1080p_rgba_bottomup", 1920, 1080, ZZT_QRCODE_PIXEL_RGBA);
        f.order = ZZT_QRCODE_ROW_ORDER_BOTTOM_UP;
        centered(f, kQrV1Hello, 21, 960, 540, 18);
        visit(f);
    }
    for (int side : {640, 400, 320, 256}) {
        Frame f("infer_fixed_roi_" + std::to_string(side), 1920, 1080, gray);
        f.roi = {960 - side / 2, 540 - side / 2, side, side};
        centered(f, kQrV1Hello, 21, 960, 540, 6);
        visit(f);
    }
    { Frame f("infer_fixed_4k_gray_single", 3840, 2160, gray); centered(f, kQrV1Hello, 21, 1920, 1080, 36); visit(f); }
    { Frame f("infer_fixed_4k_rgba_single", 3840, 2160, ZZT_QRCODE_PIXEL_RGBA); centered(f, kQrV1Hello, 21, 1920, 1080, 36); visit(f); }

    // infer_dynamic_roi_sizes: each side as its own frame/ROI.
    for (int side : {640, 480, 400, 320, 256}) {
        Frame f("infer_dynamic_roi_sizes_" + std::to_string(side), 1920, 1080, gray);
        f.roi = {(1920 - side) / 2, (1080 - side) / 2, side, side};
        centered(f, kQrV1Hello, 21, 960, 540, 6);
        visit(f);
    }
    // infer_dynamic_resolutions: each resolution as its own frame.
    {
        struct Res { int w, h, module; };
        for (const Res &r : {Res{640, 480, 8}, Res{1280, 720, 12}, Res{1920, 1080, 18},
                             Res{320, 320, 6}, Res{256, 256, 6}}) {
            Frame f(suffix("infer_dynamic_resolutions_", r.w, r.h, "v1"), r.w, r.h, gray);
            centered(f, kQrV1Hello, 21, r.w / 2, r.h / 2, r.module);
            visit(f);
        }
    }

    // infer_hard_*.
    {
        Frame f("infer_hard_sr_exhaust", 400, 400, gray);
        centered(f, kQrV1Hello, 21, 200, 200, 2);
        corrupt(f, 21, 171, 171, 2);  // offset of the centered placement above
        visit(f);
    }
    {
        Frame f("infer_hard_sr_small_blur", 400, 400, gray);
        centered(f, kQrV1Hello, 21, 200, 200, 2);
        blur_gray_3x3(f.pixels, f.w, f.h, f.w, 2);
        visit(f);
    }
    {
        Frame f("infer_hard_lowcontrast_v2_roi", 1920, 1080, gray);
        f.roi = {760, 340, 400, 400};
        centered(f, kQrV2Test, 25, 960, 540, 3, true);
        visit(f);
    }
    {
        Frame f("infer_hard_clipped_edge", 1920, 1080, gray);
        f.roi = {925, 395, 640, 640};
        paint(f, kQrV1Hello, 21, 815, 395, 10);
        visit(f);
    }

    // Odd/even sweep (incl. mixed), both versions, ~90% of the smaller side.
    {
        struct Ver { const char *const *matrix; int dim; const char *tag; };
        const Ver versions[] = {{kQrV1Hello, 21, "v1"}, {kQrV2Test, 25, "v2"}};
        auto sweep = [&](int w, int h) {
            for (const Ver &v : versions) {
                Frame f(suffix("odd_even_", w, h, v.tag), w, h, gray);
                const int mods = v.dim + 8;
                int module = (std::min(w, h) * 9 / 10) / mods;
                if (module < 1) module = 1;
                const int box = mods * module;
                paint(f, v.matrix, v.dim, (w - box) / 2, (h - box) / 2, module);
                visit(f);
            }
        };
        for (int s : {319, 320, 321, 639, 640, 641, 642, 643, 644, 753, 754, 755, 1023, 1024, 1025}) sweep(s, s);
        sweep(641, 640);
        sweep(640, 641);
        sweep(755, 754);
        sweep(754, 755);
    }

    // SR threshold sizes and a crop near the SR/bicubic boundary on a larger canvas.
    for (const auto &[w, h] : {std::pair{163, 159}, std::pair{162, 158}, std::pair{160, 160}}) {
        Frame f(suffix("sr_boundary_", w, h, "v1"), w, h, gray);
        centered(f, kQrV1Hello, 21, w / 2, h / 2, 5);
        visit(f);
    }
    { Frame f("sr_boundary_crop_m5_400", 400, 400, gray); centered(f, kQrV1Hello, 21, 200, 200, 5); visit(f); }
    { Frame f("sr_boundary_crop_m6_400", 400, 400, gray); centered(f, kQrV1Hello, 21, 200, 200, 6); visit(f); }

    // Damaged payload (SR exhaust) for V1/V2, incl. at the SR-threshold canvas.
    {
        Frame f("damaged_v1_small_400", 400, 400, gray);
        centered(f, kQrV1Hello, 21, 200, 200, 3);
        corrupt(f, 21, 200 - (29 * 3) / 2, 200 - (29 * 3) / 2, 3);
        visit(f);
    }
    {
        Frame f("damaged_v2_small_400", 400, 400, gray);
        centered(f, kQrV2Test, 25, 200, 200, 3);
        corrupt(f, 25, 200 - (33 * 3) / 2, 200 - (33 * 3) / 2, 3);
        visit(f);
    }
    {
        Frame f("damaged_sr_boundary_163x159_v1", 163, 159, gray);
        centered(f, kQrV1Hello, 21, 81, 79, 5);
        corrupt(f, 21, (163 - 29 * 5) / 2, (159 - 29 * 5) / 2, 5);
        visit(f);
    }

    // Blurred small V1/V2 and low-contrast variants.
    {
        Frame f("blur_v1_m2_400", 400, 400, gray);
        centered(f, kQrV1Hello, 21, 200, 200, 2);
        blur_gray_3x3(f.pixels, f.w, f.h, f.w, 1);
        visit(f);
    }
    {
        Frame f("blur_v1_m3_480", 480, 480, gray);
        centered(f, kQrV1Hello, 21, 240, 240, 3);
        blur_gray_3x3(f.pixels, f.w, f.h, f.w, 2);
        visit(f);
    }
    {
        Frame f("blur_v2_m2_400", 400, 400, gray);
        centered(f, kQrV2Test, 25, 200, 200, 2);
        blur_gray_3x3(f.pixels, f.w, f.h, f.w, 2);
        visit(f);
    }
    {
        Frame f("blur_v2_m3_480", 480, 480, gray);
        centered(f, kQrV2Test, 25, 240, 240, 3);
        blur_gray_3x3(f.pixels, f.w, f.h, f.w, 3);
        visit(f);
    }
    { Frame f("lowcontrast_v1_m4_400", 400, 400, gray); centered(f, kQrV1Hello, 21, 200, 200, 4, true); visit(f); }
    { Frame f("lowcontrast_v2_640x480", 640, 480, gray); centered(f, kQrV2Test, 25, 320, 240, 8, true); visit(f); }
    { Frame f("normal_v2_800x600", 800, 600, gray); centered(f, kQrV2Test, 25, 400, 300, 10); visit(f); }

    // Edge-clipped / touching placements (negative and overflowing offsets).
    { Frame f("clipped_right_bottom_v1", 640, 480, gray); paint(f, kQrV1Hello, 21, 500, 300, 10); visit(f); }
    { Frame f("clipped_left_top_v1", 640, 480, gray); paint(f, kQrV1Hello, 21, -60, -40, 10); visit(f); }
    { Frame f("clipped_right_v2", 640, 480, gray); paint(f, kQrV2Test, 25, 540, 150, 8); visit(f); }
    { Frame f("edge_touching_v1", 640, 480, gray); paint(f, kQrV1Hello, 21, 640 - 29 * 10, 480 - 29 * 10, 10); visit(f); }

    // High-saturation colored QRs: 3 pairs x 6 formats x 2 row orders.
    {
        struct Rgb { unsigned char r, g, b; };
        struct Pair { Rgb dark, light; const char *name; };
        auto write_colored = [](unsigned char *px, Format format, Rgb c) {
            switch (format) {
                case ZZT_QRCODE_PIXEL_BGR: px[0] = c.b; px[1] = c.g; px[2] = c.r; break;
                case ZZT_QRCODE_PIXEL_RGBA: px[0] = c.r; px[1] = c.g; px[2] = c.b; px[3] = 255; break;
                case ZZT_QRCODE_PIXEL_BGRA: px[0] = c.b; px[1] = c.g; px[2] = c.r; px[3] = 255; break;
                case ZZT_QRCODE_PIXEL_ARGB: px[0] = 255; px[1] = c.r; px[2] = c.g; px[3] = c.b; break;
                case ZZT_QRCODE_PIXEL_ABGR: px[0] = 255; px[1] = c.b; px[2] = c.g; px[3] = c.r; break;
                default: px[0] = c.r; px[1] = c.g; px[2] = c.b; break;  // RGB
            }
        };
        const Pair pairs[] = {{{10, 20, 180}, {250, 240, 40}, "blue_yellow"},
                              {{180, 10, 10}, {40, 245, 245}, "red_cyan"},
                              {{10, 120, 20}, {245, 80, 245}, "green_magenta"}};
        const Format formats[] = {ZZT_QRCODE_PIXEL_RGB, ZZT_QRCODE_PIXEL_BGR, ZZT_QRCODE_PIXEL_RGBA,
                                  ZZT_QRCODE_PIXEL_BGRA, ZZT_QRCODE_PIXEL_ARGB, ZZT_QRCODE_PIXEL_ABGR};
        const char *const format_names[] = {"rgb", "bgr", "rgba", "bgra", "argb", "abgr"};
        constexpr int canvas = 384, module = 10, dim = 21, quiet = 4;
        constexpr int box = (dim + 2 * quiet) * module, offset = (canvas - box) / 2;
        for (const Pair &pair : pairs) {
            for (int fi = 0; fi < 6; ++fi) {
                for (int oi = 0; oi < 2; ++oi) {
                    const bool bottom_up = oi == 1;
                    Frame f(std::string("colored_") + pair.name + "_" + format_names[fi] +
                                (bottom_up ? "_bottomup" : "_topdown"),
                            canvas, canvas, formats[fi]);
                    f.order = bottom_up ? ZZT_QRCODE_ROW_ORDER_BOTTOM_UP : ZZT_QRCODE_ROW_ORDER_TOP_DOWN;
                    const int bpp = bytes_per_pixel(f.format);
                    for (int y = 0; y < canvas; ++y) {
                        unsigned char *row = f.pixels.data() +
                            static_cast<size_t>(bottom_up ? canvas - 1 - y : y) * static_cast<size_t>(canvas * bpp);
                        const int my = (y - offset) / module - quiet;
                        for (int x = 0; x < canvas; ++x) {
                            const int mx = (x - offset) / module - quiet;
                            const bool black = mx >= 0 && mx < dim && my >= 0 && my < dim &&
                                               kQrV1Hello[my][mx] == '#';
                            write_colored(row + static_cast<size_t>(x * bpp), f.format,
                                          black ? pair.dark : pair.light);
                        }
                    }
                    visit(f);
                }
            }
        }
    }
}


int number(std::string_view text, int low = 1, int high = std::numeric_limits<int>::max()) {
    int value;
    const auto end = text.data() + text.size();
    auto r = std::from_chars(text.data(), end, value);
    if (r.ec != std::errc{} || r.ptr != end || value < low || value > high)
        throw std::invalid_argument("invalid integer: " + std::string(text));
    return value;
}

Format parse_format(std::string_view value) {
    constexpr const char* names[] = {"gray", "rgb", "bgr", "rgba", "bgra", "argb", "abgr"};
    for (int i = 0; i < 7; ++i) if (value == names[i]) return static_cast<Format>(i);
    throw std::invalid_argument("invalid format");
}

void run_corpus(std::ostream& out, Run run, const char* dir) {
    out << '[';
    bool first = true;
    corpus([&](const Frame& f) {
        if (dir) write_bytes((std::string(dir) + '/' + f.name + ".raw").c_str(), f.pixels.data(), f.pixels.size());
        if (!first) out << ',';
        first = false;
        decode_frame(out, f, run);
    });
    out << "]\n";
}

void smoke() {
    Frame f("smoke", 320, 320);
    render_qr_onto_canvas(f.pixels, f.w, f.h, f.w, gray, kQrV1Hello, 21, 44, 44, 8, 4);
    const unsigned char rgb[] = {255, 0, 0};
    unsigned char red = 0;
    hooks::convert_rgb_to_gray_u8(rgb, 1, 1, &red);
    require(red == 76, "gray conversion");
    auto input = hooks::ssd_resize_bicubic_gray_u8_to_f32(f.pixels.data(), f.w, f.h, 256, 256);
    cv::wechat_qrcode::SSDDetector ssd;
    require(ssd.init() == 0 && !hooks::ssd_forward_from_f32(ssd, input, f.w, f.h).empty(), "SSD smoke failed");
    Bytes bits(f.pixels.size());
    hooks::adaptive_threshold_gaussian(f.pixels.data(), bits.data(), f.h, f.w, 31, 10);
    require(std::count(bits.begin(), bits.end(), 1) > 0, "empty threshold mask");
    cv::Mat image(f.h, f.w, CV_8UC1, f.pixels.data());
    cv::wechat_qrcode::SuperScale sr;
    require(sr.init() == 0 && sr.processImageScale(image(cv::Rect(0, 0, 90, 90)), 2.f, true).cols == 179,
            "SR smoke failed");
    std::ostringstream sink;
    for (const char* mode : {"even", "raw_bilinear", "raw_area", "raw_area_dsize"})
        crop_experiment(sink, image, 0, 0, f.w - 1, f.h - 1, mode, {1, 0}, nullptr);
    run_corpus(sink, {1, 0}, nullptr);
    std::cout << "OK " << variant << '\n';
}

void probe(int argc, char** argv) {
    require(argc >= 2, "missing operation");
    const std::string_view op = argv[1];
    if (op == "--smoke" && argc == 2) return smoke();
    const bool batch = op == "--eval-corpus";
    require(batch || argc >= 5, "expected operation, input, width and height");
    // Bound the raw tools to shapes representable by the pipeline's int pixel indices.
    const int w = batch ? 0 : number(argv[3], 1, 16383);
    const int h = batch ? 0 : number(argv[4], 1, 16383);
    const size_t pixels = size_t(w) * h;
    auto& out = std::cout;
    out << std::setprecision(10);
    if (batch || op == "--decode-raw") {
        Run run;
        Format format = gray;
        auto order = ZZT_QRCODE_ROW_ORDER_TOP_DOWN;
        int no_ssd = 0, no_sr = 0;
        const char* dir = nullptr;
        for (int i = batch ? 2 : 5; i < argc; i += 2) {
            require(i + 1 < argc, "missing option value");
            const std::string_view key = argv[i], value = argv[i + 1];
            if (key == "--iters") run.iters = number(value);
            else if (key == "--warmup") run.warmup = number(value, 0);
            else if (batch && key == "--dump-dir") dir = argv[i + 1];
            else if (!batch && key == "--format") format = parse_format(value);
            else if (!batch && key == "--ssd-fallback") no_ssd = number(value, 0, 1);
            else if (!batch && key == "--sr-disable") no_sr = number(value, 0, 1);
            else if (!batch && key == "--row-order") {
                require(value == "bottom-up" || value == "top-down", "invalid row order");
                order = value == "bottom-up" ? ZZT_QRCODE_ROW_ORDER_BOTTOM_UP : ZZT_QRCODE_ROW_ORDER_TOP_DOWN;
            } else throw std::invalid_argument("unknown option: " + std::string(key));
        }
        if (batch) return run_corpus(out, run, dir);
        Frame frame("raw", w, h, format);
        frame.order = order;
        read_bytes(argv[2], frame.pixels.data(), frame.pixels.size());
        decode_frame(out, frame, run, no_ssd | (no_sr << 1));
        out << '\n';
        return;
    }
    if (op == "--op-ssd-forward-f32" && argc == 7) {
        ncnn::Mat tensor(w, h, 1, sizeof(float));
        require(!tensor.empty(), "tensor allocation failed");
        read_bytes(argv[2], tensor.data, pixels * sizeof(float));
        cv::wechat_qrcode::SSDDetector ssd;
        require(ssd.init() == 0, "SSD model initialization failed");
        auto boxes = hooks::ssd_forward_from_f32(ssd, tensor, number(argv[5]), number(argv[6]));
        out << "{\"model_variant\":\"" << variant << "\",\"detections\":[";
        for (size_t i = 0; i < boxes.size(); ++i) {
            if (i) out << ',';
            const auto& b = boxes[i];
            out << "{\"score\":" << b.score << ",\"x0\":" << b.x0 << ",\"y0\":" << b.y0
                << ",\"x1\":" << b.x1 << ",\"y1\":" << b.y1 << '}';
        }
        out << "]}\n";
        return;
    }
    Bytes src(pixels * (op == "--op-gray" ? 3 : 1));
    read_bytes(argv[2], src.data(), src.size());
    if (op == "--op-gray" && argc == 6) {
        Bytes dst(pixels);
        hooks::convert_rgb_to_gray_u8(src.data(), w, h, dst.data());
        write_bytes(argv[5], dst.data(), pixels);
    } else if (op == "--op-ssd-resize" && argc == 8) {
        const int dw = number(argv[5], 1, 16383), dh = number(argv[6], 1, 16383);
        auto dst = hooks::ssd_resize_bicubic_gray_u8_to_f32(src.data(), w, h, dw, dh);
        require(!dst.empty(), "SSD resize failed");
        write_bytes(argv[7], dst.data, size_t(dw) * dh * sizeof(float));
    } else if (op == "--op-adaptive-binarize" && argc == 6) {
        const int bs = w / 10 + (w / 10) % 2 - 1;
        require(bs >= 3, "width too small for Gaussian threshold");
        Bytes dst(pixels);
        hooks::adaptive_threshold_gaussian(src.data(), dst.data(), h, w, bs, 10);
        write_bytes(argv[5], dst.data(), pixels);
        out << "{\"width\":" << w << ",\"height\":" << h << ",\"kernel_size\":" << bs << ",\"bias\":10}\n";
    } else if (op == "--op-scale" && argc == 8) {
        const std::string_view s = argv[5];
        const float factor = s == "0.5" ? .5f : s == "1" || s == "1.0" ? 1.f : s == "2" || s == "2.0" ? 2.f : 0.f;
        require(factor > 0 && (factor == 1 || (w >= 4 && h >= 4)), "invalid scale or input dimensions");
        const bool use_sr = number(argv[6], 0, 1) != 0;
        cv::wechat_qrcode::SuperScale scaler;
        require(scaler.init() == 0, "SR model initialization failed");
        Profile p;
        CaptureScope capture(&p);
        cv::Mat image(h, w, CV_8UC1, src.data()), dst;
        uint8_t mode;
        {
            prof::CallGuard guard;
            dst = scaler.processImageScale(image, factor, use_sr);
            mode = prof::last_scale_mode();
        }
        require(!dst.empty(), "image scaling failed");
        write_bytes(argv[7], dst.data, size_t(dst.rows) * dst.cols);
        out << "{\"model_variant\":\"" << variant << "\",\"out_w\":" << dst.cols << ",\"out_h\":" << dst.rows
            << ",\"scale_mode\":" << +mode << ",\"elapsed_ms\":" << prof::ns_to_ms(p.total_ns) << "}\n";
    } else if (op == "--op-crop-experiment" && (argc == 12 || argc == 13)) {
        crop_experiment(out, cv::Mat(h, w, CV_8UC1, src.data()), number(argv[5], 0), number(argv[6], 0),
                        number(argv[7], 0), number(argv[8], 0), argv[9],
                        {number(argv[10]), number(argv[11], 0)}, argc == 13 ? argv[12] : nullptr);
    } else throw std::invalid_argument("unknown operation or wrong argument count");
}
}  // namespace

int main(int argc, char** argv) try {
    probe(argc, argv);
    return 0;
} catch (const std::exception& e) {
    std::cerr << "porting eval: " << e.what() << '\n';
    return 1;
}
