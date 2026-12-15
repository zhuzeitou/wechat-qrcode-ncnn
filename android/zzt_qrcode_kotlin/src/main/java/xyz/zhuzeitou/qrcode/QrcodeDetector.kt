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
    internal val executor: Executor = threadPool,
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

    /** True once [close] has released the native handle. Package-internal for frame processors. */
    internal val isClosed: Boolean
        get() = nativeDetector.get() == 0L

    /**
     * Validates a direct [ByteBuffer] for zero-copy pixel input.
     *
     * Returns `null` when [pixels] starts at its current position and contains every active row
     * for the supplied layout. Row padding is allowed when [stride] is greater than the packed
     * row width. The buffer bounds are only read, never modified.
     */
    internal fun validateDirectPixelBuffer(
        pixels: ByteBuffer,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int
    ): QrcodeResults.QrcodeErrorCode? {
        if (!pixels.isDirect) return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        if (width <= 0 || height <= 0 || stride < 0) {
            return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        }
        val rowBytes = width.toLong() * format.bytesPerPixel
        val rowStep = if (stride == 0) rowBytes else stride.toLong()
        if (rowStep < rowBytes) return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        val remaining = pixels.remaining()
        if (remaining <= 0 || rowBytes > remaining) {
            return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        }
        // Division form avoids overflow for hostile width/height combinations.
        if (height > 1 && rowStep > (remaining - rowBytes) / (height - 1)) {
            return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        }
        return null
    }

    /**
     * Validates a packed or padded pixel array for full-image decoding.
     *
     * Returns `null` when [pixels] contains every active row for the supplied layout. Uses the
     * same division-based bounds check as [validateDirectPixelBuffer] so hostile width/height
     * combinations cannot overflow. Shared with ROI snapshot helpers.
     */
    internal fun validatePixelArrayLayout(
        pixels: ByteArray,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int
    ): QrcodeResults.QrcodeErrorCode? {
        if (width <= 0 || height <= 0 || stride < 0) {
            return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        }
        val rowBytes = width.toLong() * format.bytesPerPixel
        val rowStep = if (stride == 0) rowBytes else stride.toLong()
        if (rowStep < rowBytes) return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        val size = pixels.size.toLong()
        if (rowBytes > size) return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        if (height > 1 && rowStep > (size - rowBytes) / (height - 1)) {
            return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
        }
        return null
    }

    private fun rejectInvalidArgument(operation: String, detail: String): QrcodeResults {
        logRoute.log(
            bridge,
            LogLevel.WARN,
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
            operation,
            "$operation: $detail"
        )
        return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
    }

    /**
     * Copies only [region] rows from a pixel array into a tightly packed array, dropping both row
     * padding and pixels outside the region. Returns `null` when the full-image layout or region
     * is invalid. Package-internal so frame processors can reuse the same snapshot semantics.
     */
    internal fun snapshotPixelArray(
        pixels: ByteArray,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion
    ): ByteArray? {
        if (validatePixelArrayLayout(pixels, format, width, height, stride) != null) return null
        if (!region.fits(width, height)) return null
        val bytesPerPixel = format.bytesPerPixel
        val rowBytes = width.toLong() * bytesPerPixel
        val rowStep = if (stride == 0) rowBytes else stride.toLong()
        val roiRowBytes = region.width.toLong() * bytesPerPixel
        val snapshot = ByteArray((roiRowBytes * region.height).toInt())
        val row = roiRowBytes.toInt()
        var source = region.y.toLong() * rowStep + region.x.toLong() * bytesPerPixel
        for (y in 0 until region.height) {
            System.arraycopy(pixels, source.toInt(), snapshot, y * row, row)
            source += rowStep
        }
        return snapshot
    }

    /**
     * Copies the active rows of a direct buffer into a tightly packed array, dropping row
     * padding. Returns `null` when the layout is invalid; the source bounds are never modified.
     * Package-internal so frame processors can reuse the exact same snapshot semantics.
     */
    internal fun snapshotDirectPixelBuffer(
        pixels: ByteBuffer,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int
    ): ByteArray? = snapshotDirectPixelBuffer(pixels, format, width, height, stride, null)

    /**
     * Copies only [region] rows of a direct buffer into a tightly packed array, dropping row
     * padding and pixels outside the region. Returns `null` when the full-image layout or region
     * is invalid; the source position and limit are never modified. Package-internal so frame
     * processors can reuse the same snapshot semantics.
     */
    internal fun snapshotDirectPixelBuffer(
        pixels: ByteBuffer,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?
    ): ByteArray? {
        if (validateDirectPixelBuffer(pixels, format, width, height, stride) != null) return null
        if (region != null && !region.fits(width, height)) return null
        val bytesPerPixel = format.bytesPerPixel
        val rowBytes = width.toLong() * bytesPerPixel
        val rowStep = if (stride == 0) rowBytes else stride.toLong()
        val startRow = region?.y ?: 0
        val rowCount = region?.height ?: height
        val packedRowBytes = (region?.width ?: width).toLong() * bytesPerPixel
        val colOffset = (region?.x ?: 0).toLong() * bytesPerPixel
        val packed = ByteArray((packedRowBytes * rowCount).toInt())
        val duplicate = pixels.duplicate()
        val start = duplicate.position()
        val row = packedRowBytes.toInt()
        if (region == null && rowStep == rowBytes) {
            duplicate.limit(start + packed.size)
            duplicate.get(packed)
        } else {
            val end = duplicate.limit()
            var source = start + startRow * rowStep + colOffset
            for (y in 0 until rowCount) {
                // Restore the original limit before moving past the previous row's slice.
                duplicate.limit(end)
                duplicate.position(source.toInt())
                duplicate.limit((source + row).toInt())
                duplicate.get(packed, y * row, row)
                source += rowStep
            }
        }
        return packed
    }

    /**
     * Decodes an already tightly packed region snapshot and restores full-image points by adding
     * [originX]/[originY] exactly once. The snapshot is never cropped or translated again.
     */
    internal fun detectPackedSnapshotSync(
        snapshot: ByteArray,
        format: PixelFormat,
        width: Int,
        height: Int,
        originX: Int,
        originY: Int
    ): QrcodeResults = runNativeDecode("detectQRCodeSync(pixels)", originX, originY) { handle ->
        bridge.detectAndDecodePixels(handle, snapshot, format.nativeValue, width, height, 0)
    }

    private fun invalidDirectBuffer(
        operation: String,
        error: QrcodeResults.QrcodeErrorCode,
        pixels: ByteBuffer? = null
    ): QrcodeResults {
        val detail = if (pixels != null && !pixels.isDirect) {
            "non-direct ByteBuffer would require a hidden copy; allocate a direct buffer"
        } else {
            "invalid ByteBuffer pixel layout"
        }
        logRoute.log(bridge, LogLevel.WARN, error, operation, "$operation: $detail")
        return QrcodeResults.fromError(error)
    }

    private fun closedDetector(operation: String): QrcodeResults {
        logRoute.log(
            bridge,
            LogLevel.WARN,
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
            operation,
            "$operation: detector already closed"
        )
        return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE)
    }

    private inline fun runNativeDecode(
        operation: String,
        originX: Int = 0,
        originY: Int = 0,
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
            return QrcodeResults.parseResult(
                result, error, bridge, logRoute, originX, originY
            )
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
    fun detectQRCodeSync(image: Bitmap?): QrcodeResults = detectQRCodeSyncInternal(image, null)

    /**
     * Detects and decodes a QR code from an Android Bitmap region synchronously.
     *
     * [region] uses top-left full-bitmap pixel coordinates and must lie completely inside the
     * bitmap; invalid regions are rejected instead of being clamped. A null [region] is exactly
     * equivalent to [detectQRCodeSync]. Returned points stay in full-bitmap coordinates for every
     * Bitmap configuration.
     *
     * @param image The Android Bitmap image.
     * @param region Optional region of interest, or null for the full bitmap.
     * @return The detection results.
     */
    fun detectQRCodeSync(image: Bitmap?, region: QrcodeRegion?): QrcodeResults {
        if (region == null) return detectQRCodeSync(image)
        return detectQRCodeSyncInternal(image, region)
    }

    private fun detectQRCodeSyncInternal(image: Bitmap?, region: QrcodeRegion?): QrcodeResults {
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
        if (region != null && !region.fits(width, height)) {
            logRoute.log(
                bridge,
                LogLevel.WARN,
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                "detectQRCodeSync(Bitmap)",
                "detectQRCodeSync(Bitmap): region does not fit bitmap bounds"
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
            val nativeFormat = when (config) {
                Bitmap.Config.ALPHA_8 -> PixelFormat.GRAY
                Bitmap.Config.ARGB_8888 -> PixelFormat.RGBA
                else -> null
            }
            val byteCount = if (nativeFormat != null) image.byteCount else 0
            if (nativeFormat != null && byteCount <= 0) {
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
            val cropWidth = region?.width ?: width
            val cropHeight = region?.height ?: height
            val pixelCount = if (nativeFormat == null) {
                cropWidth.toLong() * cropHeight.toLong()
            } else {
                0L
            }
            if (nativeFormat == null && pixelCount > Int.MAX_VALUE) {
                logRoute.log(
                    bridge,
                    LogLevel.WARN,
                    QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    "detectQRCodeSync(Bitmap)",
                    "detectQRCodeSync(Bitmap): bitmap pixel count overflow (${cropWidth}x${cropHeight})"
                )
                return QrcodeResults.fromError(
                    QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
                )
            }
            result = decodeBitmapRouted(
                bridge = bridge,
                handle = handle,
                width = width,
                height = height,
                byteCount = byteCount,
                rowStride = if (nativeFormat != null) image.rowBytes.coerceAtLeast(0) else 0,
                nativeFormat = nativeFormat,
                region = region,
                decodeNativeBitmap = {
                    if (region == null) {
                        bridge.detectAndDecodeBitmap(handle, image)
                    } else {
                        bridge.detectAndDecodeBitmapRoi(
                            handle, image, region.x, region.y, region.width, region.height
                        )
                    }
                },
                copyPixelsToBuffer = { pixels ->
                    image.copyPixelsToBuffer(ByteBuffer.wrap(pixels))
                },
                decodeIntArray = {
                    val pixels = IntArray(pixelCount.toInt())
                    if (region == null) {
                        image.getPixels(pixels, 0, width, 0, 0, width, height)
                    } else {
                        image.getPixels(
                            pixels, 0, region.width,
                            region.x, region.y, region.width, region.height
                        )
                    }
                    bridge.detectAndDecodePixels(
                        handle,
                        pixels,
                        PixelFormat.BGRA.nativeValue,
                        cropWidth,
                        cropHeight,
                        0
                    )
                }
            )
            val error = bridge.getLastError()
            // Only the IntArray crop path reports points relative to the region. Native bitmap and
            // pixel-copy decodes already return full-image coordinates.
            val originX = if (nativeFormat == null) region?.x ?: 0 else 0
            val originY = if (nativeFormat == null) region?.y ?: 0 else 0
            return QrcodeResults.parseResult(
                result, error, bridge, logRoute, originX, originY
            )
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
     * Detects and decodes a QR code from an Android Bitmap region asynchronously.
     *
     * A null [region] is exactly equivalent to [detectQRCode]. Otherwise the bitmap and region
     * are validated on the worker through [detectQRCodeSync], and returned points stay in
     * full-bitmap coordinates.
     *
     * @param image    The Android Bitmap image.
     * @param region   Optional region of interest, or null for the full bitmap.
     * @param callback The callback to receive the results.
     */
    fun detectQRCode(image: Bitmap?, region: QrcodeRegion?, callback: QrcodeCallback?) {
        if (region == null) return detectQRCode(image, callback)
        executor.execute {
            callback?.onResult(detectQRCodeSync(image, region))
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
     * Detects and decodes a QR code from an Android Bitmap region using coroutines.
     *
     * A null [region] is exactly equivalent to [detectQRCode]. Returned points stay in
     * full-bitmap coordinates.
     *
     * @param image  The Android Bitmap image.
     * @param region Optional region of interest, or null for the full bitmap.
     * @return The detection results.
     */
    suspend fun detectQRCode(image: Bitmap?, region: QrcodeRegion?): QrcodeResults {
        if (region == null) return detectQRCode(image)
        return withContext(dispatcher) {
            detectQRCodeSync(image, region)
        }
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
     * Detects and decodes a QR code from a raw pixel array region synchronously.
     *
     * [pixels] must still describe the full parent image; [region] uses top-left full-image pixel
     * coordinates, and only that region is decoded. The pixel layout and region are validated
     * before any native call; invalid input is rejected with
     * [QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT] instead of being clamped. Returned
     * points are already translated to full-image coordinates.
     *
     * @param pixels The full-image raw pixel data.
     * @param format The pixel format.
     * @param width  The full-image width.
     * @param height The full-image height.
     * @param stride The byte distance between row starts, or 0 for packed rows.
     * @param region Optional region of interest, or null for the full image.
     * @return The detection results.
     */
    fun detectQRCodeSync(
        pixels: ByteArray?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?
    ): QrcodeResults {
        if (region == null) return detectQRCodeSync(pixels, format, width, height, stride)
        val operation = "detectQRCodeSync(pixels, QrcodeRegion)"
        val input = pixels ?: return rejectInvalidArgument(operation, "null pixel buffer")
        if (validatePixelArrayLayout(input, format, width, height, stride) != null) {
            return rejectInvalidArgument(operation, "invalid pixel layout")
        }
        if (!region.fits(width, height)) {
            return rejectInvalidArgument(operation, "region does not fit image bounds")
        }
        return runNativeDecode(operation) { handle ->
            bridge.detectAndDecodePixelsRoi(
                handle, input, format.nativeValue, width, height, stride,
                region.x, region.y, region.width, region.height
            )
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
     * Detects and decodes a raw pixel array region asynchronously with [InputOwnership.BORROW].
     *
     * A null [region] delegates to the existing full-image overload.
     */
    fun detectQRCode(
        pixels: ByteArray?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?,
        callback: QrcodeCallback?
    ) = detectQRCode(
        pixels, format, width, height, stride, region, InputOwnership.BORROW, callback
    )

    /**
     * Detects and decodes a raw pixel array region asynchronously.
     *
     * A null [region] delegates to the existing full-image overload. [InputOwnership.BORROW]
     * queues the full-image buffer and region unchanged. [InputOwnership.COPY] validates the
     * layout and region, checks that the detector is open, snapshots only the region bytes on the
     * calling thread, and decodes the tightly packed snapshot on the worker.
     */
    fun detectQRCode(
        pixels: ByteArray?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?,
        ownership: InputOwnership,
        callback: QrcodeCallback?
    ) {
        if (region == null) {
            return detectQRCode(pixels, format, width, height, stride, ownership, callback)
        }
        val operation = "detectQRCode(pixels, QrcodeRegion)"
        if (ownership == InputOwnership.BORROW) {
            executor.execute {
                callback?.onResult(
                    detectQRCodeSync(pixels, format, width, height, stride, region)
                )
            }
            return
        }
        val input = pixels
            ?: return deliverError(
                callback,
                QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
            )
        if (validatePixelArrayLayout(input, format, width, height, stride) != null) {
            return deliverError(
                callback,
                QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
            )
        }
        if (!region.fits(width, height)) {
            return deliverError(
                callback,
                rejectInvalidArgument(operation, "region does not fit image bounds")
            )
        }
        if (isClosed) {
            return deliverError(callback, closedDetector(operation))
        }
        val snapshot = snapshotPixelArray(input, format, width, height, stride, region)
            ?: return deliverError(
                callback,
                QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
            )
        executor.execute {
            callback?.onResult(
                detectPackedSnapshotSync(
                    snapshot, format, region.width, region.height, region.x, region.y
                )
            )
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

    /**
     * Detects and decodes a raw pixel array region using coroutines with
     * [InputOwnership.BORROW]. A null [region] delegates to the full-image overload.
     */
    suspend fun detectQRCode(
        pixels: ByteArray?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?
    ): QrcodeResults = detectQRCode(
        pixels, format, width, height, stride, region, InputOwnership.BORROW
    )

    /**
     * Detects and decodes a raw pixel array region using coroutines.
     *
     * A null [region] delegates to the full-image overload. Cancellation is checked before any
     * ROI snapshot is allocated; [InputOwnership.COPY] then validates the layout and region,
     * checks that the detector is open, and copies only the region bytes before the first
     * dispatcher switch.
     */
    suspend fun detectQRCode(
        pixels: ByteArray?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?,
        ownership: InputOwnership
    ): QrcodeResults {
        if (region == null) {
            return detectQRCode(pixels, format, width, height, stride, ownership)
        }
        currentCoroutineContext().ensureActive()
        if (ownership == InputOwnership.BORROW) {
            return withContext(dispatcher) {
                detectQRCodeSync(pixels, format, width, height, stride, region)
            }
        }
        val operation = "detectQRCode(pixels, QrcodeRegion)"
        val input = pixels
            ?: return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        if (validatePixelArrayLayout(input, format, width, height, stride) != null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        }
        if (!region.fits(width, height)) {
            return rejectInvalidArgument(operation, "region does not fit image bounds")
        }
        if (isClosed) return closedDetector(operation)
        val snapshot = snapshotPixelArray(input, format, width, height, stride, region)
            ?: return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        return withContext(dispatcher) {
            detectPackedSnapshotSync(
                snapshot, format, region.width, region.height, region.x, region.y
            )
        }
    }

    /**
     * Detects and decodes a QR code from direct buffer pixels synchronously.
     *
     * [pixels] is read starting at its current position; its position and limit are never
     * modified, and a direct buffer is passed to the native core without copying. A null buffer or
     * format, and every heap buffer, is rejected with
     * [QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT] to avoid a hidden copy. [stride] is
     * the byte distance between row starts, or 0 for packed rows; row padding is allowed when the
     * stride exceeds the packed row width.
     */
    fun detectQRCodeSync(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int
    ): QrcodeResults = detectQRCodeSync(pixels, format, width, height, 0)

    /** Synchronous zero-copy direct-buffer decode; see the 4-argument overload. */
    fun detectQRCodeSync(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int
    ): QrcodeResults {
        val buffer = pixels
            ?: return invalidDirectBuffer("detectQRCodeSync(ByteBuffer)", QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        val pixelFormat = format
            ?: return invalidDirectBuffer("detectQRCodeSync(ByteBuffer)", QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer)
        val invalid = validateDirectPixelBuffer(buffer, pixelFormat, width, height, stride)
        if (invalid != null) {
            return invalidDirectBuffer("detectQRCodeSync(ByteBuffer)", invalid, buffer)
        }
        return runNativeDecode("detectQRCodeSync(ByteBuffer)") { handle ->
            bridge.detectAndDecodePixels(
                handle,
                buffer,
                pixelFormat.nativeValue,
                width,
                height,
                stride,
                buffer.position(),
                buffer.remaining()
            )
        }
    }

    /**
     * Detects and decodes a QR code from a direct buffer region synchronously.
     *
     * [pixels] keeps describing the full parent image; [region] uses top-left full-image pixel
     * coordinates and only that region is decoded. The buffer bounds, pixel layout, and region are
     * validated before any native call. The position and limit are never modified. Invalid input
     * is rejected with [QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT] instead of being
     * clamped, and returned points are already translated to full-image coordinates.
     *
     * @param pixels The full-image direct pixel buffer, read from its current position.
     * @param format The pixel format.
     * @param width  The full-image width.
     * @param height The full-image height.
     * @param stride The byte distance between row starts, or 0 for packed rows.
     * @param region Optional region of interest, or null for the full image.
     * @return The detection results.
     */
    fun detectQRCodeSync(
        pixels: ByteBuffer?,
        format: PixelFormat?,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?
    ): QrcodeResults {
        if (region == null) return detectQRCodeSync(pixels, format, width, height, stride)
        val operation = "detectQRCodeSync(ByteBuffer, QrcodeRegion)"
        val buffer = pixels
            ?: return invalidDirectBuffer(operation, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        val pixelFormat = format
            ?: return invalidDirectBuffer(operation, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer)
        val invalid = validateDirectPixelBuffer(buffer, pixelFormat, width, height, stride)
        if (invalid != null) {
            return invalidDirectBuffer(operation, invalid, buffer)
        }
        if (!region.fits(width, height)) {
            return rejectInvalidArgument(operation, "region does not fit image bounds")
        }
        return runNativeDecode(operation) { handle ->
            bridge.detectAndDecodePixelsRoi(
                handle,
                buffer,
                pixelFormat.nativeValue,
                width,
                height,
                stride,
                buffer.position(),
                buffer.remaining(),
                region.x,
                region.y,
                region.width,
                region.height
            )
        }
    }

    /**
     * Detects and decodes a QR code from direct buffer pixels asynchronously using
     * [InputOwnership.BORROW] and packed rows.
     */
    fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, callback: QrcodeCallback?
    ) = detectQRCode(pixels, format, width, height, 0, callback)

    /** Asynchronous direct-buffer decode; [stride] is the byte distance between row starts. */
    fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int,
        callback: QrcodeCallback?
    ) = detectQRCode(pixels, format, width, height, stride, InputOwnership.BORROW, callback)

    /**
     * Asynchronous direct-buffer decode.
     *
     * [InputOwnership.BORROW] keeps the pixel content unchanged until the callback, but the
     * position and limit are captured at submission through a duplicate view (no pixel copy) and
     * are never modified. [InputOwnership.COPY] validates and snapshots the active rows on the
     * calling thread, dropping row padding, so the caller may reuse or mutate [pixels]
     * immediately after this returns.
     */
    fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int,
        ownership: InputOwnership, callback: QrcodeCallback?
    ) {
        val buffer = pixels
            ?: return deliverError(
                callback,
                invalidDirectBuffer("detectQRCode(ByteBuffer)", QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
            )
        val pixelFormat = format
            ?: return deliverError(
                callback,
                invalidDirectBuffer("detectQRCode(ByteBuffer)", QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer)
            )
        // Freeze the submission bounds without copying pixels: later changes to the caller's
        // position/limit cannot widen or shift the asynchronous read.
        val frozen = if (ownership == InputOwnership.COPY) buffer else buffer.duplicate()
        val invalid = validateDirectPixelBuffer(frozen, pixelFormat, width, height, stride)
        if (invalid != null) {
            return deliverError(callback, invalidDirectBuffer("detectQRCode(ByteBuffer)", invalid, frozen))
        }
        if (ownership != InputOwnership.COPY) {
            executor.execute {
                callback?.onResult(detectQRCodeSync(frozen, pixelFormat, width, height, stride))
            }
            return
        }
        if (isClosed) {
            return deliverError(callback, closedDetector("detectQRCode(ByteBuffer)"))
        }
        val snapshot = snapshotDirectPixelBuffer(buffer, pixelFormat, width, height, stride)
            ?: return deliverError(
                callback,
                invalidDirectBuffer("detectQRCode(ByteBuffer)", QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer)
            )
        executor.execute {
            callback?.onResult(detectQRCodeSync(snapshot, pixelFormat, width, height, 0))
        }
    }

    /**
     * Detects and decodes a direct buffer region asynchronously with [InputOwnership.BORROW].
     * A null [region] delegates to the existing full-image overload.
     */
    fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int,
        region: QrcodeRegion?, callback: QrcodeCallback?
    ) = detectQRCode(
        pixels, format, width, height, stride, region, InputOwnership.BORROW, callback
    )

    /**
     * Asynchronous direct-buffer region decode.
     *
     * A null [region] delegates to the existing full-image overload. [InputOwnership.BORROW]
     * freezes the submission bounds through a duplicate view (no pixel copy) and queues the full
     * image plus region. [InputOwnership.COPY] validates the layout and region, checks that the
     * detector is open, snapshots only the region rows on the calling thread, and decodes the
     * tightly packed snapshot on the worker.
     */
    fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int,
        region: QrcodeRegion?, ownership: InputOwnership, callback: QrcodeCallback?
    ) {
        if (region == null) {
            return detectQRCode(pixels, format, width, height, stride, ownership, callback)
        }
        val operation = "detectQRCode(ByteBuffer, QrcodeRegion)"
        val buffer = pixels
            ?: return deliverError(
                callback,
                invalidDirectBuffer(operation, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
            )
        val pixelFormat = format
            ?: return deliverError(
                callback,
                invalidDirectBuffer(
                    operation, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer
                )
            )
        if (ownership != InputOwnership.COPY) {
            val frozen = buffer.duplicate()
            val invalid = validateDirectPixelBuffer(frozen, pixelFormat, width, height, stride)
            if (invalid != null) {
                return deliverError(callback, invalidDirectBuffer(operation, invalid, frozen))
            }
            if (!region.fits(width, height)) {
                return deliverError(
                    callback,
                    rejectInvalidArgument(operation, "region does not fit image bounds")
                )
            }
            executor.execute {
                callback?.onResult(
                    detectQRCodeSync(frozen, pixelFormat, width, height, stride, region)
                )
            }
            return
        }
        val invalid = validateDirectPixelBuffer(buffer, pixelFormat, width, height, stride)
        if (invalid != null) {
            return deliverError(callback, invalidDirectBuffer(operation, invalid, buffer))
        }
        if (!region.fits(width, height)) {
            return deliverError(
                callback,
                rejectInvalidArgument(operation, "region does not fit image bounds")
            )
        }
        if (isClosed) {
            return deliverError(callback, closedDetector(operation))
        }
        val snapshot = snapshotDirectPixelBuffer(buffer, pixelFormat, width, height, stride, region)
            ?: return deliverError(
                callback,
                invalidDirectBuffer(
                    operation, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer
                )
            )
        executor.execute {
            callback?.onResult(
                detectPackedSnapshotSync(
                    snapshot, pixelFormat, region.width, region.height, region.x, region.y
                )
            )
        }
    }

    /**
     * Detects and decodes a QR code from direct buffer pixels using coroutines with
     * [InputOwnership.BORROW] and packed rows.
     */
    suspend fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int
    ): QrcodeResults = detectQRCode(pixels, format, width, height, 0)

    /** Coroutine direct-buffer decode; [stride] is the byte distance between row starts. */
    suspend fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int
    ): QrcodeResults = detectQRCode(pixels, format, width, height, stride, InputOwnership.BORROW)

    /**
     * Coroutine direct-buffer decode. [InputOwnership.BORROW] captures the buffer bounds at
     * submission through a duplicate view (no pixel copy) before the first dispatcher switch.
     * [InputOwnership.COPY] validates and snapshots the active rows before that switch, so the
     * caller may reuse [pixels] immediately.
     */
    suspend fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int,
        ownership: InputOwnership
    ): QrcodeResults {
        currentCoroutineContext().ensureActive()
        val buffer = pixels
            ?: return invalidDirectBuffer("detectQRCode(ByteBuffer)", QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT)
        val pixelFormat = format
            ?: return invalidDirectBuffer("detectQRCode(ByteBuffer)", QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer)
        // Freeze the submission bounds without copying pixels before suspending.
        val frozen = if (ownership == InputOwnership.COPY) buffer else buffer.duplicate()
        val invalid = validateDirectPixelBuffer(frozen, pixelFormat, width, height, stride)
        if (invalid != null) {
            return invalidDirectBuffer("detectQRCode(ByteBuffer)", invalid, frozen)
        }
        if (ownership != InputOwnership.COPY) {
            return withContext(dispatcher) {
                detectQRCodeSync(frozen, pixelFormat, width, height, stride)
            }
        }
        if (isClosed) return closedDetector("detectQRCode(ByteBuffer)")
        val snapshot = snapshotDirectPixelBuffer(buffer, pixelFormat, width, height, stride)
            ?: return invalidDirectBuffer("detectQRCode(ByteBuffer)", QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer)
        return withContext(dispatcher) {
            detectQRCodeSync(snapshot, pixelFormat, width, height, 0)
        }
    }

    /**
     * Detects and decodes a direct buffer region using coroutines with
     * [InputOwnership.BORROW]. A null [region] delegates to the full-image overload.
     */
    suspend fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int,
        region: QrcodeRegion?
    ): QrcodeResults = detectQRCode(
        pixels, format, width, height, stride, region, InputOwnership.BORROW
    )

    /**
     * Coroutine direct-buffer region decode.
     *
     * A null [region] delegates to the full-image overload. Cancellation is checked before any
     * ROI snapshot is allocated. [InputOwnership.BORROW] freezes the buffer bounds before the
     * first dispatcher switch and passes the full image plus region. [InputOwnership.COPY]
     * validates the layout and region, checks that the detector is open, and copies only the
     * region rows before that switch.
     */
    suspend fun detectQRCode(
        pixels: ByteBuffer?, format: PixelFormat?, width: Int, height: Int, stride: Int,
        region: QrcodeRegion?, ownership: InputOwnership
    ): QrcodeResults {
        if (region == null) {
            return detectQRCode(pixels, format, width, height, stride, ownership)
        }
        currentCoroutineContext().ensureActive()
        val operation = "detectQRCode(ByteBuffer, QrcodeRegion)"
        val buffer = pixels
            ?: return invalidDirectBuffer(
                operation, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
            )
        val pixelFormat = format
            ?: return invalidDirectBuffer(
                operation, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer
            )
        if (ownership != InputOwnership.COPY) {
            val frozen = buffer.duplicate()
            val invalid = validateDirectPixelBuffer(frozen, pixelFormat, width, height, stride)
            if (invalid != null) {
                return invalidDirectBuffer(operation, invalid, frozen)
            }
            if (!region.fits(width, height)) {
                return rejectInvalidArgument(operation, "region does not fit image bounds")
            }
            return withContext(dispatcher) {
                detectQRCodeSync(frozen, pixelFormat, width, height, stride, region)
            }
        }
        val invalid = validateDirectPixelBuffer(buffer, pixelFormat, width, height, stride)
        if (invalid != null) return invalidDirectBuffer(operation, invalid, buffer)
        if (!region.fits(width, height)) {
            return rejectInvalidArgument(operation, "region does not fit image bounds")
        }
        if (isClosed) return closedDetector(operation)
        val snapshot = snapshotDirectPixelBuffer(buffer, pixelFormat, width, height, stride, region)
            ?: return invalidDirectBuffer(
                operation, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, buffer
            )
        return withContext(dispatcher) {
            detectPackedSnapshotSync(
                snapshot, pixelFormat, region.width, region.height, region.x, region.y
            )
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

/**
 * Routes an eligible bitmap pixel decode through the native pixel lock when supported, else falls
 * back to the existing copied ByteArray path. [nativeFormat] is null for formats handled by the
 * IntArray path, which crops the requested [region] while reading pixels.
 *
 * [region] is null for a full-frame decode. Native bitmap and pixel-copy decodes already report
 * full-image points; the IntArray crop path reports region-relative points, so its caller adds
 * `region.x`/`region.y` exactly once at the parse site.
 *
 * Extracted so JVM unit tests can cover routing without a real [Bitmap].
 */
internal inline fun decodeBitmapRouted(
    bridge: NativeBridge,
    handle: Long,
    width: Int,
    height: Int,
    byteCount: Int,
    rowStride: Int,
    nativeFormat: QrcodeDetector.PixelFormat?,
    region: QrcodeRegion? = null,
    decodeNativeBitmap: () -> Long,
    copyPixelsToBuffer: (ByteArray) -> Unit,
    decodeIntArray: () -> Long
): Long {
    if (nativeFormat == null) return decodeIntArray()
    if (bridge.isNativeBitmapSupported()) return decodeNativeBitmap()
    val pixels = ByteArray(byteCount)
    copyPixelsToBuffer(pixels)
    return if (region == null) {
        bridge.detectAndDecodePixels(
            handle, pixels, nativeFormat.nativeValue, width, height, rowStride
        )
    } else {
        bridge.detectAndDecodePixelsRoi(
            handle, pixels, nativeFormat.nativeValue, width, height, rowStride,
            region.x, region.y, region.width, region.height
        )
    }
}
