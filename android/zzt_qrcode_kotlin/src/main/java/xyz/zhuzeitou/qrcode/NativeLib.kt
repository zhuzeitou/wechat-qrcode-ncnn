package xyz.zhuzeitou.qrcode

internal object NativeLib {
    init {
        System.loadLibrary("zzt_qrcode_jni")
    }

    @JvmStatic external fun createDetector(): Long
    @JvmStatic external fun releaseDetector(nativeDetector: Long)
    @JvmStatic external fun detectAndDecodePath(nativeDetector: Long, path: String): Long
    @JvmStatic external fun detectAndDecodeData(nativeDetector: Long, data: ByteArray): Long
    @JvmStatic external fun detectAndDecodePixels(nativeDetector: Long, pixels: ByteArray, format: Int, width: Int, height: Int, stride: Int): Long
    @JvmStatic external fun detectAndDecodePixels(nativeDetector: Long, pixels: IntArray, format: Int, width: Int, height: Int, stride: Int): Long
    @JvmStatic external fun releaseResult(nativeResult: Long)
    @JvmStatic external fun getResultSize(nativeResult: Long): Int
    @JvmStatic external fun getResultText(nativeResult: Long, index: Int): String?
    @JvmStatic external fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>?
    @JvmStatic external fun getLastError(): Int

    @JvmStatic
    private external fun configureLogSink(enabled: Boolean, minLevel: Int): Int

    @JvmStatic
    internal fun configureLogSinkFromFacade(enabled: Boolean, minLevel: Int): Int =
        configureLogSink(enabled, minLevel)

    /** The only JNI-facing managed logging entry point. */
    @JvmStatic
    fun dispatchLog(
        level: Int,
        errorCode: Int,
        detectorId: Long,
        resultId: Long,
        operation: String?,
        message: String?
    ) {
        QrcodeLog.dispatch(level, errorCode, detectorId, resultId, operation, message)
    }
}
