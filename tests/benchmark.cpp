#include "qr_test_fixtures.h"

#include <algorithm>
#include <charconv>
#include <chrono>
#include <climits>
#include <cmath>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <numeric>
#include <stdexcept>
#include <string>
#include <string_view>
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
};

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
        else if (arg == "--include-4k") o.include4k = true;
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
    if (o.smoke) {
        o.warmup = 1;
        o.iterations = 2;
    }
    return o;
}

struct Case {
    std::string name;
    int width, height;
    Format format;
    int stride = 0, expected = 1;
    int row_order = ZZT_QRCODE_ROW_ORDER_TOP_DOWN;
};

std::vector<Case> scenarios(const Options& o) {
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
    if (o.smoke) return {all[0], all[1]};
    if (!o.path.empty()) return {{o.data ? "input-data" : "input",0,0,gray,0,-1}};
    if (o.width || o.height || o.stride) {
        auto format = o.format < 0 ? gray : static_cast<Format>(o.format);
        const auto row = int64_t(o.width) * bytes_per_pixel(format);
        if (std::min(o.width, o.height) < 29 || row > INT_MAX || (o.stride && o.stride < row))
            throw std::invalid_argument("custom canvas requires width and height >= 29 and a valid stride");
        const int row_order = o.row_order < 0 ? ZZT_QRCODE_ROW_ORDER_TOP_DOWN : o.row_order;
        return {{"custom_"s + formats[format], o.width, o.height, format, o.stride, 1, row_order}};
    }
    if (o.include4k) {
        all.push_back({"4k_gray_packed_none",3840,2160,gray,0,0});
        all.push_back({"4k_gray_packed_single",3840,2160,gray});
        all.push_back({"4k_rgba_packed_single",3840,2160,rgba});
    }
    all.erase(std::remove_if(all.begin(), all.end(), [&](const Case& c) {
        return (o.format >= 0 && c.format != o.format) || (o.row_order >= 0 && c.row_order != o.row_order) ||
               (o.scenario != "all" && c.name != o.scenario);
    }), all.end());
    if (all.empty()) throw std::invalid_argument("no matching scenarios");
    return all;
}

std::vector<unsigned char> render(const Case& c) {
    int step = c.stride ? c.stride : c.width * bytes_per_pixel(c.format);
    if (uint64_t(step) * c.height > SIZE_MAX) throw std::invalid_argument("image size overflow");
    std::vector<unsigned char> pixels(size_t(step) * c.height, 255);
    if (!c.expected) return pixels;
    const int module = c.name == "1080p_gray_packed_small" ? 3 : std::max(1, std::min(c.width, c.height) / 60);
    auto draw = [&](const char* const* qr, int dim, int cx) {
        int half = (dim + 8) * module / 2;
        render_qr_onto_canvas(pixels, c.width, c.height, step, c.format, qr, dim, cx - half,
                              c.height / 2 - half, module, 4, false, c.name == "1080p_gray_packed_lowcontrast",
                              c.row_order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP);
    };
    draw(kQrV1Hello, 21, c.width / (c.expected == 2 ? 4 : 2));
    if (c.expected == 2) draw(kQrV2Test, 25, c.width * 3 / 4);
    return pixels;
}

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
    auto decode = [&]() {
        zzt_qrcode_result_h result = nullptr;
        if (c.width && c.row_order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP)
            check(zzt_qrcode_detect_and_decode_pixels_ex(run.detector, bytes.data(), c.format, c.width, c.height,
                                                         c.stride, ZZT_QRCODE_ROW_ORDER_BOTTOM_UP, &result));
        else if (c.width) check(zzt_qrcode_detect_and_decode_pixels(run.detector, bytes.data(), c.format,
                                                                    c.width, c.height, c.stride, &result));
        else if (o.data) check(zzt_qrcode_detect_and_decode_data(run.detector, bytes.data(), int(size), &result));
        else check(zzt_qrcode_detect_and_decode_path_u8(run.detector, reinterpret_cast<const char8_t*>(o.path.c_str()), &result));
        int count = 0;
        auto status = zzt_qrcode_get_result_size(result, &count);
        check(zzt_qrcode_release_result(result));
        check(status);
        const bool hit = c.expected < 0 ? count > 0 : count == c.expected;
        if (o.smoke && !hit) throw std::runtime_error(c.name + ": unexpected QR count " + std::to_string(count));
        return hit;
    };
    const auto first = Clock::now();
    decode();
    const double cold = elapsed(first);
    for (int i = 0; i < o.warmup; ++i) decode();
    std::vector<double> samples(o.iterations);
    int hits = 0;
    for (double& sample : samples) {
        const auto before = Clock::now();
        hits += decode();
        sample = elapsed(before);
    }
    check(zzt_qrcode_logger_set_sink_level(run.logger, id, ZZT_QRCODE_LOG_LEVEL_VERBOSE));
    for (int i = 0; i < std::min(o.iterations, 5); ++i) decode();
    check(zzt_qrcode_logger_set_sink_level(run.logger, id, ZZT_QRCODE_LOG_LEVEL_ERROR));
    std::sort(samples.begin(), samples.end());
    const double mean = std::accumulate(samples.begin(), samples.end(), 0.0) / samples.size();
    auto percentile = [&](double p) { return samples[size_t(std::ceil(samples.size() * p)) - 1]; };
    out << std::fixed << std::setprecision(6) << "{\"scenario\":\"" << c.name << "\",\"row_order\":\""
        << (c.row_order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP ? "bottom-up" : "top-down")
        << "\",\"input_bytes\":" << size
        << ",\"iterations\":" << o.iterations << ",\"detector_init_ms\":" << init << ",\"cold_first_ms\":" << cold
        << ",\"p50_ms\":" << percentile(.50) << ",\"p95_ms\":" << percentile(.95) << ",\"mean_ms\":" << mean
        << ",\"min_ms\":" << samples.front() << ",\"max_ms\":" << samples.back() << ",\"fps\":" << 1000 / mean
        << ",\"hit_rate\":" << double(hits) / samples.size() << ",\"prep_ms\":" << run.prep.mean()
        << ",\"detect_decode_ms\":" << run.detect.mean() << '}';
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
