#include <jni.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <threads.h>
#include <limits.h>
#ifdef __ANDROID__
#include <android/bitmap.h>
#endif

#include "zzt_qrcode/qrcode.h"

static inline jlong handle_to_jlong(const void *handle) {
    return (jlong) (uintptr_t) handle;
}

static inline zzt_qrcode_detector_h jlong_to_detector(jlong handle) {
#if UINTPTR_MAX < UINT64_MAX
    if ((uint64_t) handle > (uint64_t) UINTPTR_MAX) {
        return NULL;
    }
#endif
    return (zzt_qrcode_detector_h) (uintptr_t) handle;
}

static inline zzt_qrcode_result_h jlong_to_result(jlong handle) {
#if UINTPTR_MAX < UINT64_MAX
    if ((uint64_t) handle > (uint64_t) UINTPTR_MAX) {
        return NULL;
    }
#endif
    return (zzt_qrcode_result_h) (uintptr_t) handle;
}

static thread_local zzt_qrcode_error_t last_error = ZZT_QRCODE_OK;

static inline zzt_qrcode_logger_h jlong_to_logger(jlong handle) {
#if UINTPTR_MAX < UINT64_MAX
    if ((uint64_t) handle > UINTPTR_MAX) return NULL;
#endif
    return (zzt_qrcode_logger_h) (uintptr_t) handle;
}

typedef struct NativeLogSinkContext {
    JavaVM *jvm;
    jobject sink_global_ref;
    jlong lifetime_token;
    zzt_qrcode_logger_h logger;
    zzt_qrcode_log_sink_id_t sink_id;
    struct NativeLogSinkContext *prev, *next;
    int registered;
} NativeLogSinkContext;

/* Only the unload registry is shared. Core owns each successfully added
 * context until destroy_user_data, including during callback-origin removal. */
static mtx_t g_log_mutex;
static cnd_t g_log_cv;
static NativeLogSinkContext *g_active_sinks;
static size_t g_live_contexts;
static int g_unloading;
static jweak g_log_class;
static jmethodID g_log_method;
static jmethodID g_destroy_method;
static const jchar empty_jchar[] = {0};

/**
 * Convert standard UTF-8 to UTF-16 (BMP + Surrogate Pairs)
 * Insert 0xFFFD character when handling invalid sequences, and resync as much as possible.
 * @param src UTF-8 input byte stream
 * @param src_len Exact byte count including embedded NULs, excluding any C terminator.
 * @param dst UTF-16 output buffer
 * @param dst_max Maximum code units in output buffer
 * @return Number of uint16_t written to dst
 */
static int utf8_to_utf16(const char8_t *src, int src_len, char16_t *dst, int dst_max) {
    if (!src || src_len <= 0 || !dst || dst_max <= 0) return 0;

    int i = 0;
    int out = 0;
    while (i < src_len && out < dst_max) {
        char32_t cp = 0;
        int len = 0;
        unsigned char b = src[i];

        if (b < 0x80) {
            cp = b;
            len = 1;
        } else if ((b & 0xE0) == 0xC0) {
            cp = b & 0x1F;
            len = 2;
        } else if ((b & 0xF0) == 0xE0) {
            cp = b & 0x0F;
            len = 3;
        } else if ((b & 0xF8) == 0xF0) {
            cp = b & 0x07;
            len = 4;
        } else {
            // Invalid start byte
            dst[out++] = 0xFFFD;
            i++;
            continue;
        }

        if (len > src_len - i) {
            // Incomplete sequence
            dst[out++] = 0xFFFD;
            break;
        }

        // Concatenate continuation bytes
        int valid = 1;
        for (int j = 1; j < len; j++) {
            if ((src[i + j] & 0xC0) != 0x80) {
                valid = 0;
                break;
            }
            cp = (cp << 6) | (src[i + j] & 0x3F);
        }

        if (!valid) {
            dst[out++] = 0xFFFD;
            i++; // Skip only the invalid start byte, try to resync at next byte
            continue;
        }

        // Check for overlong encoding and invalid code points
        if ((len == 2 && cp < 0x80) ||
            (len == 3 && cp < 0x800) ||
            (len == 4 && cp < 0x10000) ||
            (cp >= 0xD800 && cp <= 0xDFFF) ||
            (cp > 0x10FFFF)) {
            dst[out++] = 0xFFFD;
            i += len;
            continue;
        }

        // Write result
        if (cp <= 0xFFFF) {
            dst[out++] = (uint16_t) cp;
        } else {
            // Surrogate pair needed
            if (dst_max - out >= 2) {
                cp -= 0x10000;
                dst[out++] = (uint16_t) (0xD800 | (cp >> 10));
                dst[out++] = (uint16_t) (0xDC00 | (cp & 0x3FF));
            } else {
                // Insufficient space for surrogate pair, stop conversion
                break;
            }
        }
        i += len;
    }
    return out;
}


jint zzt_qrcode_get_last_error_jni(JNIEnv *env, jclass clazz) {
    return (jint) last_error;
}

jlong zzt_qrcode_create_detector_jni(JNIEnv *env, jclass clazz) {
    zzt_qrcode_detector_h detector = NULL;
    last_error = zzt_qrcode_create_detector_with_options(NULL, &detector);
    return last_error == ZZT_QRCODE_OK ? handle_to_jlong(detector) : 0;
}

void zzt_qrcode_release_detector_jni(JNIEnv *env, jclass clazz, jlong native_detector) {
    last_error = zzt_qrcode_release_detector(jlong_to_detector(native_detector));
}

jlong zzt_qrcode_detect_and_decode_path_jni(JNIEnv *env, jclass clazz, jlong native_detector, jstring path) {
    if (path == NULL) {
        last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        return 0;
    }

    jsize len = (*env)->GetStringLength(env, path);
    if (len == 0) {
        last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        return 0;
    }

    jchar *buf = (jchar *) malloc(sizeof(jchar) * (len + 1));
    if (buf == NULL) {
        last_error = ZZT_QRCODE_ERROR_OUT_OF_MEMORY;
        return 0;
    }

    (*env)->GetStringRegion(env, path, 0, len, buf);
    buf[len] = '\0';

    zzt_qrcode_result_h result = NULL;
    last_error = zzt_qrcode_detect_and_decode_path_u16(
            jlong_to_detector(native_detector),
            (const char16_t *) buf,
            &result);
    free(buf);
    return handle_to_jlong(result);
}

jlong zzt_qrcode_detect_and_decode_data_jni(JNIEnv *env, jclass clazz, jlong native_detector, jbyteArray data) {
    if (data == NULL) {
        last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        return 0;
    }

    jsize bytes_len = (*env)->GetArrayLength(env, data);
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);

    if (bytes == NULL) {
        last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        return 0;
    }

    zzt_qrcode_result_h result = NULL;
    last_error = zzt_qrcode_detect_and_decode_data(
            jlong_to_detector(native_detector),
            (const unsigned char *) bytes,
            (int) bytes_len, &result);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return handle_to_jlong(result);
}

static int region_fits(const zzt_qrcode_region_t *r, int width, int height) {
    return !r || (r->x >= 0 && r->y >= 0 && r->width > 0 && r->height > 0 &&
                  r->width <= width - r->x && r->height <= height - r->y);
}

static zzt_qrcode_result_h detect_pixels_common(
        zzt_qrcode_detector_h detector, const unsigned char *pixels, uint64_t pixel_len,
        zzt_qrcode_pixel_format_t format, int width, int height, int stride, const zzt_qrcode_region_t *region) {
    if (width <= 0 || height <= 0 || stride < 0) {
        last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        return NULL;
    }

    uint64_t bpp = 0;
    switch (format) {
        case ZZT_QRCODE_PIXEL_GRAY:
            bpp = 1;
            break;
        case ZZT_QRCODE_PIXEL_RGB:
        case ZZT_QRCODE_PIXEL_BGR:
            bpp = 3;
            break;
        case ZZT_QRCODE_PIXEL_RGBA:
        case ZZT_QRCODE_PIXEL_BGRA:
        case ZZT_QRCODE_PIXEL_ARGB:
        case ZZT_QRCODE_PIXEL_ABGR:
            bpp = 4;
            break;
        default:
            last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
            return NULL;
    }

    uint64_t min_row_bytes = (uint64_t) width * bpp;
    if (stride > 0 && (uint64_t) stride < min_row_bytes) {
        last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        return NULL;
    }

    uint64_t row_bytes = (stride == 0) ? min_row_bytes : (uint64_t) stride;
    uint64_t required_bytes = (uint64_t) (height - 1) * row_bytes + min_row_bytes;

    if (required_bytes > pixel_len || !region_fits(region, width, height)) {
        last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
        return NULL;
    }

    zzt_qrcode_result_h result = NULL;
    last_error = region
            ? zzt_qrcode_detect_and_decode_pixels_roi(detector, pixels, format, width, height, stride,
                                                       ZZT_QRCODE_ROW_ORDER_TOP_DOWN, region, &result)
            : zzt_qrcode_detect_and_decode_pixels(detector, pixels, format, width, height, stride, &result);

    return result;
}

static jlong detect_pixels_byte_common(JNIEnv *env, jlong detector, jbyteArray data, jint format,
                                       jint width, jint height, jint stride, const zzt_qrcode_region_t *region) {
    last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    if (!data) return 0;
    const jsize length = (*env)->GetArrayLength(env, data);
    if (!length) return 0;
    jbyte *pixels = (*env)->GetByteArrayElements(env, data, NULL);
    if (!pixels) return 0;
    zzt_qrcode_result_h result = detect_pixels_common(jlong_to_detector(detector), (const unsigned char *) pixels,
                                                       length, format, width, height, stride, region);
    (*env)->ReleaseByteArrayElements(env, data, pixels, JNI_ABORT);
    return handle_to_jlong(result);
}

static jlong detect_pixels_byte(JNIEnv *env, jclass clazz, jlong detector, jbyteArray data, jint format,
                                jint width, jint height, jint stride) {
    (void) clazz;
    return detect_pixels_byte_common(env, detector, data, format, width, height, stride, NULL);
}

static jlong detect_pixels_byte_roi(JNIEnv *env, jclass clazz, jlong detector, jbyteArray data, jint format,
                                    jint width, jint height, jint stride, jint x, jint y, jint w, jint h) {
    (void) clazz;
    const zzt_qrcode_region_t region = {x, y, w, h};
    return detect_pixels_byte_common(env, detector, data, format, width, height, stride, &region);
}

static jlong detect_pixels_int_common(JNIEnv *env, jlong detector, jintArray data, jint format,
                                      jint width, jint height, jint stride, const zzt_qrcode_region_t *region) {
    last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    if (!data) return 0;
    const jsize length = (*env)->GetArrayLength(env, data);
    if (!length) return 0;
    jint *pixels = (*env)->GetIntArrayElements(env, data, NULL);
    if (!pixels) return 0;
    zzt_qrcode_result_h result = detect_pixels_common(jlong_to_detector(detector), (const unsigned char *) pixels,
                                                       (uint64_t) length * sizeof(jint), format, width, height,
                                                       stride, region);
    (*env)->ReleaseIntArrayElements(env, data, pixels, JNI_ABORT);
    return handle_to_jlong(result);
}

static jlong detect_pixels_int(JNIEnv *env, jclass clazz, jlong detector, jintArray data, jint format,
                               jint width, jint height, jint stride) {
    (void) clazz;
    return detect_pixels_int_common(env, detector, data, format, width, height, stride, NULL);
}

static jlong detect_pixels_int_roi(JNIEnv *env, jclass clazz, jlong detector, jintArray data, jint format,
                                   jint width, jint height, jint stride, jint x, jint y, jint w, jint h) {
    (void) clazz;
    const zzt_qrcode_region_t region = {x, y, w, h};
    return detect_pixels_int_common(env, detector, data, format, width, height, stride, &region);
}

static jlong detect_pixels_buffer_common(JNIEnv *env, jlong detector, jobject buffer, jint format,
                                         jint width, jint height, jint stride, jint offset, jint length,
                                         const zzt_qrcode_region_t *region) {
    last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    if (!buffer || offset < 0 || length <= 0) return 0;
    const jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);
    if (capacity < offset || length > capacity - offset) return 0;
    const unsigned char *base = (*env)->GetDirectBufferAddress(env, buffer);
    if (!base) return 0;

    // JNI gives the start of this view (including slice offsets), not its current position.
    return handle_to_jlong(detect_pixels_common(jlong_to_detector(detector), base + offset, length,
                                                format, width, height, stride, region));
}

static jlong detect_pixels_buffer(JNIEnv *env, jclass clazz, jlong detector, jobject buffer,
                                  jint format, jint width, jint height, jint stride, jint offset, jint length) {
    (void) clazz;
    return detect_pixels_buffer_common(env, detector, buffer, format, width, height, stride, offset, length, NULL);
}

static jlong detect_pixels_buffer_roi(JNIEnv *env, jclass clazz, jlong detector, jobject buffer,
                                      jint format, jint width, jint height, jint stride, jint offset, jint length,
                                      jint x, jint y, jint w, jint h) {
    (void) clazz;
    const zzt_qrcode_region_t region = {x, y, w, h};
    return detect_pixels_buffer_common(env, detector, buffer, format, width, height, stride, offset, length, &region);
}

static jboolean is_native_bitmap_supported(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
#ifdef __ANDROID__
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

static jlong detect_bitmap_common(JNIEnv *env, jlong detector, jobject bitmap, const zzt_qrcode_region_t *region) {
    last_error = ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
#ifdef __ANDROID__
    AndroidBitmapInfo info;
    if (!bitmap || AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    if (!info.width || !info.height || info.width > INT_MAX || info.height > INT_MAX ||
        info.stride > INT_MAX) return 0;
    zzt_qrcode_pixel_format_t format;
    switch (info.format) {
        case ANDROID_BITMAP_FORMAT_RGBA_8888: format = ZZT_QRCODE_PIXEL_RGBA; break;
        case ANDROID_BITMAP_FORMAT_A_8: format = ZZT_QRCODE_PIXEL_GRAY; break;
        default: return 0;
    }
    const uint64_t row = (uint64_t) info.width * (format == ZZT_QRCODE_PIXEL_GRAY ? 1 : 4);
    const uint64_t length = (uint64_t) info.stride * (info.height - 1) + row;
    if (info.stride < row || length > SIZE_MAX || !region_fits(region, (int) info.width, (int) info.height)) return 0;
    zzt_qrcode_detector_h handle = jlong_to_detector(detector);
    if (!handle) {
        last_error = ZZT_QRCODE_ERROR_INVALID_HANDLE;
        return 0;
    }

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    zzt_qrcode_result_h result = NULL;
    if (pixels) {
        result = detect_pixels_common(handle, pixels, length, format,
                (int) info.width, (int) info.height, (int) info.stride, region);
    }
    const zzt_qrcode_error_t status = last_error;
    if (AndroidBitmap_unlockPixels(env, bitmap) != ANDROID_BITMAP_RESULT_SUCCESS) {
        if (result) zzt_qrcode_release_result(result);
        last_error = ZZT_QRCODE_ERROR_INTERNAL;
        return 0;
    }
    last_error = status;
    return handle_to_jlong(result);
#else
    (void) env;
    (void) detector;
    (void) bitmap;
    (void) region;
    return 0;
#endif
}

static jlong detect_bitmap(JNIEnv *env, jclass clazz, jlong detector, jobject bitmap) {
    (void) clazz;
    return detect_bitmap_common(env, detector, bitmap, NULL);
}

static jlong detect_bitmap_roi(JNIEnv *env, jclass clazz, jlong detector, jobject bitmap,
                               jint x, jint y, jint w, jint h) {
    (void) clazz;
    const zzt_qrcode_region_t region = {x, y, w, h};
    return detect_bitmap_common(env, detector, bitmap, &region);
}

void zzt_qrcode_release_result_jni(JNIEnv *env, jclass clazz, jlong native_result) {
    last_error = zzt_qrcode_release_result(jlong_to_result(native_result));
}

int zzt_qrcode_get_result_size_jni(JNIEnv *env, jclass clazz, jlong native_result) {
    int size = 0;
    last_error = zzt_qrcode_get_result_size(jlong_to_result(native_result), &size);
    return size;
}

jstring zzt_qrcode_get_result_text_jni(JNIEnv *env, jclass clazz, jlong native_result, jint index) {
    jstring result = NULL;

    int len = 0;
    last_error = zzt_qrcode_get_result_text(jlong_to_result(native_result), index, NULL, &len);
    if (last_error == ZZT_QRCODE_OK && len > 0) {
        char *text = malloc(sizeof(char) * (size_t) len);
        if (text == NULL) {
            last_error = ZZT_QRCODE_ERROR_OUT_OF_MEMORY;
            return NULL;
        }
        memset(text, 0, sizeof(char) * (size_t) len);
        last_error = zzt_qrcode_get_result_text(jlong_to_result(native_result), index, text, &len);
        if (last_error == ZZT_QRCODE_OK && len > 0) {
            // Only the final byte is the C API terminator.
            const int text_len = len - 1;
            if (text_len == 0) {
                result = (*env)->NewString(env, empty_jchar, 0);
            } else {
                char16_t *text_u16 = malloc(sizeof(char16_t) * (size_t) text_len);
                if (text_u16 == NULL) {
                    free(text);
                    last_error = ZZT_QRCODE_ERROR_OUT_OF_MEMORY;
                    return NULL;
                }
                int text_u16_len = utf8_to_utf16((const char8_t *) text, text_len, text_u16, text_len);
                result = (*env)->NewString(env, (const jchar *) text_u16, text_u16_len);
                free(text_u16);
            }
            if (result == NULL) {
                last_error = ZZT_QRCODE_ERROR_INTERNAL;
            }
        }
        free(text);
    }

    return result;
}

jobjectArray
zzt_qrcode_get_result_points_jni(JNIEnv *env, jclass clazz, jlong native_result, jint index) {
    jobjectArray points_array = NULL;

    int len = 0;
    last_error = zzt_qrcode_get_result_points(jlong_to_result(native_result), index, NULL, &len);
    if (last_error == ZZT_QRCODE_OK && len > 0) {
        float *points = malloc(sizeof(float) * len);
        if (points == NULL) {
            last_error = ZZT_QRCODE_ERROR_OUT_OF_MEMORY;
            return NULL;
        }
        memset(points, 0, sizeof(float) * len);
        last_error = zzt_qrcode_get_result_points(jlong_to_result(native_result), index, points, &len);
        if (last_error == ZZT_QRCODE_OK && len > 0) {
            jclass cls = (*env)->FindClass(env, "[F");
            if (cls == NULL) {
                last_error = ZZT_QRCODE_ERROR_INTERNAL;
            } else {
                points_array = (*env)->NewObjectArray(env, (jsize) len / 2, cls, NULL);
                if (points_array == NULL) {
                    last_error = ZZT_QRCODE_ERROR_INTERNAL;
                }
                (*env)->DeleteLocalRef(env, cls);
                if (points_array != NULL) {
                    for (int i = 0; i < len / 2; ++i) {
                        jfloatArray point_jarr = (*env)->NewFloatArray(env, 2);
                        if (point_jarr == NULL) {
                            last_error = ZZT_QRCODE_ERROR_INTERNAL;
                            (*env)->DeleteLocalRef(env, points_array);
                            points_array = NULL;
                            break;
                        }
                        (*env)->SetFloatArrayRegion(env, point_jarr, 0, 2, &points[i * 2]);
                        (*env)->SetObjectArrayElement(env, points_array, i, point_jarr);
                        (*env)->DeleteLocalRef(env, point_jarr);
                    }
                }
            }
        }
        free(points);
    }

    return points_array;
}

static jstring utf8_bytes_to_jstring(JNIEnv *env, const char *src, uint32_t len) {
    if (len > INT32_MAX) return NULL;
    if (src == NULL || len == 0) return (*env)->NewString(env, empty_jchar, 0);
    char16_t small[256];
    char16_t *buffer = len <= sizeof(small) / sizeof(*small) ? small : malloc(sizeof(*buffer) * len);
    if (buffer == NULL) return NULL;
    int count = utf8_to_utf16((const char8_t *) src, (int) len, buffer, (int) len);
    jstring result = (*env)->NewString(env, (const jchar *) buffer, count);
    if (buffer != small) free(buffer);
    return result;
}

static JNIEnv *callback_env(JavaVM *vm, int *attached) {
    JNIEnv *env = NULL;
    jint status = (*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6);
    *attached = 0;
    if (status == JNI_OK) return env;
    if (status != JNI_EDETACHED) return NULL;
#ifdef __ANDROID__
    status = (*vm)->AttachCurrentThread(vm, &env, NULL);
#else
    status = (*vm)->AttachCurrentThread(vm, (void **) &env, NULL);
#endif
    if (status != JNI_OK) return NULL;
    *attached = 1;
    return env;
}

static void unlink_sink_locked(NativeLogSinkContext *ctx) {
    if (!ctx->registered) return;
    if (ctx->prev) ctx->prev->next = ctx->next;
    else g_active_sinks = ctx->next;
    if (ctx->next) ctx->next->prev = ctx->prev;
    ctx->registered = 0;
}

static void free_context(NativeLogSinkContext *ctx) {
    free(ctx);
    mtx_lock(&g_log_mutex);
    if (--g_live_contexts == 0) cnd_broadcast(&g_log_cv);
    mtx_unlock(&g_log_mutex);
}

static void ZZT_QRCODE_CALLBACK native_log_sink_destroy(void *user_data) {
    NativeLogSinkContext *ctx = user_data;
    mtx_lock(&g_log_mutex);
    unlink_sink_locked(ctx);
    int notify = !g_unloading;
    mtx_unlock(&g_log_mutex);

    int attached;
    JNIEnv *env = callback_env(ctx->jvm, &attached);
    if (env != NULL) {
        if (notify && !(*env)->ExceptionCheck(env)) {
            jclass cls = (jclass) (*env)->NewLocalRef(env, g_log_class);
            if (cls != NULL) {
                zzt_qrcode_error_t saved = last_error;
                (*env)->CallStaticVoidMethod(env, cls, g_destroy_method,
                                             ctx->sink_global_ref, ctx->lifetime_token);
                last_error = saved;
                (*env)->DeleteLocalRef(env, cls);
            }
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        }
        (*env)->DeleteGlobalRef(env, ctx->sink_global_ref);
        if (attached) (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
    }
    free_context(ctx);
}

static void ZZT_QRCODE_CALLBACK native_log_callback(
        const zzt_qrcode_log_event_t *event, void *user_data) {
    if (!event || event->struct_size < sizeof(*event)) return;
    NativeLogSinkContext *ctx = user_data;
    int attached;
    JNIEnv *env = callback_env(ctx->jvm, &attached);
    if (!env) return;

    /* Never consume an exception belonging to the enclosing detector call. */
    if (!(*env)->ExceptionCheck(env)) {
        jclass cls = (jclass) (*env)->NewLocalRef(env, g_log_class);
        jobject sink = cls ? (*env)->NewLocalRef(env, ctx->sink_global_ref) : NULL;
        jstring operation = sink ? utf8_bytes_to_jstring(env, event->operation, event->operation_len) : NULL;
        jstring message = operation ? utf8_bytes_to_jstring(env, event->message, event->message_len) : NULL;
        if (message) {
            zzt_qrcode_error_t saved = last_error;
            (*env)->CallStaticVoidMethod(env, cls, g_log_method, sink, (jint) event->level,
                                         (jint) event->error_code, (jlong) event->detector_id,
                                         (jlong) event->result_id, operation, message);
            last_error = saved;
        }
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (message) (*env)->DeleteLocalRef(env, message);
        if (operation) (*env)->DeleteLocalRef(env, operation);
        if (sink) (*env)->DeleteLocalRef(env, sink);
        if (cls) (*env)->DeleteLocalRef(env, cls);
    }
    if (attached) (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
}

static jlong create_detector_with_options(JNIEnv *env, jclass cls, jlong handle, jint flags) {
    if (!handle && !flags) return zzt_qrcode_create_detector_jni(env, cls);
    zzt_qrcode_detector_options_t options = ZZT_QRCODE_DETECTOR_OPTIONS_INIT;
    options.logger = jlong_to_logger(handle);
    if (handle && !options.logger) {
        last_error = ZZT_QRCODE_ERROR_INVALID_HANDLE;
        return 0;
    }
    options.log_flags = (uint32_t) flags;
    zzt_qrcode_detector_h detector = NULL;
    last_error = zzt_qrcode_create_detector_with_options(&options, &detector);
    return last_error == ZZT_QRCODE_OK ? handle_to_jlong(detector) : 0;
}

static jint create_logger(JNIEnv *env, jclass cls, jlongArray out) {
    (void) cls;
    if (!out || (*env)->GetArrayLength(env, out) < 1) return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    zzt_qrcode_logger_h logger = NULL;
    zzt_qrcode_error_t error = zzt_qrcode_create_logger(&logger);
    if (error == ZZT_QRCODE_OK) {
        jlong value = handle_to_jlong(logger);
        (*env)->SetLongArrayRegion(env, out, 0, 1, &value);
    }
    return error;
}

static jint release_logger(JNIEnv *env, jclass cls, jlong handle) {
    (void) env; (void) cls;
    return zzt_qrcode_release_logger(jlong_to_logger(handle));
}

static jint remove_sink(zzt_qrcode_logger_h logger, zzt_qrcode_log_sink_id_t id) {
    return logger ? zzt_qrcode_logger_remove_sink(logger, id) : zzt_qrcode_remove_runtime_log_sink(id);
}

static jint add_log_sink(JNIEnv *env, jclass cls, jlong handle, jobject sink, jlong token,
                         jint level, jlongArray out) {
    (void) cls;
    if (!sink || !out || (*env)->GetArrayLength(env, out) < 1) return ZZT_QRCODE_ERROR_INVALID_ARGUMENT;
    zzt_qrcode_logger_h logger = jlong_to_logger(handle);
    if (handle && !logger) return ZZT_QRCODE_ERROR_INVALID_HANDLE;

    NativeLogSinkContext *ctx = calloc(1, sizeof(*ctx));
    if (!ctx) return ZZT_QRCODE_ERROR_OUT_OF_MEMORY;
    if ((*env)->GetJavaVM(env, &ctx->jvm) != JNI_OK) {
        free(ctx);
        return ZZT_QRCODE_ERROR_INTERNAL;
    }
    ctx->logger = logger;
    ctx->lifetime_token = token;
    ctx->sink_global_ref = (*env)->NewGlobalRef(env, sink);
    if (!ctx->sink_global_ref) {
        free(ctx);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        return ZZT_QRCODE_ERROR_OUT_OF_MEMORY;
    }

    mtx_lock(&g_log_mutex);
    int unloading = g_unloading;
    ++g_live_contexts;
    mtx_unlock(&g_log_mutex);

    zzt_qrcode_log_sink_options_t options = ZZT_QRCODE_LOG_SINK_OPTIONS_INIT;
    options.callback = native_log_callback;
    options.user_data = ctx;
    options.destroy_user_data = native_log_sink_destroy;
    options.min_level = level;
    zzt_qrcode_log_sink_id_t id = 0;
    zzt_qrcode_error_t error = ZZT_QRCODE_ERROR_INVALID_HANDLE;
    if (!unloading) {
        error = logger ? zzt_qrcode_logger_add_sink(logger, &options, &id)
                       : zzt_qrcode_add_runtime_log_sink(&options, &id);
    }
    if (error != ZZT_QRCODE_OK) {
        (*env)->DeleteGlobalRef(env, ctx->sink_global_ref);
        free_context(ctx);
        return error;
    }

    mtx_lock(&g_log_mutex);
    unloading = g_unloading;
    if (!unloading) {
        ctx->sink_id = id;
        ctx->registered = 1;
        ctx->next = g_active_sinks;
        if (ctx->next) ctx->next->prev = ctx;
        g_active_sinks = ctx;
    }
    mtx_unlock(&g_log_mutex);
    if (unloading) {
        remove_sink(logger, id);
        return ZZT_QRCODE_ERROR_INVALID_HANDLE;
    }
    jlong value = (jlong) id;
    (*env)->SetLongArrayRegion(env, out, 0, 1, &value);
    return ZZT_QRCODE_OK;
}

static jint remove_log_sink(JNIEnv *env, jclass cls, jlong handle, jlong id) {
    (void) env; (void) cls;
    zzt_qrcode_logger_h logger = jlong_to_logger(handle);
    if (handle && !logger) return ZZT_QRCODE_ERROR_INVALID_HANDLE;
    return remove_sink(logger, (uint64_t) id);
}

static jint set_log_sink_level(JNIEnv *env, jclass cls, jlong handle, jlong id, jint level) {
    (void) env; (void) cls;
    zzt_qrcode_logger_h logger = jlong_to_logger(handle);
    if (handle && !logger) return ZZT_QRCODE_ERROR_INVALID_HANDLE;
    return logger ? zzt_qrcode_logger_set_sink_level(logger, (uint64_t) id, (zzt_qrcode_log_level_t) level)
                  : zzt_qrcode_set_runtime_log_sink_level((uint64_t) id, (zzt_qrcode_log_level_t) level);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "xyz/zhuzeitou/qrcode/NativeLib");
    if (!cls) return JNI_ERR;
    g_log_method = (*env)->GetStaticMethodID(env, cls, "dispatchLog",
            "(Ljava/lang/Object;IIJJLjava/lang/String;Ljava/lang/String;)V");
    if (!g_log_method) return JNI_ERR;
    g_destroy_method = (*env)->GetStaticMethodID(env, cls, "onLogSinkDestroyed", "(Ljava/lang/Object;J)V");
    if (!g_destroy_method) return JNI_ERR;
    // Do not pin the class loader for the lifetime of an idle library.
    g_log_class = (*env)->NewWeakGlobalRef(env, cls);
    if (!g_log_class) return JNI_ERR;
    if (mtx_init(&g_log_mutex, mtx_plain) != thrd_success) goto fail;
    if (cnd_init(&g_log_cv) != thrd_success) goto fail_mutex;

    JNINativeMethod methods[] = {
            {"createDetector", "()J", (void *) zzt_qrcode_create_detector_jni},
            {"releaseDetector", "(J)V", (void *) zzt_qrcode_release_detector_jni},
            {"detectAndDecodePath", "(JLjava/lang/String;)J", (void *) zzt_qrcode_detect_and_decode_path_jni},
            {"detectAndDecodeData", "(J[B)J", (void *) zzt_qrcode_detect_and_decode_data_jni},
            {"detectAndDecodePixels", "(J[BIIII)J", (void *) detect_pixels_byte},
            {"detectAndDecodePixels", "(J[IIIII)J", (void *) detect_pixels_int},
            {"detectAndDecodePixelsRoi", "(J[BIIIIIIII)J", (void *) detect_pixels_byte_roi},
            {"detectAndDecodePixelsRoi", "(J[IIIIIIIII)J", (void *) detect_pixels_int_roi},
            {"detectAndDecodePixelsRoi", "(JLjava/nio/ByteBuffer;IIIIIIIIII)J", (void *) detect_pixels_buffer_roi},
            {"detectAndDecodeBitmapRoi", "(JLandroid/graphics/Bitmap;IIII)J", (void *) detect_bitmap_roi},
            {"detectAndDecodePixels", "(JLjava/nio/ByteBuffer;IIIIII)J", (void *) detect_pixels_buffer},
            {"isNativeBitmapSupported", "()Z", (void *) is_native_bitmap_supported},
            {"detectAndDecodeBitmap", "(JLandroid/graphics/Bitmap;)J", (void *) detect_bitmap},
            {"releaseResult", "(J)V", (void *) zzt_qrcode_release_result_jni},
            {"getResultSize", "(J)I", (void *) zzt_qrcode_get_result_size_jni},
            {"getResultText", "(JI)Ljava/lang/String;", (void *) zzt_qrcode_get_result_text_jni},
            {"getResultPoints", "(JI)[[F", (void *) zzt_qrcode_get_result_points_jni},
            {"getLastError", "()I", (void *) zzt_qrcode_get_last_error_jni},
            {"createDetectorWithOptions", "(JI)J", (void *) create_detector_with_options},
            {"createLogger", "([J)I", (void *) create_logger},
            {"releaseLogger", "(J)I", (void *) release_logger},
            {"addLogSink", "(JLjava/lang/Object;JI[J)I", (void *) add_log_sink},
            {"removeLogSink", "(JJ)I", (void *) remove_log_sink},
            {"setLogSinkLevel", "(JJI)I", (void *) set_log_sink_level},
    };
    if ((*env)->RegisterNatives(env, cls, methods, sizeof(methods) / sizeof(methods[0])) == JNI_OK) {
        (*env)->DeleteLocalRef(env, cls);
        return JNI_VERSION_1_6;
    }
    cnd_destroy(&g_log_cv);
fail_mutex:
    mtx_destroy(&g_log_mutex);
fail:
    (*env)->DeleteWeakGlobalRef(env, g_log_class);
    (*env)->DeleteLocalRef(env, cls);
    return JNI_ERR;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved) {
    (void) reserved;
    mtx_lock(&g_log_mutex);
    g_unloading = 1;
    while (g_active_sinks) {
        NativeLogSinkContext *ctx = g_active_sinks;
        zzt_qrcode_logger_h logger = ctx->logger;
        zzt_qrcode_log_sink_id_t id = ctx->sink_id;
        unlink_sink_locked(ctx);
        mtx_unlock(&g_log_mutex);
        remove_sink(logger, id);
        mtx_lock(&g_log_mutex);
    }
    while (g_live_contexts) cnd_wait(&g_log_cv, &g_log_mutex);
    mtx_unlock(&g_log_mutex);
    cnd_destroy(&g_log_cv);
    mtx_destroy(&g_log_mutex);
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) == JNI_OK)
        (*env)->DeleteWeakGlobalRef(env, g_log_class);
}
