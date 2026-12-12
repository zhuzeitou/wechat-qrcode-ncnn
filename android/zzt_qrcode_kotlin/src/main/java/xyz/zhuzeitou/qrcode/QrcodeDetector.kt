package xyz.zhuzeitou.qrcode

import android.graphics.Bitmap
import android.os.Build
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
 * Async array calls borrow the input unless [InputOwnership.COPY] is requested. Keep borrowed
 * arrays and bitmaps unchanged (do not recycle) until completion. File contents are read on
 * the worker. Cancellation can skip queued work but cannot interrupt native inference.
 *
 * Implements [AutoCloseable] to ensure the native detector is released.
 */
class QrcodeDetector internal constructor(
    private val bridge: NativeBridge,
    private val executor: Executor = threadPool,
    private val dispatcher: CoroutineDispatcher = defaultDispatcher,
    options: QrcodeDetectorOptions? = null
) : AutoCloseable {
    /**
     * Pixel format definition.
     */
    enum class PixelFormat(internal val nativeValue: Int, internal val bytesPerPixel: Int) {
        GRAY(0, 1),
        RGB(1, 3),
        BGR(2, 3),
        RGBA(3, 4),
        BGRA(4, 4),
        ARGB(5, 4),
        ABGR(6, 4),
    }

    enum class InputOwnership {
        /** Keep the array unchanged until the callback or coroutine completes. */
        BORROW,
        /** Snapshot on the calling thread before dispatch, dropping row padding. */
        COPY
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

    private val logRoute = ManagedLogRoute.from(options)
    private val nativeDetector: AtomicLong

    init {
        val handle: Long
        if (options == null) {
            handle = bridge.createDetector()
        } else {
            val logger = options.logger
            var loggerHandle = 0L
            if (logger != null) {
                loggerHandle = logger.tryBorrowNativeHandle()
                if (loggerHandle == 0L) {
                    val errorCode = QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE
                    logRoute.log(
                        bridge,
                        LogLevel.ERROR,
                        errorCode,
                        "QrcodeDetector.init",
                        "QrcodeDetector: failed to initialize native detector ($errorCode)"
                    )
                    throw QrcodeInitializationException(errorCode)
                }
            }
            val logFlags = if (options.propagateToRuntime) 1 else 0
            handle = try {
                bridge.createDetectorWithOptions(loggerHandle, logFlags)
            } finally {
                logger?.endBorrowNativeHandle()
            }
        }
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
            logRoute.log(
                bridge,
                LogLevel.ERROR,
                errorCode,
                "QrcodeDetector.init",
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
     * Creates a new QrcodeDetector instance with the specified [options].
     *
     * @param options Optional logger and runtime propagation configuration.
     * @throws QrcodeInitializationException if native detector initialization fails or the
     *         configured [QrcodeLogger] is already closed.
     */
    constructor(options: QrcodeDetectorOptions?) : this(DefaultNativeBridge, options = options)

    /**
     * Releases the handle once without waiting for work. Queued decodes see an invalid
     * handle; a decode that acquired the native detector can still complete.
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
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                operation,
                "$operation: detector handle is invalid or already closed"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE)
        }

        var result = 0L
        try {
            result = decode(handle)
            val error = bridge.getLastError()
            return QrcodeResults.parseResult(result, error, bridge, logRoute)
        } catch (e: Exception) {
            logRoute.log(
                bridge,
                LogLevel.ERROR,
                QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL,
                operation,
                "$operation failed: ${e.javaClass.simpleName}: ${e.message}"
            )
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
    fun detectQRCode(image: ByteArray?, callback: QrcodeCallback?) =
        detectQRCode(image, InputOwnership.BORROW, callback)

    /** With [InputOwnership.COPY], the caller may reuse [image] as soon as this returns. */
    fun detectQRCode(image: ByteArray?, ownership: InputOwnership, callback: QrcodeCallback?) {
        val input = if (ownership == InputOwnership.BORROW) image else snapshot(image) {
            return deliverError(callback, it)
        }
        executor.execute {
            val results = detectQRCodeSync(input)
            callback?.onResult(results)
        }
    }

    private fun deliverError(callback: QrcodeCallback?, result: QrcodeResults) {
        executor.execute { callback?.onResult(result) }
    }

    // Encoded data is a single packed row. Validate before allocation, including on 32-bit ABIs.
    private inline fun snapshot(
        bytes: ByteArray?, rowBytes: Long = bytes?.size?.toLong() ?: 0L,
        height: Int = 1, stride: Int = 0, fail: (QrcodeResults) -> Nothing
    ): ByteArray {
        if (bytes == null || rowBytes <= 0 || rowBytes > bytes.size || height <= 0 ||
            stride < 0 || (stride != 0 && stride < rowBytes)
        ) {
            fail(QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT))
        }
        val row = rowBytes.toInt()
        val step = if (stride == 0) row else stride
        if (step.toLong() * (height - 1) + rowBytes > bytes.size) {
            fail(QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT))
        }
        if (nativeDetector.get() == 0L) {
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                "detectQRCode",
                "detectQRCode: detector already closed"
            )
            fail(QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE))
        }
        if (row == step) return bytes.copyOf(row * height)
        val packed = ByteArray(row * height)
        for (y in 0 until height) System.arraycopy(bytes, y * step, packed, y * row, row)
        return packed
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
    suspend fun detectQRCode(image: ByteArray?): QrcodeResults =
        detectQRCode(image, InputOwnership.BORROW)

    /** [InputOwnership.COPY] snapshots [image] before the first dispatcher switch. */
    suspend fun detectQRCode(image: ByteArray?, ownership: InputOwnership): QrcodeResults {
        currentCoroutineContext().ensureActive()
        val input = if (ownership == InputOwnership.BORROW) image else snapshot(image) { return it }
        return withContext(dispatcher) { detectQRCodeSync(input) }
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
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                "detectQRCodeSync(Bitmap)",
                "detectQRCodeSync(Bitmap): bitmap is recycled"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) {
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                "detectQRCodeSync(Bitmap)",
                "detectQRCodeSync(Bitmap): invalid bitmap dimensions (${width}x${height})"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        val config = image.config
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && config == Bitmap.Config.HARDWARE) {
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                "detectQRCodeSync(Bitmap)",
                "detectQRCodeSync(Bitmap): HARDWARE bitmap is not readable on CPU"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        val handle = nativeDetector.get()
        if (handle == 0L) {
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                "detectQRCodeSync(Bitmap)",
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
                        logRoute.log(
                            bridge,
                            LogLevel.WARN,
                            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                            "detectQRCodeSync(Bitmap)",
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
                        logRoute.log(
                            bridge,
                            LogLevel.WARN,
                            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                            "detectQRCodeSync(Bitmap)",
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
            return QrcodeResults.parseResult(result, error, bridge, logRoute)
        } catch (e: IllegalStateException) {
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                "detectQRCodeSync(Bitmap)",
                "detectQRCodeSync(Bitmap): invalid bitmap state: ${e.message}"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        } catch (e: IllegalArgumentException) {
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                "detectQRCodeSync(Bitmap)",
                "detectQRCodeSync(Bitmap): invalid bitmap argument: ${e.message}"
            )
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        } catch (e: Exception) {
            logRoute.log(
                bridge,
                LogLevel.ERROR,
                QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL,
                "detectQRCodeSync(Bitmap)",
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
    ) = detectQRCode(pixels, format, width, height, stride, InputOwnership.BORROW, callback)

    /** [InputOwnership.COPY] packs the active pixels of each row before queueing. */
    fun detectQRCode(
        pixels: ByteArray?, format: PixelFormat, width: Int, height: Int, stride: Int,
        ownership: InputOwnership, callback: QrcodeCallback?
    ) {
        val copy = ownership == InputOwnership.COPY
        val input = if (!copy) pixels else snapshot(pixels, width.toLong() * format.bytesPerPixel, height, stride) {
            return deliverError(callback, it)
        }
        executor.execute {
            val results = detectQRCodeSync(input, format, width, height, if (copy) 0 else stride)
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
    ): QrcodeResults = detectQRCode(pixels, format, width, height, stride, InputOwnership.BORROW)

    /** [InputOwnership.COPY] packs [pixels] before the first dispatcher switch. */
    suspend fun detectQRCode(
        pixels: ByteArray?, format: PixelFormat, width: Int, height: Int, stride: Int,
        ownership: InputOwnership
    ): QrcodeResults {
        currentCoroutineContext().ensureActive()
        val copy = ownership == InputOwnership.COPY
        val input = if (!copy) pixels else snapshot(pixels, width.toLong() * format.bytesPerPixel, height, stride) {
            return it
        }
        return withContext(dispatcher) {
            detectQRCodeSync(input, format, width, height, if (copy) 0 else stride)
        }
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
