#ifndef ZZT_QRCODE_TESTS_QR_TEST_FIXTURES_H
#define ZZT_QRCODE_TESTS_QR_TEST_FIXTURES_H

#include <algorithm>
#include <climits>
#include <cstddef>
#include <cstdint>
#include <vector>

#include "zzt_qrcode/qrcode.h"

// Shared synthetic QR fixtures used by the native validation and benchmark
// harnesses. All helpers are deterministic and depend only on the public C API.
namespace zzt::test_fixtures {

inline const char *const kQrV1Hello[21] = {
    "#######..#.##.#######",
    "#.....#.#...#.#.....#",
    "#.###.#..#..#.#.###.#",
    "#.###.#.......#.###.#",
    "#.###.#.#..##.#.###.#",
    "#.....#..#.#..#.....#",
    "#######.#.#.#.#######",
    ".....................",
    "#.#.#.#..##.#...#..#.",
    "##..##..##.#.#.#....#",
    "####.#######.###.#...",
    "####.#.#.#.###.#####.",
    "..##.#####.#.###..#.#",
    "........#.#...#...#.#",
    "#######..##.#...#.#..",
    "#.....#..##...#...###",
    "#.###.#.##..#.#.#.#.#",
    "#.###.#....#.#.#.#.#.",
    "#.###.#.####.###..#.#",
    "#.....#...####.###.##",
    "#######.##.#.###..#.#",
};

inline const char *const kQrV2Test[25] = {
    "#######.#....#..#.#######",
    "#.....#.#..###..#.#.....#",
    "#.###.#.##..#...#.#.###.#",
    "#.###.#.###.##.#..#.###.#",
    "#.###.#..##.#.#.#.#.###.#",
    "#.....#.###..#..#.#.....#",
    "#######.#.#.#.#.#.#######",
    "..........##..##.........",
    "##..###...#.#.#....#.####",
    "#....#..#....#..#.#.##.##",
    "..#...#..##....##....##..",
    ".#####.#.#..#..#...#.####",
    "#..#.###...#..#.#.###.#..",
    "#.####.####.##..#...#####",
    "...####.##.##..#..###.#..",
    "...#...###.#...#...##.###",
    "###...#..##.#.########...",
    "........##...#..#...#..##",
    "#######..##.....#.#.#.#..",
    "#.....#.##..#.###...#.###",
    "#.###.#.#..#.##.######.##",
    "#.###.#..#..#.#.#####..##",
    "#.###.#..########..#.#.#.",
    "#.....#.#.##.#.....##.##.",
    "#######.###.##.....##..##",
};

inline int bytes_per_pixel(zzt_qrcode_pixel_format_t format) {
    if (format == ZZT_QRCODE_PIXEL_GRAY) return 1;
    if (format == ZZT_QRCODE_PIXEL_RGB || format == ZZT_QRCODE_PIXEL_BGR) return 3;
    if (format == ZZT_QRCODE_PIXEL_RGBA || format == ZZT_QRCODE_PIXEL_BGRA ||
        format == ZZT_QRCODE_PIXEL_ARGB || format == ZZT_QRCODE_PIXEL_ABGR) return 4;
    return 0;
}

struct PixelRegion {
    int x = 0, y = 0, width = 0, height = 0;

    bool fits(int image_width, int image_height) const {
        return x >= 0 && y >= 0 && width > 0 && height > 0 &&
               x <= image_width && y <= image_height &&
               width <= image_width - x && height <= image_height - y;
    }
};

struct PixelRegionSlice {
    const unsigned char *pixels = nullptr;
    int width = 0, height = 0, stride = 0;
};

// The origin is always top-left; only the memory offset depends on row order.
inline bool slice_pixel_region(const unsigned char *pixels, zzt_qrcode_pixel_format_t format,
                               int image_width, int image_height, int image_stride,
                               zzt_qrcode_row_order_t row_order, const PixelRegion &region,
                               PixelRegionSlice &out_slice) {
    out_slice = {};
    const int bpp = bytes_per_pixel(format);
    if (!pixels || !bpp || !region.fits(image_width, image_height) ||
        (row_order != ZZT_QRCODE_ROW_ORDER_TOP_DOWN && row_order != ZZT_QRCODE_ROW_ORDER_BOTTOM_UP))
        return false;
    const uint64_t row = uint64_t(image_width) * bpp;
    if (row > INT_MAX || image_stride < 0 || (image_stride && uint64_t(image_stride) < row)) return false;
    const uint64_t step = image_stride ? uint64_t(image_stride) : row;
    if (uint64_t(image_height - 1) * step > SIZE_MAX - row) return false;
    const int first = row_order == ZZT_QRCODE_ROW_ORDER_BOTTOM_UP
                      ? image_height - region.y - region.height : region.y;
    // A packed parent still needs an explicit stride for a narrower view.
    const size_t offset = size_t(first * step + uint64_t(region.x) * bpp);
    out_slice = {pixels + offset, region.width, region.height, int(step)};
    return true;
}

inline zzt_qrcode_error_t detect_and_decode_pixel_region(
        zzt_qrcode_detector_h detector, const unsigned char *pixels, zzt_qrcode_pixel_format_t format,
        int image_width, int image_height, int image_stride, zzt_qrcode_row_order_t row_order,
        const PixelRegion *region, zzt_qrcode_result_h *out_result) {
    if (!out_result) return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    *out_result = nullptr;
    PixelRegionSlice view{pixels, image_width, image_height, image_stride};
    if (region && !slice_pixel_region(pixels, format, image_width, image_height, image_stride, row_order, *region, view))
        return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    return zzt_qrcode_detect_and_decode_pixels_ex(detector, view.pixels, format, view.width, view.height,
                                                  view.stride, row_order, out_result);
}

inline void translate_region_points(std::vector<float> &points, const PixelRegion &region) {
    for (size_t i = 0; i + 1 < points.size(); i += 2) {
        points[i] += float(region.x);
        points[i + 1] += float(region.y);
    }
}

inline void write_pixel(unsigned char *px, zzt_qrcode_pixel_format_t format, unsigned char v) {
    if (format == ZZT_QRCODE_PIXEL_GRAY) {
        px[0] = v;
    } else if (format == ZZT_QRCODE_PIXEL_RGB || format == ZZT_QRCODE_PIXEL_BGR) {
        px[0] = v;
        px[1] = v;
        px[2] = v;
    } else if (format == ZZT_QRCODE_PIXEL_ARGB) {
        px[0] = 0xAA;
        px[1] = v;
        px[2] = v;
        px[3] = v;
    } else if (format == ZZT_QRCODE_PIXEL_ABGR) {
        px[0] = 0x55;
        px[1] = v;
        px[2] = v;
        px[3] = v;
    } else {
        px[0] = v;
        px[1] = v;
        px[2] = v;
        px[3] = 0xFF;
    }
}

// Renders a QR module matrix into `buffer`. Logical (top-down) row `y` is
// written at memory row `y`, or at `canvas_h - 1 - y` when `bottom_up` is true
// so the buffer matches a bottom-up scanline order (e.g. OpenGL/Unity
// textures). `row_bytes` is the full stride of one memory row.
inline void render_qr_onto_canvas(std::vector<unsigned char> &buffer,
                                  int canvas_w,
                                  int canvas_h,
                                  int row_bytes,
                                  zzt_qrcode_pixel_format_t format,
                                  const char *const *matrix,
                                  int dim,
                                  int offset_x,
                                  int offset_y,
                                  int module_size,
                                  int quiet_zone,
                                  bool mirrored = false,
                                  bool gradient = false,
                                  bool bottom_up = false) {
    const int bpp = bytes_per_pixel(format);
    const int box_px = (dim + 2 * quiet_zone) * module_size;
    for (int ly = 0; ly < box_px; ++ly) {
        const int y = offset_y + ly;
        if (y < 0 || y >= canvas_h) continue;
        const int my = ly / module_size - quiet_zone;
        const size_t mem_y = static_cast<size_t>(bottom_up ? (canvas_h - 1 - y) : y);
        unsigned char *row = buffer.data() + mem_y * static_cast<size_t>(row_bytes);
        for (int lx = 0; lx < box_px; ++lx) {
            const int x = offset_x + lx;
            if (x < 0 || x >= canvas_w) continue;
            int mx = lx / module_size - quiet_zone;
            if (mirrored && mx >= 0 && mx < dim) {
                mx = dim - 1 - mx;
            }
            const bool black = (mx >= 0 && mx < dim && my >= 0 && my < dim && matrix[my][mx] == '#');
            unsigned char v = black ? 0u : 255u;
            if (gradient) {
                const int white_v = 120 + (120 * x) / (std::max)(1, canvas_w - 1);
                const int black_v = (std::max)(0, white_v - 100);
                v = static_cast<unsigned char>(black ? black_v : white_v);
            }
            write_pixel(row + static_cast<size_t>(x) * static_cast<size_t>(bpp), format, v);
        }
    }
}

}  // namespace zzt::test_fixtures

#endif  // ZZT_QRCODE_TESTS_QR_TEST_FIXTURES_H
