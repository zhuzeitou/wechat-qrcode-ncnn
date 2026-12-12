package xyz.zhuzeitou.qrcode

internal interface NativeBridge {
    fun createDetector(): Long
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
    fun releaseResult(nativeResult: Long)
    fun getResultSize(nativeResult: Long): Int
    fun getResultText(nativeResult: Long, index: Int): String?
    fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>?
    fun getLastError(): Int
    fun log(
        level: LogLevel,
        errorCode: QrcodeResults.QrcodeErrorCode,
        operation: String,
        message: String
    )
}

internal object DefaultNativeBridge : NativeBridge {
    override fun createDetector(): Long = NativeLib.createDetector()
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
    override fun releaseResult(nativeResult: Long) = NativeLib.releaseResult(nativeResult)
    override fun getResultSize(nativeResult: Long): Int = NativeLib.getResultSize(nativeResult)
    override fun getResultText(nativeResult: Long, index: Int): String? =
        NativeLib.getResultText(nativeResult, index)
    override fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>? =
        NativeLib.getResultPoints(nativeResult, index)
    override fun getLastError(): Int = NativeLib.getLastError()
    override fun log(
        level: LogLevel,
        errorCode: QrcodeResults.QrcodeErrorCode,
        operation: String,
        message: String
    ) = QrcodeLog.logManaged(level, errorCode, operation, message)
}
