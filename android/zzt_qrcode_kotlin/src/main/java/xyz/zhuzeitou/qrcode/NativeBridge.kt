package xyz.zhuzeitou.qrcode

import android.graphics.Bitmap
import java.nio.ByteBuffer

internal interface NativeBridge {
    fun createDetector(): Long
    fun createDetectorWithOptions(loggerHandle: Long, logFlags: Int): Long
    fun releaseDetector(nativeDetector: Long)
    fun detectAndDecodePath(nativeDetector: Long, path: String): Long
    fun detectAndDecodeData(nativeDetector: Long, data: ByteArray): Long
    fun detectAndDecodePixels(
        nativeDetector: Long,
        pixels: ByteArray,
        format: Int,
        width: Int,
        height: Int,
        stride: Int
    ): Long
    fun detectAndDecodePixels(
        nativeDetector: Long,
        pixels: IntArray,
        format: Int,
        width: Int,
        height: Int,
        stride: Int
    ): Long
    fun detectAndDecodePixels(
        nativeDetector: Long,
        pixels: ByteBuffer,
        format: Int,
        width: Int,
        height: Int,
        stride: Int,
        offset: Int,
        length: Int
    ): Long
    fun detectAndDecodePixelsRoi(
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
    fun detectAndDecodePixelsRoi(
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
    fun detectAndDecodePixelsRoi(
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
    fun detectAndDecodeBitmapRoi(
        nativeDetector: Long,
        bitmap: Bitmap,
        x: Int,
        y: Int,
        regionWidth: Int,
        regionHeight: Int
    ): Long
    fun detectAndDecodeBitmap(nativeDetector: Long, bitmap: Bitmap): Long
    fun isNativeBitmapSupported(): Boolean
    fun releaseResult(nativeResult: Long)
    fun getResultSize(nativeResult: Long): Int
    fun getResultText(nativeResult: Long, index: Int): String?
    fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>?
    fun getLastError(): Int
    fun createLogger(outHandle: LongArray): Int
    fun releaseLogger(loggerHandle: Long): Int
    fun addLogSink(
        loggerHandle: Long,
        sink: Any,
        lifetimeToken: Long,
        minLevel: Int,
        outSinkId: LongArray
    ): Int
    fun removeLogSink(loggerHandle: Long, sinkId: Long): Int
    fun setLogSinkLevel(loggerHandle: Long, sinkId: Long, minLevel: Int): Int
    fun log(
        level: LogLevel,
        errorCode: QrcodeResults.QrcodeErrorCode,
        operation: String,
        message: String
    )
}

internal object DefaultNativeBridge : NativeBridge {
    override fun createDetector(): Long = NativeLib.createDetector()
    override fun createDetectorWithOptions(loggerHandle: Long, logFlags: Int): Long =
        NativeLib.createDetectorWithOptions(loggerHandle, logFlags)
    override fun releaseDetector(nativeDetector: Long) = NativeLib.releaseDetector(nativeDetector)
    override fun detectAndDecodePath(nativeDetector: Long, path: String): Long =
        NativeLib.detectAndDecodePath(nativeDetector, path)
    override fun detectAndDecodeData(nativeDetector: Long, data: ByteArray): Long =
        NativeLib.detectAndDecodeData(nativeDetector, data)
    override fun detectAndDecodePixels(
        nativeDetector: Long,
        pixels: ByteArray,
        format: Int,
        width: Int,
        height: Int,
        stride: Int
    ): Long = NativeLib.detectAndDecodePixels(nativeDetector, pixels, format, width, height, stride)
    override fun detectAndDecodePixels(
        nativeDetector: Long,
        pixels: IntArray,
        format: Int,
        width: Int,
        height: Int,
        stride: Int
    ): Long = NativeLib.detectAndDecodePixels(nativeDetector, pixels, format, width, height, stride)
    override fun detectAndDecodePixels(
        nativeDetector: Long,
        pixels: ByteBuffer,
        format: Int,
        width: Int,
        height: Int,
        stride: Int,
        offset: Int,
        length: Int
    ): Long = NativeLib.detectAndDecodePixels(
        nativeDetector, pixels, format, width, height, stride, offset, length
    )
    override fun detectAndDecodePixelsRoi(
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
    ): Long = NativeLib.detectAndDecodePixelsRoi(
        nativeDetector, pixels, format, width, height, stride, x, y, regionWidth, regionHeight
    )
    override fun detectAndDecodePixelsRoi(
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
    ): Long = NativeLib.detectAndDecodePixelsRoi(
        nativeDetector, pixels, format, width, height, stride, x, y, regionWidth, regionHeight
    )
    override fun detectAndDecodePixelsRoi(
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
    ): Long = NativeLib.detectAndDecodePixelsRoi(
        nativeDetector, pixels, format, width, height, stride, offset, length, x, y, regionWidth, regionHeight
    )
    override fun detectAndDecodeBitmapRoi(
        nativeDetector: Long,
        bitmap: Bitmap,
        x: Int,
        y: Int,
        regionWidth: Int,
        regionHeight: Int
    ): Long = NativeLib.detectAndDecodeBitmapRoi(
        nativeDetector, bitmap, x, y, regionWidth, regionHeight
    )
    override fun detectAndDecodeBitmap(nativeDetector: Long, bitmap: Bitmap): Long =
        NativeLib.detectAndDecodeBitmap(nativeDetector, bitmap)
    override fun isNativeBitmapSupported(): Boolean = NativeLib.isNativeBitmapSupported()
    override fun releaseResult(nativeResult: Long) = NativeLib.releaseResult(nativeResult)
    override fun getResultSize(nativeResult: Long): Int = NativeLib.getResultSize(nativeResult)
    override fun getResultText(nativeResult: Long, index: Int): String? =
        NativeLib.getResultText(nativeResult, index)
    override fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>? =
        NativeLib.getResultPoints(nativeResult, index)
    override fun getLastError(): Int = NativeLib.getLastError()
    override fun createLogger(outHandle: LongArray): Int = NativeLib.createLogger(outHandle)
    override fun releaseLogger(loggerHandle: Long): Int = NativeLib.releaseLogger(loggerHandle)
    override fun addLogSink(
        loggerHandle: Long,
        sink: Any,
        lifetimeToken: Long,
        minLevel: Int,
        outSinkId: LongArray
    ): Int = NativeLib.addLogSink(loggerHandle, sink, lifetimeToken, minLevel, outSinkId)
    override fun removeLogSink(loggerHandle: Long, sinkId: Long): Int =
        NativeLib.removeLogSink(loggerHandle, sinkId)
    override fun setLogSinkLevel(loggerHandle: Long, sinkId: Long, minLevel: Int): Int =
        NativeLib.setLogSinkLevel(loggerHandle, sinkId, minLevel)
    override fun log(
        level: LogLevel,
        errorCode: QrcodeResults.QrcodeErrorCode,
        operation: String,
        message: String
    ) = QrcodeLog.logManaged(level, errorCode, operation, message)
}
