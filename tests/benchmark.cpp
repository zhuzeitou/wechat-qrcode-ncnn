#include "qr_test_fixtures.h"
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
#include "inference_profile.h"
#endif

#include <algorithm>
#include <charconv>
#include <chrono>
#include <climits>
#include <cmath>
#include <fstream>
#include <iomanip>
#include <initializer_list>
#include <iostream>
#include <numeric>
#include <stdexcept>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace {
using namespace zzt::test_fixtures;
using Clock = std::chrono::steady_clock;
using Format = zzt_qrcode_pixel_format_t;
constexpr const char* formats[] = {"gray", "rgb", "bgr", "rgba", "bgra", "argb", "abgr"};

struct Options {
    std::string scenario = "all", path, json;
    bool data = false, smoke = false, include4k = false;
    int width = 0, height = 0, stride = 0, warmup = 5, iterations = 30, format = -1;
    int row_order = -1;
    bool has_roi = false;
    zzt_qrcode_region_t roi{};
};

zzt_qrcode_region_t parse_roi(std::string_view text) {
    const char* next = text.data();
    const char* end = next + text.size();
    auto field = [&](int minimum, bool last = false) {
        int value = 0;
        auto parsed = std::from_chars(next, end, value);
        if (parsed.ec != std::errc{} || value < minimum ||
            (last ? parsed.ptr != end : parsed.ptr == end || *parsed.ptr != ','))
            throw std::invalid_argument("invalid value: --roi");
        next = parsed.ptr + (last ? 0 : 1);
        return value;
    };
    return {field(0), field(0), field(1), field(1, true)};
}

Options parse(int argc, char** argv) {
    Options o;
    for (int i = 1; i < argc; ++i) {
        const std::string arg = argv[i];
        auto value = [&]() -> std::string {
            if (++i == argc || !*argv[i]) throw std::invalid_argument("missing value: " + arg);
            return argv[i];
        };
        auto number = [&](int min) {
            auto s = value();
            int v = 0;
            auto end = s.data() + s.size();
            auto parsed = std::from_chars(s.data(), end, v);
            if (parsed.ec != std::errc{} || parsed.ptr != end || v < min)
                throw std::invalid_argument("invalid value: " + arg);
            return v;
        };
        if (arg == "--scenario") o.scenario = value();
        else if (arg == "--json") o.json = value();
        else if (arg == "--width") o.width = number(1);
        else if (arg == "--height") o.height = number(1);
        else if (arg == "--stride") o.stride = number(0);
        else if (arg == "--warmup") o.warmup = number(0);
        else if (arg == "--iterations") o.iterations = number(1);
        else if (arg == "--roi") {
            if (++i == argc) throw std::invalid_argument("invalid value: --roi");
            o.roi = parse_roi(argv[i]);
            o.has_roi = true;
        } else if (arg == "--include-4k") o.include4k = true;
        else if (arg == "--smoke") o.smoke = true;
        else if (arg == "--input" || arg == "--input-data") {
            if (!o.path.empty()) throw std::invalid_argument("select one input");
            o.path = value();
            o.data = arg == "--input-data";
        } else if (arg == "--format") {
            auto s = value();
            auto it = std::find(std::begin(formats), std::end(formats), s);
            if (it == std::end(formats)) throw std::invalid_argument("unknown format: " + s);
            o.format = static_cast<int>(it - formats);
        } else if (arg == "--row-order") {
            auto s = value();
            if (s == "top-down") o.row_order = ZZT_QRCODE_ROW_ORDER_TOP_DOWN;
            else if (s == "bottom-up") o.row_order = ZZT_QRCODE_ROW_ORDER_BOTTOM_UP;
            else throw std::invalid_argument("unknown row order: " + s);
        } else throw std::invalid_argument("unknown option: " + arg);
    }
    if (o.has_roi && !o.path.empty())
        throw std::invalid_argument("--roi is only supported for raw pixel scenarios");
    if (o.smoke) {
        o.warmup = 1;
        o.iterations = 2;
    }
    return o;
}

struct QrPlacement {
    const char* const* matrix;
    int dim;
    std::string text;
    int offset_x, offset_y, module_size;
    int quiet_zone = 4;
    bool gradient = false;

    bool inside(const zzt_qrcode_region_t& r) const {
        // The symbol must fit; the quiet zone may be clipped.
        const int x = offset_x + quiet_zone * module_size;
        const int y = offset_y + quiet_zone * module_size;
        const int side = dim * module_size;
        return x >= r.x && y >= r.y && x + side <= r.x + r.width && y + side <= r.y + r.height;
    }
};

QrPlacement centered_placement(const char* const* matrix, int dim, const char* text,
                               int cx, int cy, int module, bool gradient = false) {
    const int half = (dim + 8) * module / 2;
    return {matrix, dim, text, cx - half, cy - half, module, 4, gradient};
}

constexpr const char* v2_text = "ZZT-QRCODE-V2-TEST-001";

struct Case {
    std::string name;
    int width, height;
    Format format;
    int stride = 0, expected = 1;
    int row_order = ZZT_QRCODE_ROW_ORDER_TOP_DOWN;
    bool has_roi = false;
    zzt_qrcode_region_t roi{};
    std::vector<QrPlacement> placements;
    std::vector<std::string> expected_texts;
};

std::vector<Case> roi_scenarios(bool include4k) {
    struct View {
        const char* suffix;
        zzt_qrcode_region_t region{};
    };
    constexpr View full{"full"}, square1080{"1080", {420, 0, 1080, 1080}},
                   square720{"720", {600, 180, 720, 720}}, square640{"640", {640, 220, 640, 640}},
                   square480{"480", {720, 300, 480, 480}}, square400{"400", {760, 340, 400, 400}};
    constexpr auto gray = ZZT_QRCODE_PIXEL_GRAY, rgba = ZZT_QRCODE_PIXEL_RGBA;
    std::vector<Case> cases;
    // The view changes, never the underlying QR size, placement or contrast.
    auto group = [&](const char* name, std::initializer_list<QrPlacement> symbols,
                     std::initializer_list<View> views, Format format = ZZT_QRCODE_PIXEL_GRAY,
                     int stride = 0, int order = ZZT_QRCODE_ROW_ORDER_TOP_DOWN, int scale = 1) {
        for (const auto& view : views) {
            cases.push_back({std::string(name) + "_" + view.suffix, 1920 * scale, 1080 * scale, format,
                             stride, int(symbols.size()), order, view.region.width != 0, view.region, symbols});
        }
    };
    const auto normal = centered_placement(kQrV1Hello, 21, "HELLO", 960, 540, 18);
    group("roi_1080p_gray_packed", {normal}, {full, square1080, square720, square640, {"band640", {0, 220, 1920, 640}}});
    group("roi_1080p_gray_padded", {normal}, {full, square640}, gray, 1984);
    group("roi_1080p_rgba_packed", {normal}, {full, square640}, rgba);
    group("roi_1080p_rgba_bottomup", {normal}, {full, square640}, rgba, 0, ZZT_QRCODE_ROW_ORDER_BOTTOM_UP);
    group("roi_1080p_gray_none", {}, {full, square640});
    group("roi_1080p_rgba_none", {}, {full, square640}, rgba);

    group("roi_1080p_small_m3", {centered_placement(kQrV1Hello, 21, "HELLO", 960, 540, 3)},
          {full, square1080, square720, square640, square480, square400});
    group("roi_1080p_small_m4_offcenter", {centered_placement(kQrV1Hello, 21, "HELLO", 1320, 320, 4)},
          {full, {"480", {1080, 80, 480, 480}}});
    group("roi_1080p_small_m2", {centered_placement(kQrV1Hello, 21, "HELLO", 960, 540, 2)}, {full, square400});
    group("roi_1080p_small_v2_m3", {centered_placement(kQrV2Test, 25, v2_text, 960, 540, 3)},
          {full, square640, square400});

    const QrPlacement middle{kQrV1Hello, 21, "HELLO", 815, 395, 10};
    group("roi_1080p_multi", {{kQrV2Test, 25, v2_text, 120, 120, 8}, middle,
                              {kQrV2Test, 25, v2_text, 1520, 720, 8}},
          {full, {"center_640", square640.region}, {"empty_corner", {1200, 40, 640, 640}}});
    group("roi_1080p_edge", {middle},
          {{"margin", square640.region}, {"quiet_flush", {815, 395, 640, 640}},
           {"tight_1mod", {845, 425, 640, 640}}, {"zero_quiet", {855, 435, 640, 640}},
           {"clipped", {925, 395, 640, 640}}});
    group("roi_1080p_lowcontrast", {centered_placement(kQrV1Hello, 21, "HELLO", 960, 540, 18, true)},
          {full, square640});
    group("roi_1080p_small_m4_lowcontrast", {centered_placement(kQrV1Hello, 21, "HELLO", 960, 540, 4, true)},
          {full, square480});

    if (include4k) {
        constexpr View square1280{"1280", {1280, 440, 1280, 1280}};
        const auto large = centered_placement(kQrV1Hello, 21, "HELLO", 1920, 1080, 36);
        group("roi_4k_gray_packed", {large}, {full, square1280}, gray, 0, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, 2);
        group("roi_4k_rgba_packed", {large}, {full, square1280}, rgba, 0, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, 2);
        group("roi_4k_small_m4", {centered_placement(kQrV1Hello, 21, "HELLO", 1920, 1080, 4)},
              {full, {"640", {1600, 760, 640, 640}}}, gray, 0, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, 2);
    }
    return cases;
}

std::vector<Case> select_cases(const Options& o) {
    using namespace std::string_literals;
    constexpr auto gray = ZZT_QRCODE_PIXEL_GRAY, rgba = ZZT_QRCODE_PIXEL_RGBA;
    std::vector<Case> all = {
        {"480p_gray_packed_none",640,480,gray,0,0}, {"480p_gray_packed_single",640,480,gray},
        {"720p_gray_packed_none",1280,720,gray,0,0}, {"720p_gray_packed_single",1280,720,gray},
        {"720p_gray_padded_single",1280,720,gray,1344}, {"720p_rgba_packed_single",1280,720,rgba},
        {"720p_bgra_packed_single",1280,720,ZZT_QRCODE_PIXEL_BGRA},
        {"1080p_gray_packed_none",1920,1080,gray,0,0}, {"1080p_gray_packed_single",1920,1080,gray},
        {"1080p_gray_padded_single",1920,1080,gray,1984}, {"1080p_rgb_packed_single",1920,1080,ZZT_QRCODE_PIXEL_RGB},
        {"1080p_rgba_packed_single",1920,1080,rgba},
        {"1080p_rgba_bottomup_single",1920,1080,rgba,0,1,ZZT_QRCODE_ROW_ORDER_BOTTOM_UP},
        {"1080p_gray_bottomup_single",1920,1080,gray,0,1,ZZT_QRCODE_ROW_ORDER_BOTTOM_UP},
        {"1080p_gray_packed_multi",1920,1080,gray,0,2},
        {"1080p_gray_packed_small",1920,1080,gray}, {"1080p_gray_packed_lowcontrast",1920,1080,gray}
    };
    if (o.smoke) {
        all.resize(2);
        if (!o.has_roi)
            all.push_back({"roi_480p_smoke_multi_left", 640, 480, gray, 0, 2, ZZT_QRCODE_ROW_ORDER_TOP_DOWN,
                           true, {20, 120, 240, 240}, {{kQrV1Hello, 21, "HELLO", 60, 168, 5},
                                                       {kQrV2Test, 25, v2_text, 420, 158, 5}}});
        return all;
    }
    if (!o.path.empty()) return {{o.data ? "input-data" : "input",0,0,gray,0,-1}};
    if (o.width || o.height || o.stride) {
        auto format = o.format < 0 ? gray : static_cast<Format>(o.format);
        const auto row = int64_t(o.width) * bytes_per_pixel(format);
        if (std::min(o.width, o.height) < 29 || row > INT_MAX || (o.stride && o.stride < row))
            throw std::invalid_argument("custom canvas requires width and height >= 29 and a valid stride");
        const int row_order = o.row_order < 0 ? ZZT_QRCODE_ROW_ORDER_TOP_DOWN : o.row_order;
        return {{"custom_"s + formats[format], o.width, o.height, format, o.stride, 1, row_order}};
    }
    if (o.scenario == "roi" || o.scenario.compare(0, 4, "roi_") == 0) {
        all = roi_scenarios(o.include4k || o.scenario != "roi");
    } else if (o.include4k || o.scenario != "all") {
        all.push_back({"4k_gray_packed_none",3840,2160,gray,0,0});
        all.push_back({"4k_gray_packed_single",3840,2160,gray});
        all.push_back({"4k_rgba_packed_single",3840,2160,rgba});
    }
    all.erase(std::remove_if(all.begin(), all.end(), [&](const Case& c) {
        return (o.format >= 0 && c.format != o.format) || (o.row_order >= 0 && c.row_order != o.row_order) ||
               (o.scenario != "all" && o.scenario != "roi" && c.name != o.scenario);
    }), all.end());
    if (all.empty()) throw std::invalid_argument("no matching scenarios");
    return all;
}

std::vector<Case> scenarios(const Options& o) {
    auto cases = select_cases(o);
    for (auto& c : cases) {
        if (o.has_roi) {
            c.has_roi = true;
            c.roi = o.roi;
        }
        if (c.has_roi && !region_fits(c.roi, c.width, c.height))
            throw std::invalid_argument("roi out of bounds for scenario " + c.name);
        if (c.expected > 0 && c.placements.empty()) {
            const int module = c.name == "1080p_gray_packed_small" ? 3 : std::max(1, std::min(c.width, c.height) / 60);
            c.placements.push_back(centered_placement(kQrV1Hello, 21, "HELLO", c.width / (c.expected == 2 ? 4 : 2),
                                                     c.height / 2, module, c.name == "1080p_gray_packed_lowcontrast"));
            if (c.expected == 2)
                c.placements.push_back(centered_placement(kQrV2Test, 25, v2_text, c.width * 3 / 4, c.height / 2, module));
        }
        for (const auto& p : c.placements)
            if (!c.has_roi || p.inside(c.roi)) c.expected_texts.push_back(p.text);
        std::sort(c.expected_texts.begin(), c.expected_texts.end());
    }
    return cases;
}

std::vector<unsigned char> render(const Case& c) {
    const int step = c.stride ? c.stride : c.width * bytes_per_pixel(c.format);
    if (uint64_t(step) * c.height > SIZE_MAX) throw std::invalid_argument("image size overflow");
    std::vector<unsigned char> pixels(size_t(step) * c.height, 255);
    for (const auto& p : c.placements)
        render_qr_onto_canvas(pixels, c.width, c.height, step, c.format, p.matrix, p.dim, p.offset_x, p.offset_y,
                              p.module_size, p.quiet_zone, false, p.gradient, c.row_order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP);
    return pixels;
}

#ifdef ZZT_ENABLE_INFERENCE_PROFILING
struct ProfileAccumulator {
    using Profile = zzt::qrcode::profile::Profile;
    template<typename T>
    struct Metric {
        const char* name;
        T Profile::*field;
        uint64_t sum = 0;
    };

    Metric<uint64_t> timings[12] = {
        {"prep_ms", &Profile::prep_ns}, {"ssd_resize_ms", &Profile::ssd_resize_ns},
        {"ssd_infer_ms", &Profile::ssd_infer_ns}, {"ssd_postprocess_ms", &Profile::ssd_postprocess_ns},
        {"crop_ms", &Profile::crop_ns}, {"scale_ms", &Profile::scale_ns},
        {"sr_prepare_ms", &Profile::sr_prepare_ns}, {"sr_infer_ms", &Profile::sr_infer_ns},
        {"sr_output_ms", &Profile::sr_output_ns}, {"zxing_ms", &Profile::zxing_ns},
        {"result_ms", &Profile::result_ns}, {"total_ms", &Profile::total_ns}
    };
    Metric<uint32_t> counts[6] = {
        {"ssd_candidate_count", &Profile::ssd_candidate_count}, {"scale_attempts", &Profile::scale_attempts},
        {"sr_calls", &Profile::sr_calls}, {"zxing_calls", &Profile::zxing_calls},
        {"binarizer_attempts", &Profile::binarizer_attempts}, {"decoded_count", &Profile::decoded_count}
    };
    int samples = 0;
    uint64_t other_ns = 0, crop_pixels = 0, sr_input_pixels = 0;
    std::pair<int, int> last_size{};
    std::vector<std::pair<int, int>> sizes;

    void record(const Profile& p) {
        ++samples;
        for (auto& m : timings) m.sum += p.*m.field;
        for (auto& m : counts) m.sum += p.*m.field;
        crop_pixels += p.crop_pixels;
        sr_input_pixels += p.sr_input_pixels;
        const auto stages = zzt::qrcode::profile::sum_stage_ns(p);
        if (stages > p.total_ns) throw std::runtime_error("overlapping inference timings");
        other_ns += p.total_ns - stages;
        last_size = {p.ssd_input_width, p.ssd_input_height};
        if (last_size.first && last_size.second && std::find(sizes.begin(), sizes.end(), last_size) == sizes.end())
            sizes.push_back(last_size);
    }

    void write(std::ostream& out) const {
        using zzt::qrcode::profile::ns_to_ms;
        out << "{\"samples\":" << samples;
        for (auto& m : timings) out << ",\"" << m.name << "\":" << ns_to_ms(m.sum) / samples;
        for (auto& m : counts) out << ",\"" << m.name << "\":" << double(m.sum) / samples;
        out << ",\"other_ms\":" << ns_to_ms(other_ns) / samples
            << ",\"crop_pixels\":" << double(crop_pixels) / samples
            << ",\"sr_input_pixels\":" << double(sr_input_pixels) / samples
            << ",\"ssd_input_width\":" << last_size.first << ",\"ssd_input_height\":" << last_size.second
            << ",\"ssd_input_sizes\":[";
        for (size_t i = 0; i < sizes.size(); ++i) {
            if (i) out << ',';
            out << '[' << sizes[i].first << ',' << sizes[i].second << ']';
        }
        out << "]}";
    }
};
#endif

struct Phase {
    double sum = 0;
    int count = 0;
    void record(std::string_view text, std::string_view key) {
        const auto i = text.find(key);
        if (i == text.npos) return;
        // The timing field is a non-negative decimal followed by a space.
        double value = 0, scale = 1;
        bool fractional = false;
        for (char ch : text.substr(i + key.size())) {
            if (ch == '.') fractional = true;
            else if (ch >= '0' && ch <= '9') {
                value = value * 10 + (ch - '0');
                if (fractional) scale *= 10;
            } else break;
        }
        sum += value / scale;
        ++count;
    }
    double mean() const { return count ? sum / count : 0; }
};
struct Run {
    Phase prep, detect;
    zzt_qrcode_logger_h logger = nullptr;
    zzt_qrcode_detector_h detector = nullptr;
    ~Run() {
        if (detector) zzt_qrcode_release_detector(detector);
        if (logger) zzt_qrcode_release_logger(logger);
    }
    static void ZZT_QRCODE_CALLBACK log(const zzt_qrcode_log_event_t* event, void* user) {
        if (event->level != ZZT_QRCODE_LOG_LEVEL_VERBOSE) return;
        auto& run = *static_cast<Run*>(user);
        std::string_view text(event->message, event->message_len);
        run.prep.record(text, "pixel conversion/prep duration: ");
        run.detect.record(text, "internal detectAndDecode duration: ");
    }
};

void check(zzt_qrcode_error_t status) {
    if (status != ZZT_QRCODE_OK) throw std::runtime_error("native error " + std::to_string(status));
}
double elapsed(Clock::time_point start) {
    return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}

struct ResultGuard {
    zzt_qrcode_result_h handle = nullptr;
    ~ResultGuard() { if (handle) zzt_qrcode_release_result(handle); }
    void release() {
        auto status = zzt_qrcode_release_result(handle);
        handle = nullptr;
        check(status);
    }
};

void benchmark(const Case& c, const Options& o, std::ostream& out) {
    std::vector<unsigned char> bytes;
    size_t size;
    if (c.width) {
        bytes = render(c);
        size = bytes.size();
    } else {
        std::ifstream in(o.path, std::ios::binary | std::ios::ate);
        const std::streamoff length = in.tellg();
        if (length < 1 || length > INT_MAX) throw std::runtime_error("cannot read input or invalid size");
        size = static_cast<size_t>(length);
        if (o.data) {
            bytes.resize(size);
            if (!in.seekg(0).read(reinterpret_cast<char*>(bytes.data()), length)) throw std::runtime_error("read failed");
        }
    }
    Run run;
    check(zzt_qrcode_create_logger(&run.logger));
    zzt_qrcode_log_sink_id_t id;
    zzt_qrcode_log_sink_options_t sink = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
    sink.callback = Run::log;
    sink.user_data = &run;
    sink.min_level = ZZT_QRCODE_LOG_LEVEL_ERROR;
    check(zzt_qrcode_logger_add_sink(run.logger, &sink, &id));
    zzt_qrcode_detector_options_t opts = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    opts.logger = run.logger;
    const auto start = Clock::now();
    check(zzt_qrcode_create_detector_with_options(&opts, &run.detector));
    const double init = elapsed(start);
    std::vector<std::string> texts;
    int last_count = 0;
    auto decode = [&](double* duration = nullptr, bool measured = false) {
        ResultGuard guard;
        auto& result = guard.handle;
        const auto before = Clock::now();
        if (c.has_roi)
            check(zzt_qrcode_detect_and_decode_pixels_roi(run.detector, bytes.data(), c.format, c.width, c.height,
                                                          c.stride, static_cast<zzt_qrcode_row_order_t>(c.row_order),
                                                          &c.roi, &result));
        else if (c.width && c.row_order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP)
            check(zzt_qrcode_detect_and_decode_pixels_ex(run.detector, bytes.data(), c.format, c.width, c.height,
                                                         c.stride, ZZT_QRCODE_ROW_ORDER_BOTTOM_UP, &result));
        else if (c.width) check(zzt_qrcode_detect_and_decode_pixels(run.detector, bytes.data(), c.format,
                                                                    c.width, c.height, c.stride, &result));
        else if (o.data) check(zzt_qrcode_detect_and_decode_data(run.detector, bytes.data(), int(size), &result));
        else check(zzt_qrcode_detect_and_decode_path_u8(run.detector, reinterpret_cast<const char8_t*>(o.path.c_str()), &result));
        if (duration) *duration = elapsed(before);
        int count = 0;
        check(zzt_qrcode_get_result_size(result, &count));
        if (measured) last_count = count;
        bool hit = count > 0;
        if (c.expected >= 0) {
            texts.resize(count);
            for (int i = 0; i < count; ++i) {
                int length = 0;
                check(zzt_qrcode_get_result_text(result, i, nullptr, &length));
                texts[i].resize(length);
                check(zzt_qrcode_get_result_text(result, i, texts[i].data(), &length));
                texts[i].pop_back(); // C API includes the terminator.
            }
            std::sort(texts.begin(), texts.end());
            hit = texts == c.expected_texts;
        }
        guard.release();
        if (o.smoke && !hit) throw std::runtime_error(c.name + ": unexpected QR results");
        return hit;
    };
    double cold;
    decode(&cold);
    for (int i = 0; i < o.warmup; ++i) decode();
    std::vector<double> samples(o.iterations);
    int hits = 0;
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
    ProfileAccumulator profile;
#endif
    for (double& sample : samples) {
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
        zzt_qrcode_inference_profile_t call{};
        zzt::qrcode::profile::CaptureScope capture(&call);
#endif
        hits += decode(&sample, true);
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
        profile.record(call);
#endif
    }
    check(zzt_qrcode_logger_set_sink_level(run.logger, id, ZZT_QRCODE_LOG_LEVEL_VERBOSE));
    for (int i = 0; i < std::min(o.iterations, 5); ++i) decode();
    check(zzt_qrcode_logger_set_sink_level(run.logger, id, ZZT_QRCODE_LOG_LEVEL_ERROR));
    std::sort(samples.begin(), samples.end());
    const double mean = std::accumulate(samples.begin(), samples.end(), 0.0) / samples.size();
    double sq_sum = 0;
    for (double t : samples) sq_sum += (t - mean) * (t - mean);
    const double stddev = samples.size() > 1 ? std::sqrt(sq_sum / (samples.size() - 1)) : 0.0;
    auto percentile = [&](double p) {
        return samples[std::min(samples.size() - 1, size_t(std::ceil(samples.size() * p)) - 1)];
    };
    out << std::fixed << std::setprecision(6) << "{\"scenario\":\"" << c.name << "\",\"row_order\":\""
        << (c.row_order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP ? "bottom-up" : "top-down")
        << "\",\"input_bytes\":" << size
        << ",\"iterations\":" << o.iterations << ",\"detector_init_ms\":" << init << ",\"cold_first_ms\":" << cold
        << ",\"p50_ms\":" << percentile(.50) << ",\"p95_ms\":" << percentile(.95) << ",\"mean_ms\":" << mean
        << ",\"p99_ms\":" << percentile(.99) << ",\"stddev_ms\":" << stddev
        << ",\"min_ms\":" << samples.front() << ",\"max_ms\":" << samples.back() << ",\"fps\":" << 1000 / mean
        << ",\"hit_rate\":" << double(hits) / samples.size() << ",\"prep_ms\":" << run.prep.mean()
        << ",\"detect_decode_ms\":" << run.detect.mean() << ",\"roi\":";
    if (c.has_roi)
        out << "{\"x\":" << c.roi.x << ",\"y\":" << c.roi.y
            << ",\"width\":" << c.roi.width << ",\"height\":" << c.roi.height << '}';
    else out << "null";
    out << ",\"active_pixels\":" << (c.has_roi ? uint64_t(c.roi.width) * c.roi.height : uint64_t(c.width) * c.height)
        << ",\"expected_count\":" << (c.expected < 0 ? -1 : int(c.expected_texts.size()))
        << ",\"last_decoded_count\":" << last_count;
#ifdef ZZT_ENABLE_INFERENCE_PROFILING
    out << ",\"profiling_enabled\":true,\"profile\":";
    profile.write(out);
#else
    out << ",\"profiling_enabled\":false,\"profile\":null";
#endif
    out << '}';
}
} // namespace

int main(int argc, char** argv) try {
    auto options = parse(argc, argv);
    auto cases = scenarios(options);
    std::ofstream file;
    if (!options.json.empty()) {
        file.exceptions(std::ios::badbit | std::ios::failbit);
        file.open(options.json);
    }
    std::ostream& out = file.is_open() ? file : std::cout;
    out << "[\n";
    for (auto& c : cases) {
        if (&c != &cases.front()) out << ",\n";
        benchmark(c, options, out);
    }
    out << "\n]\n" << std::flush;
    return 0;
} catch (const std::invalid_argument& e) {
    std::cerr << e.what() << '\n';
    return 2;
} catch (const std::exception& e) {
    std::cerr << e.what() << '\n';
    return 1;
}
