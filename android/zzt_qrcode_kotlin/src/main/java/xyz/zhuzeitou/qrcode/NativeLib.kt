package xyz.zhuzeitou.qrcode

import android.graphics.Bitmap
import java.nio.ByteBuffer

internal object NativeLib {
    init {
        System.loadLibrary("zzt_qrcode_jni")
    }

    @JvmStatic external fun createDetector(): Long
    @JvmStatic external fun createDetectorWithOptions(loggerHandle: Long, logFlags: Int): Long
    @JvmStatic external fun releaseDetector(nativeDetector: Long)
    @JvmStatic external fun detectAndDecodePath(nativeDetector: Long, path: String): Long
    @JvmStatic external fun detectAndDecodeData(nativeDetector: Long, data: ByteArray): Long
    @JvmStatic external fun detectAndDecodePixels(nativeDetector: Long, pixels: ByteArray, format: Int, width: Int, height: Int, stride: Int): Long
    @JvmStatic external fun detectAndDecodePixels(nativeDetector: Long, pixels: IntArray, format: Int, width: Int, height: Int, stride: Int): Long
    @JvmStatic external fun detectAndDecodePixels(
        nativeDetector: Long,
        pixels: ByteBuffer,
        format: Int,
        width: Int,
        height: Int,
        stride: Int,
        offset: Int,
        length: Int
    ): Long
    @JvmStatic external fun detectAndDecodePixelsRoi(
        nativeDetector: Long,
        pixels: ByteArray,
        format: Int,
        width: Int,
        height: Int,
        stride: Int,
        x: Int,
        y: Int,
        regionWidth: Int,
        regionHeight: Int
    ): Long
    @JvmStatic external fun detectAndDecodePixelsRoi(
        nativeDetector: Long,
        pixels: IntArray,
        format: Int,
        width: Int,
        height: Int,
        stride: Int,
        x: Int,
        y: Int,
        regionWidth: Int,
        regionHeight: Int
    ): Long
    @JvmStatic external fun detectAndDecodePixelsRoi(
        nativeDetector: Long,
        pixels: ByteBuffer,
        format: Int,
        width: Int,
        height: Int,
        stride: Int,
        offset: Int,
        length: Int,
        x: Int,
        y: Int,
        regionWidth: Int,
        regionHeight: Int
    ): Long
    @JvmStatic external fun detectAndDecodeBitmapRoi(
        nativeDetector: Long,
        bitmap: Bitmap,
        x: Int,
        y: Int,
        regionWidth: Int,
        regionHeight: Int
    ): Long
    @JvmStatic external fun detectAndDecodeBitmap(nativeDetector: Long, bitmap: Bitmap): Long
    @JvmStatic external fun isNativeBitmapSupported(): Boolean
    @JvmStatic external fun releaseResult(nativeResult: Long)
    @JvmStatic external fun getResultSize(nativeResult: Long): Int
    @JvmStatic external fun getResultText(nativeResult: Long, index: Int): String?
    @JvmStatic external fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>?
    @JvmStatic external fun getLastError(): Int
    @JvmStatic external fun createLogger(outHandle: LongArray): Int
    @JvmStatic external fun releaseLogger(loggerHandle: Long): Int
    @JvmStatic external fun addLogSink(loggerHandle: Long, sink: Any, lifetimeToken: Long, minLevel: Int, outSinkId: LongArray): Int
    @JvmStatic external fun removeLogSink(loggerHandle: Long, sinkId: Long): Int
    @JvmStatic external fun setLogSinkLevel(loggerHandle: Long, sinkId: Long, minLevel: Int): Int

    /** The only JNI-facing managed logging entry point. */
    @JvmStatic
    fun dispatchLog(
        sink: Any?,
        level: Int,
        errorCode: Int,
        detectorId: Long,
        resultId: Long,
        operation: String?,
        message: String?
    ) {
        (sink as? ManagedLogSink)?.dispatchFromNative(
            level,
            errorCode,
            detectorId,
            resultId,
            operation,
            message
        )
    }

    /** JNI-facing native sink destruction notification. */
    @JvmStatic
    fun onLogSinkDestroyed(sink: Any?, lifetimeToken: Long) {
        (sink as? ManagedLogSink)?.onNativeSinkDestroyed(lifetimeToken)
    }
}
