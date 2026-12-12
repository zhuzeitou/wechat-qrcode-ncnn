package xyz.zhuzeitou.qrcode

import android.graphics.Bitmap
import android.os.Build
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * QR Code Detector.
 *
 * This class provides methods to detect and decode QR codes from image files or raw pixel data.
 * It wraps the native C++ implementation.
 *
 * Implements [AutoCloseable] to ensure the native detector is released.
 */
class QrcodeDetector internal constructor(
    private val bridge: NativeBridge,
    private val executor: Executor = threadPool,
    private val dispatcher: CoroutineDispatcher = defaultDispatcher
) : AutoCloseable {
    /**
     * Pixel format definition.
     */
    enum class PixelFormat(internal val nativeValue: Int) {
        /** Single channel Gray */
        GRAY(0),

        /** 3 channels RGB */
        RGB(1),

        /** 3 channels BGR */
        BGR(2),

        /** 4 channels RGBA */
        RGBA(3),

        /** 4 channels BGRA */
        BGRA(4),

        /** 4 channels ARGB */
        ARGB(5),

        /** 4 channels ABGR */
        ABGR(6),
    }

    /**
     * Callback interface for asynchronous detection.
     */
    fun interface QrcodeCallback {
        /**
         * Called when detection is complete.
         *
         * @param results The detection results.
         */
        fun onResult(results: QrcodeResults)
    }

    private val nativeDetector: AtomicLong

    init {
        val handle = bridge.createDetector()
        val error = bridge.getLastError()
        if (handle == 0L || error != QrcodeResults.QrcodeErrorCode.OK.value) {
            if (handle != 0L) {
                bridge.releaseDetector(handle)
            }
            val errorCode = if (error != QrcodeResults.QrcodeErrorCode.OK.value) {
                QrcodeResults.QrcodeErrorCode.fromValue(error)
            } else {
                QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL
            }
            bridge.log(
                LogLevel.ERROR,
                "QrcodeDetector: failed to initialize native detector ($errorCode)"
            )
            throw QrcodeInitializationException(errorCode)
        }
        nativeDetector = AtomicLong(handle)
    }

    /**
     * Creates a new QrcodeDetector instance and initializes the native detector.
     *
     * @throws QrcodeInitializationException if native detector initialization fails.
     */
    constructor() : this(DefaultNativeBridge)

    /**
     * Releases the native detector resources.
     *
     * Should be called when the detector is no longer needed to prevent memory leaks.
     */
    override fun close() {
        val handle = nativeDetector.getAndSet(0L)
        if (handle != 0L) {
            bridge.releaseDetector(handle)
        }
    }

    private inline fun runNativeDecode(
        operation: String,
        decode: (Long) -> Long
    ): QrcodeResults {
        val handle = nativeDetector.get()
        if (handle == 0L) {
            bridge.log(LogLevel.WARN, "$operation: detector handle is invalid or already closed")
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE)
        }

        var result = 0L
        try {
            result = decode(handle)
            val error = bridge.getLastError()
            return QrcodeResults.parseResult(result, error, bridge)
        } catch (e: Exception) {
            bridge.log(LogLevel.ERROR, "$operation failed: ${e.javaClass.simpleName}: ${e.message}")
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL)
        } finally {
            if (result != 0L) {
                bridge.releaseResult(result)
            }
        }
    }

    /**
     * Detects and decodes a QR code from an image file path synchronously.
     *
     * @param path The path to the image file.
     * @return The detection results.
     */
    fun detectQRCodeSync(path: String?): QrcodeResults {
        if (path == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        return runNativeDecode("detectQRCodeSync(path)") { handle ->
            bridge.detectAndDecodePath(handle, path)
        }
    }

    /**
     * Detects and decodes a QR code from an image file path asynchronously.
     *
     * @param path     The path to the image file.
     * @param callback The callback to receive the results.
     */
    fun detectQRCode(path: String?, callback: QrcodeCallback?) {
        executor.execute {
            val results = detectQRCodeSync(path)
            callback?.onResult(results)
        }
    }

    /**
     * Detects and decodes a QR code from an image file path using coroutines.
     *
     * This suspend function runs the detection on the internal thread pool and supports
     * structured concurrency with cancellation.
     *
     * @param path The path to the image file.
     * @return The detection results.
     */
    suspend fun detectQRCode(path: String?): QrcodeResults = withContext(dispatcher) {
        detectQRCodeSync(path)
    }

    /**
     * Detects and decodes a QR code from image file data (byte array) synchronously.
     *
     * @param image The image file data (e.g., JPEG or PNG bytes).
     * @return The detection results.
     */
    fun detectQRCodeSync(image: ByteArray?): QrcodeResults {
        if (image == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        return runNativeDecode("detectQRCodeSync(ByteArray)") { handle ->
            bridge.detectAndDecodeData(handle, image)
        }
    }

    /**
     * Detects and decodes a QR code from image file data (byte array) asynchronously.
     *
     * @param image    The image file data (e.g., JPEG or PNG bytes).
     * @param callback The callback to receive the results.
     */
    fun detectQRCode(image: ByteArray?, callback: QrcodeCallback?) {
        executor.execute {
            val results = detectQRCodeSync(image)
            callback?.onResult(results)
        }
    }

    /**
     * Detects and decodes a QR code from image file data (byte array) using coroutines.
     *
     * This suspend function runs the detection on the internal thread pool and supports
     * structured concurrency with cancellation.
     *
     * @param image The image file data (e.g., JPEG or PNG bytes).
     * @return The detection results.
     */
    suspend fun detectQRCode(image: ByteArray?): QrcodeResults = withContext(dispatcher) {
        detectQRCodeSync(image)
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap synchronously.
     *
     * @param image The Android Bitmap image.
     * @return The detection results.
     */
    fun detectQRCodeSync(image: Bitmap?): QrcodeResults {
        if (image == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        if (image.isRecycled) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): bitmap is recycled")
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) {
            bridge.log(
                LogLevel.WARN,
                "detectQRCodeSync(Bitmap): invalid bitmap dimensions (${width}x${height})"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        val config = image.config
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && config == Bitmap.Config.HARDWARE) {
            bridge.log(
                LogLevel.WARN,
                "detectQRCodeSync(Bitmap): HARDWARE bitmap is not readable on CPU"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        val handle = nativeDetector.get()
        if (handle == 0L) {
            bridge.log(
                LogLevel.WARN,
                "detectQRCodeSync(Bitmap): detector handle is invalid or already closed"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE)
        }

        var result = 0L
        try {
            when (config) {
                Bitmap.Config.ALPHA_8, Bitmap.Config.ARGB_8888 -> {
                    val byteCount = image.byteCount
                    if (byteCount <= 0) {
                        bridge.log(
                            LogLevel.WARN,
                            "detectQRCodeSync(Bitmap): invalid bitmap byteCount ($byteCount)"
                        )
                        return QrcodeResults.fromError(
                            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
                        )
                    }
                    val pixels = ByteArray(byteCount)
                    image.copyPixelsToBuffer(ByteBuffer.wrap(pixels))
                    val format =
                        if (config == Bitmap.Config.ALPHA_8) PixelFormat.GRAY else PixelFormat.RGBA
                    val stride = image.rowBytes.coerceAtLeast(0)
                    result = bridge.detectAndDecodePixels(
                        handle,
                        pixels,
                        format.nativeValue,
                        width,
                        height,
                        stride
                    )
                }

                else -> {
                    val pixelCount = width.toLong() * height.toLong()
                    if (pixelCount > Int.MAX_VALUE) {
                        bridge.log(
                            LogLevel.WARN,
                            "detectQRCodeSync(Bitmap): bitmap pixel count overflow (${width}x${height})"
                        )
                        return QrcodeResults.fromError(
                            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
                        )
                    }
                    val pixels = IntArray(pixelCount.toInt())
                    image.getPixels(pixels, 0, width, 0, 0, width, height)
                    result = bridge.detectAndDecodePixels(
                        handle,
                        pixels,
                        PixelFormat.BGRA.nativeValue,
                        width,
                        height,
                        0
                    )
                }
            }
            val error = bridge.getLastError()
            return QrcodeResults.parseResult(result, error, bridge)
        } catch (e: IllegalStateException) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): invalid bitmap state: ${e.message}")
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        } catch (e: IllegalArgumentException) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): invalid bitmap argument: ${e.message}")
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        } catch (e: Exception) {
            bridge.log(
                LogLevel.ERROR,
                "detectQRCodeSync(Bitmap) failed: ${e.javaClass.simpleName}: ${e.message}"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL)
        } finally {
            if (result != 0L) {
                bridge.releaseResult(result)
            }
        }
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap asynchronously.
     *
     * @param image    The Android Bitmap image.
     * @param callback The callback to receive the results.
     */
    fun detectQRCode(image: Bitmap?, callback: QrcodeCallback?) {
        executor.execute {
            val results = detectQRCodeSync(image)
            callback?.onResult(results)
        }
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap using coroutines.
     *
     * This suspend function runs the detection on the internal thread pool and supports
     * structured concurrency with cancellation.
     *
     * @param image The Android Bitmap image.
     * @return The detection results.
     */
    suspend fun detectQRCode(image: Bitmap?): QrcodeResults = withContext(dispatcher) {
        detectQRCodeSync(image)
    }

    /**
     * Detects and decodes a QR code from raw pixel data synchronously.
     *
     * @param pixels The raw pixel data.
     * @param format The pixel format.
     * @param width  The image width.
     * @param height The image height.
     * @return The detection results.
     */
    fun detectQRCodeSync(
        pixels: ByteArray?, format: PixelFormat, width: Int, height: Int
    ): QrcodeResults = detectQRCodeSync(pixels, format, width, height, 0)

    /** Decodes raw pixels. [stride] is the byte distance between row starts, or 0 for packed rows. */
    fun detectQRCodeSync(
        pixels: ByteArray?, format: PixelFormat, width: Int, height: Int, stride: Int
    ): QrcodeResults {
        if (pixels == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        return runNativeDecode("detectQRCodeSync(pixels)") { handle ->
            bridge.detectAndDecodePixels(handle, pixels, format.nativeValue, width, height, stride)
        }
    }

    /**
     * Detects and decodes a QR code from raw pixel data asynchronously.
     *
     * @param pixels   The raw pixel data.
     * @param format   The pixel format.
     * @param width    The image width.
     * @param height   The image height.
     * @param callback The callback to receive the results.
     */
    fun detectQRCode(
        pixels: ByteArray?, format: PixelFormat, width: Int, height: Int, callback: QrcodeCallback?
    ) = detectQRCode(pixels, format, width, height, 0, callback)

    /**
     * Keep the buffer unchanged until the callback.
     * [stride] is the byte distance between row starts, or 0 for packed rows.
     */
    fun detectQRCode(
        pixels: ByteArray?, format: PixelFormat, width: Int, height: Int, stride: Int,
        callback: QrcodeCallback?
    ) {
        executor.execute {
            val results = detectQRCodeSync(pixels, format, width, height, stride)
            callback?.onResult(results)
        }
    }

    /**
     * Detects and decodes a QR code from raw pixel data using coroutines.
     *
     * This suspend function runs the detection on the internal thread pool and supports
     * structured concurrency with cancellation.
     *
     * @param pixels The raw pixel data.
     * @param format The pixel format.
     * @param width  The image width.
     * @param height The image height.
     * @return The detection results.
     */
    suspend fun detectQRCode(
        pixels: ByteArray?, format: PixelFormat, width: Int, height: Int
    ): QrcodeResults = detectQRCode(pixels, format, width, height, 0)

    /** Decodes on a worker. [stride] is the byte distance between row starts, or 0 for packed rows. */
    suspend fun detectQRCode(
        pixels: ByteArray?, format: PixelFormat, width: Int, height: Int, stride: Int
    ): QrcodeResults = withContext(dispatcher) {
        detectQRCodeSync(pixels, format, width, height, stride)
    }

    companion object {
        private val workerId = AtomicInteger(1)
        private val threadPool: ExecutorService = Executors.newFixedThreadPool(
            max(1, Runtime.getRuntime().availableProcessors() - 1)
        ) { runnable ->
            Thread(runnable, "zzt-qrcode-worker-${workerId.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        private val defaultDispatcher: CoroutineDispatcher = threadPool.asCoroutineDispatcher()
    }
}
