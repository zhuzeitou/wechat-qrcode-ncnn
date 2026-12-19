#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

#include "zzt_qrcode/qrcode.h"

#define CHECK_ENUM_ABI(T) _Static_assert(sizeof(T) == 4 && _Alignof(T) == 4, #T " ABI")
CHECK_ENUM_ABI(zzt_qrcode_pixel_format_t);
CHECK_ENUM_ABI(zzt_qrcode_row_order_t);
CHECK_ENUM_ABI(zzt_qrcode_error_t);
CHECK_ENUM_ABI(zzt_qrcode_log_level_t);
CHECK_ENUM_ABI(zzt_qrcode_detector_log_flags_t);

#ifdef ZZT_QRCODE_ENUM_BASE
#error "ZZT_QRCODE_ENUM_BASE must not leak from qrcode.h"
#endif

static void ZZT_QRCODE_CALLBACK noop_log(const zzt_qrcode_log_event_t *event, void *user_data) {
    (void)event;
    (void)user_data;
}

#define CHECK(condition) do { \
    if (!(condition)) { \
        fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #condition); \
        return 1; \
    } \
} while (0)

static int check_result(zzt_qrcode_error_t status, zzt_qrcode_error_t expected,
                        zzt_qrcode_result_h result) {
    CHECK(status == expected);
    if (status == ZZT_QRCODE_OK) {
        CHECK(result != NULL);
        CHECK(zzt_qrcode_release_result(result) == ZZT_QRCODE_OK);
    } else {
        CHECK(result == NULL);
    }
    return 0;
}

int test_c_api_enum_abi_from_c(void) {
    static const struct {
        int32_t format, order;
        zzt_qrcode_error_t expected;
    } cases[] = {
        {ZZT_QRCODE_PIXEL_GRAY, ZZT_QRCODE_ROW_ORDER_TOP_DOWN, ZZT_QRCODE_OK},
        {ZZT_QRCODE_PIXEL_BGRA, ZZT_QRCODE_ROW_ORDER_BOTTOM_UP, ZZT_QRCODE_OK},
        {INT32_MIN, 0, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
        {-1, 0, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
        {7, 0, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
        {99, 0, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
        {INT32_MAX, 0, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
        {0, INT32_MIN, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
        {0, -1, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
        {0, 2, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
        {0, INT32_MAX, ZZT_QRCODE_ERROR_INVALID_ARGUMENT},
    };
    const unsigned char pixels[4] = {0};
    const zzt_qrcode_region_t region = {0, 0, 1, 1};
    zzt_qrcode_detector_h detector = zzt_qrcode_create_detector();
    CHECK(detector != NULL);
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        const zzt_qrcode_pixel_format_t format = (zzt_qrcode_pixel_format_t)cases[i].format;
        const zzt_qrcode_row_order_t order = (zzt_qrcode_row_order_t)cases[i].order;
        const zzt_qrcode_error_t expected = cases[i].expected;
        const zzt_qrcode_result_h initial = expected == ZZT_QRCODE_OK ? NULL : (zzt_qrcode_result_h)(uintptr_t)1;
        zzt_qrcode_result_h result = initial;
        zzt_qrcode_error_t status;
        if (order == ZZT_QRCODE_ROW_ORDER_TOP_DOWN) {
            status = zzt_qrcode_detect_and_decode_pixels(detector, pixels, format, 1, 1, 0, &result);
            CHECK(check_result(status, expected, result) == 0);
        }
        result = initial;
        status = zzt_qrcode_detect_and_decode_pixels_ex(detector, pixels, format, 1, 1, 0, order, &result);
        CHECK(check_result(status, expected, result) == 0);
        result = initial;
        status = zzt_qrcode_detect_and_decode_pixels_roi(detector, pixels, format, 1, 1, 0, order, &region, &result);
        CHECK(check_result(status, expected, result) == 0);
    }
    CHECK(zzt_qrcode_release_detector(detector) == ZZT_QRCODE_OK);

    zzt_qrcode_logger_h logger = NULL;
    zzt_qrcode_log_sink_id_t runtime_id, custom_id;
    zzt_qrcode_log_sink_options_t options = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
    options.callback = noop_log;
    CHECK(zzt_qrcode_create_logger(&logger) == ZZT_QRCODE_OK);
    CHECK(zzt_qrcode_add_runtime_log_sink(&options, &runtime_id) == ZZT_QRCODE_OK);
    CHECK(zzt_qrcode_logger_add_sink(logger, &options, &custom_id) == ZZT_QRCODE_OK);
    const int32_t levels[] = {INT32_MIN, -1, 0, 4, 5, 8, 99, INT32_MAX};
    for (size_t i = 0; i < sizeof(levels) / sizeof(levels[0]); ++i) {
        const zzt_qrcode_log_level_t level = (zzt_qrcode_log_level_t)levels[i];
        const zzt_qrcode_error_t expected = levels[i] == 0 || levels[i] == 4
                ? ZZT_QRCODE_OK : ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        CHECK(zzt_qrcode_set_runtime_log_sink_level(runtime_id, level) == expected);
        CHECK(zzt_qrcode_logger_set_sink_level(logger, custom_id, level) == expected);
    }
    CHECK(zzt_qrcode_remove_runtime_log_sink(runtime_id) == ZZT_QRCODE_OK);
    CHECK(zzt_qrcode_logger_remove_sink(logger, custom_id) == ZZT_QRCODE_OK);
    CHECK(zzt_qrcode_release_logger(logger) == ZZT_QRCODE_OK);
    return 0;
}
