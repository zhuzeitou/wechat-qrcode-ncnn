#ifndef ZZT_QRCODE_H
#define ZZT_QRCODE_H
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
#include <version>
#ifndef __cpp_lib_char8_t
using char8_t = unsigned char;
#endif
#else
typedef uint8_t char8_t;
typedef uint16_t char16_t;
typedef uint32_t char32_t;
#endif

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Opaque handle definition
 */
struct zzt_qrcode_detector_t;
struct zzt_qrcode_result_t;
typedef struct zzt_qrcode_detector_t *zzt_qrcode_detector_h;
typedef struct zzt_qrcode_result_t *zzt_qrcode_result_h;

#ifdef _WIN32
#ifdef ZZT_QRCODE_EXPORT
#define ZZT_QRCODE_API __declspec(dllexport)
#else
#define ZZT_QRCODE_API __declspec(dllimport)
#endif
#else
#ifdef ZZT_QRCODE_EXPORT
#define ZZT_QRCODE_API __attribute__((visibility("default")))
#else
#define ZZT_QRCODE_API
#endif
#endif

/* A fixed base lets C++ validate unknown ABI values before interpreting them.
 * Keep ordinary C enums for callers using standards earlier than C23. */
#if defined(__cplusplus) || (defined(__STDC_VERSION__) && __STDC_VERSION__ >= 202311L)
#define ZZT_QRCODE_ENUM_BASE(type) : type
#else
#define ZZT_QRCODE_ENUM_BASE(type)
#endif

/**
 * Pixel format enum
 */
typedef enum ZZT_QRCODE_ENUM_BASE(int32_t) {
    ZZT_QRCODE_PIXEL_GRAY = 0,  // Single channel Gray
    ZZT_QRCODE_PIXEL_RGB = 1,   // 3 channels RGB
    ZZT_QRCODE_PIXEL_BGR = 2,   // 3 channels BGR
    ZZT_QRCODE_PIXEL_RGBA = 3,  // 4 channels RGBA
    ZZT_QRCODE_PIXEL_BGRA = 4,  // 4 channels BGRA
    ZZT_QRCODE_PIXEL_ARGB = 5,  // 4 channels ARGB
    ZZT_QRCODE_PIXEL_ABGR = 6   // 4 channels ABGR
} zzt_qrcode_pixel_format_t;

/** Which image row is stored at the start of the pixel buffer. */
typedef enum ZZT_QRCODE_ENUM_BASE(int32_t) {
    ZZT_QRCODE_ROW_ORDER_TOP_DOWN = 0,
    ZZT_QRCODE_ROW_ORDER_BOTTOM_UP = 1
} zzt_qrcode_row_order_t;

/** Half-open rectangle in full-image pixels, measured from the top left. */
typedef struct {
    int x;
    int y;
    int width;
    int height;
} zzt_qrcode_region_t;

/**
 * Error code enum
 */
typedef enum ZZT_QRCODE_ENUM_BASE(int32_t) {
    ZZT_QRCODE_OK = 0,                       // Success
    ZZT_QRCODE_ERROR_INVALID_HANDLE = -1,    // Invalid handle
    ZZT_QRCODE_ERROR_INVALID_INDEX = -2,     // Invalid index
    ZZT_QRCODE_ERROR_BUFFER_TOO_SMALL = -3,  // Buffer too small
    ZZT_QRCODE_ERROR_DECODE_FAILED = -4,     // Image decode failed
    ZZT_QRCODE_ERROR_INVALID_ARGUMENT = -5,  // Invalid argument (e.g. null pointer or invalid size)
    ZZT_QRCODE_ERROR_OUT_OF_MEMORY = -6,     // Out of memory
    ZZT_QRCODE_ERROR_INTERNAL = -7,          // Internal error (C++ exception)
} zzt_qrcode_error_t;

/**
 * Stable log-level ABI and severity contract. A sink receives an event only
 * when event.level >= sink.min_level.
 *
 * VERBOSE: internal decode phase timings.
 * DEBUG: one successful public decode completion summary.
 * INFO: successful detector creation and release.
 * WARN: caller-correctable input, state, handle, index, format, stride, and
 *       decode failures.
 * ERROR: allocation failure and caught native exceptions.
 */
typedef enum ZZT_QRCODE_ENUM_BASE(int32_t) {
    ZZT_QRCODE_LOG_LEVEL_VERBOSE = 0,
    ZZT_QRCODE_LOG_LEVEL_DEBUG = 1,
    ZZT_QRCODE_LOG_LEVEL_INFO = 2,
    ZZT_QRCODE_LOG_LEVEL_WARN = 3,
    ZZT_QRCODE_LOG_LEVEL_ERROR = 4,
} zzt_qrcode_log_level_t;

struct zzt_qrcode_logger_t;
typedef struct zzt_qrcode_logger_t *zzt_qrcode_logger_h;
typedef uint64_t zzt_qrcode_log_sink_id_t;

typedef struct {
    uint32_t struct_size;
    int32_t level;
    int32_t error_code;
    uint64_t detector_id;
    uint64_t result_id;
    const char *operation;
    uint32_t operation_len;
    const char *message;
    uint32_t message_len;
} zzt_qrcode_log_event_t;

#ifdef _WIN32
#define ZZT_QRCODE_CALLBACK __cdecl
#else
#define ZZT_QRCODE_CALLBACK
#endif

typedef void (ZZT_QRCODE_CALLBACK *zzt_qrcode_log_callback_t)(
        const zzt_qrcode_log_event_t *event, void *user_data);
typedef void (ZZT_QRCODE_CALLBACK *zzt_qrcode_log_user_data_destroy_t)(void *user_data);

typedef struct {
    uint32_t struct_size;
    zzt_qrcode_log_callback_t callback;
    void *user_data;
    zzt_qrcode_log_user_data_destroy_t destroy_user_data;
    int32_t min_level;
} zzt_qrcode_log_sink_options_t;

#define ZZT_QRCODE_LOG_SINK_OPTIONS_INIT \
    { (uint32_t)sizeof(zzt_qrcode_log_sink_options_t), NULL, NULL, NULL, ZZT_QRCODE_LOG_LEVEL_WARN }

ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_add_runtime_log_sink(
        const zzt_qrcode_log_sink_options_t *options, zzt_qrcode_log_sink_id_t *out_sink_id);
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_remove_runtime_log_sink(
        zzt_qrcode_log_sink_id_t sink_id);
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_set_runtime_log_sink_level(
        zzt_qrcode_log_sink_id_t sink_id, zzt_qrcode_log_level_t min_level);
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_create_logger(zzt_qrcode_logger_h *out_logger);
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_release_logger(zzt_qrcode_logger_h logger);
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_logger_add_sink(
        zzt_qrcode_logger_h logger, const zzt_qrcode_log_sink_options_t *options,
        zzt_qrcode_log_sink_id_t *out_sink_id);
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_logger_remove_sink(
        zzt_qrcode_logger_h logger, zzt_qrcode_log_sink_id_t sink_id);
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_logger_set_sink_level(
        zzt_qrcode_logger_h logger, zzt_qrcode_log_sink_id_t sink_id,
        zzt_qrcode_log_level_t min_level);

typedef enum ZZT_QRCODE_ENUM_BASE(uint32_t) {
    ZZT_QRCODE_DETECTOR_LOG_NONE = 0,
    ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME = 1u << 0,
} zzt_qrcode_detector_log_flags_t;

#undef ZZT_QRCODE_ENUM_BASE

typedef struct {
    uint32_t struct_size;
    zzt_qrcode_logger_h logger;
    uint32_t log_flags;
} zzt_qrcode_detector_options_t;

#define ZZT_QRCODE_DETECTOR_OPTIONS_INIT \
    { (uint32_t)sizeof(zzt_qrcode_detector_options_t), NULL, ZZT_QRCODE_DETECTOR_LOG_NONE }

ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_create_detector_with_options(
        const zzt_qrcode_detector_options_t *options, zzt_qrcode_detector_h *out_detector);

/**
 * Create a QR code detector instance.
 * @return Returns the detector handle, or NULL if failed.
 */
ZZT_QRCODE_API zzt_qrcode_detector_h zzt_qrcode_create_detector(void);

/**
 * Release the QR code detector instance.
 * @param detector Detector handle.
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_release_detector(zzt_qrcode_detector_h detector);

/**
 * Detect and decode from image file data in memory (supports JPEG, PNG, etc.).
 * @param detector Detector handle.
 * @param data Image file data pointer (encoded image, such as JPEG/PNG format).
 * @param data_len Data length (bytes).
 * @param out_result Pointer to the output result list handle. Must be released with zzt_qrcode_release_result after use.
 * @return ZZT_QRCODE_OK Success
 *         ZZT_QRCODE_ERROR_INVALID_HANDLE Invalid detector handle
 *         ZZT_QRCODE_ERROR_DECODE_FAILED Image decode failed
 *         ZZT_QRCODE_ERROR_INVALID_ARGUMENT Invalid argument
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_detect_and_decode_data(zzt_qrcode_detector_h detector,
                                                                  const unsigned char *data, int data_len,
                                                                  zzt_qrcode_result_h *out_result);

/**
 * Detect and decode from image file path.
 * @param detector Detector handle.
 * @param path Image file path (supports JPEG, PNG, etc.).
 * @param out_result Pointer to the output result list handle. Must be released with zzt_qrcode_release_result after use.
 * @return ZZT_QRCODE_OK Success
 *         ZZT_QRCODE_ERROR_INVALID_HANDLE Invalid detector handle
 *         ZZT_QRCODE_ERROR_DECODE_FAILED Image file read or decode failed
 *         ZZT_QRCODE_ERROR_INVALID_ARGUMENT Invalid argument
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_detect_and_decode_path_u8(zzt_qrcode_detector_h detector,
                                                                     const char8_t *path,
                                                                     zzt_qrcode_result_h *out_result);
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_detect_and_decode_path_u16(zzt_qrcode_detector_h detector,
                                                                      const char16_t *path,
                                                                      zzt_qrcode_result_h *out_result);

/**
 * Process top-down pixels. Equivalent to pixels_ex with ZZT_QRCODE_ROW_ORDER_TOP_DOWN.
 * @param detector Detector handle.
 * @param pixels Borrowed read-only data. Keep valid and unchanged until this call returns.
 * @param format Pixel format, supports GRAY/RGB/BGR/RGBA/BGRA/ARGB/ABGR.
 * @param width Image width (pixels).
 * @param height Image height (pixels).
 * @param stride Image row stride (bytes). If 0, it is automatically calculated based on width and format.
 * @param out_result Pointer to the output result list handle. Must be released with zzt_qrcode_release_result after use.
 * @return ZZT_QRCODE_OK Success
 *         ZZT_QRCODE_ERROR_INVALID_HANDLE Invalid detector handle
 *         ZZT_QRCODE_ERROR_INVALID_ARGUMENT Invalid argument (e.g. null pointer or invalid size)
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_detect_and_decode_pixels(zzt_qrcode_detector_h detector,
                                                                    const unsigned char *pixels,
                                                                    zzt_qrcode_pixel_format_t format, int width,
                                                                    int height, int stride,
                                                                    zzt_qrcode_result_h *out_result);

/**
 * Process pixels in either row order. pixels always points to the start of the
 * buffer. Keep it valid and unchanged until this synchronous call returns.
 * stride is non-negative, in bytes; zero means tightly packed rows. Padding
 * after the last row is not required. Points use top-left image coordinates
 * regardless of row order. Release a successful result with zzt_qrcode_release_result.
 * Unknown row orders return ZZT_QRCODE_ERROR_INVALID_ARGUMENT.
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_detect_and_decode_pixels_ex(
        zzt_qrcode_detector_h detector, const unsigned char *pixels, zzt_qrcode_pixel_format_t format,
        int width, int height, int stride, zzt_qrcode_row_order_t row_order, zzt_qrcode_result_h *out_result);

/**
 * Decode only pixels inside region, without expansion or full-image fallback.
 * NULL region is equivalent to pixels_ex. Coordinates and returned localization
 * points always use the full image's top-left origin, even for bottom-up rows.
 * A region must be nonempty and entirely inside the image; otherwise returns
 * ZZT_QRCODE_ERROR_INVALID_ARGUMENT and clears *out_result when supplied.
 *
 * Pass the full, read-only image and keep it unchanged until return. The caller
 * guarantees its capacity: (height - 1) * effective_stride + width * bytes_per_pixel.
 * Stride is nonnegative; zero means packed full-image rows. Last-row padding
 * is optional. Release a successful result with zzt_qrcode_release_result,
 * including an empty result (e.g. a region at most 20 pixels on either axis).
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_detect_and_decode_pixels_roi(
        zzt_qrcode_detector_h detector, const unsigned char *pixels, zzt_qrcode_pixel_format_t format,
        int width, int height, int stride, zzt_qrcode_row_order_t row_order,
        const zzt_qrcode_region_t *region, zzt_qrcode_result_h *out_result);

/**
 * Release the result list instance.
 * @param result Result list handle.
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_release_result(zzt_qrcode_result_h result);

/**
 * Get the number of QR codes in the result list.
 * @param result Result list handle.
 * @param size Pointer to output the number of QR codes.
 * @return ZZT_QRCODE_OK Success
 *         ZZT_QRCODE_ERROR_INVALID_HANDLE Invalid result handle
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_get_result_size(zzt_qrcode_result_h result, int *size);

/**
 * Get the QR code text content at the specified index.
 * @param result Result list handle.
 * @param index Result index (starts from 0).
 * @param output_text Output text buffer pointer. If NULL, only returns the required buffer size.
 * @param buffer_size Input/Output parameter. Input indicates the buffer size, output returns the actual required size (including the null terminator \0).
 * @return ZZT_QRCODE_OK Success
 *         ZZT_QRCODE_ERROR_INVALID_HANDLE Invalid result handle
 *         ZZT_QRCODE_ERROR_INVALID_INDEX Index out of bounds
 *         ZZT_QRCODE_ERROR_BUFFER_TOO_SMALL Buffer too small, required size will be written to buffer_size
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_get_result_text(zzt_qrcode_result_h result, int index, char *output_text,
                                                           int *buffer_size);

/**
 * Get the QR code ZXing localization points at the specified index.
 * @param result Result list handle.
 * @param index Result index (starts from 0).
 * @param output_point Output coordinate array in order x0, y0, x1, y1, ... representing [bottomLeft, topLeft, topRight] (3 points / 6 floats for Version 1 or when no alignment pattern is used) or [bottomLeft, topLeft, topRight, alignmentPattern] (4 points / 8 floats for Version >= 2 with an alignment pattern). If NULL, only returns the required array size.
 * @param buffer_size Input/Output parameter. Input indicates array capacity (number of float elements), output returns the actual required array size (6 or 8 floats).
 * @return ZZT_QRCODE_OK Success
 *         ZZT_QRCODE_ERROR_INVALID_HANDLE Invalid result handle
 *         ZZT_QRCODE_ERROR_INVALID_INDEX Index out of bounds
 *         ZZT_QRCODE_ERROR_BUFFER_TOO_SMALL Array too small, required size will be written to buffer_size
 */
ZZT_QRCODE_API zzt_qrcode_error_t zzt_qrcode_get_result_points(zzt_qrcode_result_h result, int index, float *output_point,
                                                             int *buffer_size);

#ifdef __cplusplus
}
#endif

#endif  // ZZT_QRCODE_H
