package xyz.zhuzeitou.qrcode

import xyz.zhuzeitou.qrcode.QrcodeDetector.InputOwnership
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat
import xyz.zhuzeitou.qrcode.QrcodeDetector.QrcodeCallback
import xyz.zhuzeitou.qrcode.QrcodeResults.QrcodeErrorCode
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Backpressure strategy applied when a new frame arrives while the processor is busy decoding.
 */
enum class QrcodeFrameBackpressureStrategy {
    /** Drop the new frame; the caller keeps ownership of its resources. */
    DROP_IF_BUSY,

    /** Keep the newest frame, releasing any previously queued frame that was not decoded. */
    KEEP_LATEST,
}

/**
 * Outcome of [QrcodeFrameProcessor.submit].
 */
enum class QrcodeFrameSubmitResult {
    ACCEPTED,
    DROPPED_BUSY,
    DROPPED_THROTTLED,
    DROPPED_CLOSED,
    REJECTED_INVALID_ARGUMENT;

    /** True only for [ACCEPTED]. */
    val isAccepted: Boolean
        get() = this == ACCEPTED
}

/**
 * Immutable options for [QrcodeFrameProcessor].
 *
 * @property backpressureStrategy Strategy used when a frame arrives while a decode is in flight.
 * @property maxFps Maximum accepted frames per second. `0.0` disables throttling. Negative,
 *        `NaN`, or infinite values are rejected with [IllegalArgumentException].
 * @property callbackExecutor Executor used to deliver [QrcodeCallback] results. When `null`, the
 *        callback runs on the processor worker thread; posting to a UI thread is up to the caller
 *        (for example a `Handler` dispatcher).
 */
data class QrcodeFrameProcessorOptions @JvmOverloads constructor(
    val backpressureStrategy: QrcodeFrameBackpressureStrategy =
        QrcodeFrameBackpressureStrategy.DROP_IF_BUSY,
    val maxFps: Double = 0.0,
    val callbackExecutor: Executor? = null,
) {
    init {
        require(maxFps >= 0.0 && !maxFps.isNaN() && !maxFps.isInfinite()) {
            "maxFps must be 0.0 (unlimited) or a finite positive value"
        }
    }
}

/**
 * Immutable snapshot of [QrcodeFrameProcessor] counters.
 *
 * @property submittedFrames Total submissions observed, including rejected and dropped ones.
 * @property acceptedFrames Frames accepted for decode.
 * @property processedFrames Frames whose decode finished (successfully or not).
 * @property droppedFrames Frames dropped by throttling, backpressure, or close.
 * @property replacedFrames Queued frames superseded by [QrcodeFrameBackpressureStrategy.KEEP_LATEST].
 * @property failedFrames Accepted frames whose decode returned a non-[QrcodeErrorCode.OK] error.
 * @property lastProcessingDurationNanos Monotonic decode duration of the most recent frame.
 */
data class QrcodeFrameProcessorStats(
    val submittedFrames: Long,
    val acceptedFrames: Long,
    val processedFrames: Long,
    val droppedFrames: Long,
    val replacedFrames: Long,
    val failedFrames: Long,
    val lastProcessingDurationNanos: Long,
) {
    /** [lastProcessingDurationNanos] expressed in milliseconds. */
    val lastProcessingDurationMs: Double
        get() = lastProcessingDurationNanos / 1_000_000.0
}

/**
 * Reusable, single-worker frame processor that decodes QR codes from successive camera frames.
 *
 * A [QrcodeDetector] is borrowed for the lifetime of the processor: [close] never closes or
 * releases the detector, so the caller remains responsible for the detector's own lifecycle.
 *
 * ### Release contract
 *
 * Each frame may carry an `onRelease` [Runnable]. The processor invokes it **exactly once** and
 * **only when [submit] returns [QrcodeFrameSubmitResult.ACCEPTED]**:
 *
 * - [InputOwnership.COPY]: the caller's buffer is snapshotted synchronously before [submit]
 *   returns, and `onRelease` is invoked immediately afterwards (outside any lock) so the frame
 *   source (for example a CameraX `ImageProxy`) can be returned to its pool at once. The caller
 *   may reuse or mutate the input as soon as [submit] returns.
 * - [InputOwnership.BORROW]: `onRelease` is invoked after the frame finishes decoding, after it is
 *   superseded by a [QrcodeFrameBackpressureStrategy.KEEP_LATEST] replacement, or when the
 *   processor is closed while the frame is still pending. The caller must keep the input unchanged
 *   until that release runs.
 * - On any non-[QrcodeFrameSubmitResult.ACCEPTED] result (`DROPPED_*` / `REJECTED_*`) the
 *   processor never invokes `onRelease`; ownership stays entirely with the caller.
 *
 * Callback results are always delivered outside internal locks. When [QrcodeFrameProcessorOptions.callbackExecutor]
 * is set, a result posted there is suppressed if [close] happens before it runs.
 *
 * This class implements [AutoCloseable]; prefer using it with `use { }`.
 */
class QrcodeFrameProcessor internal constructor(
    private val detector: QrcodeDetector,
    private val options: QrcodeFrameProcessorOptions,
    private val callback: QrcodeCallback,
    private val workerExecutor: Executor = detector.executor,
    private val nanoClock: () -> Long = { System.nanoTime() },
) : AutoCloseable {

    private class Frame(
        private val decodeBlock: () -> QrcodeResults,
        private val onRelease: Runnable?,
        internal val region: QrcodeRegion? = null,
        internal val originX: Int = 0,
        internal val originY: Int = 0,
    ) {
        private val released = AtomicBoolean(false)

        fun decode(): QrcodeResults = decodeBlock()

        fun releaseOnce() {
            if (!released.compareAndSet(false, true)) return
            val action = onRelease ?: return
            try {
                action.run()
            } catch (ignored: Exception) {
                // A misbehaving release action must not corrupt frame accounting or kill the worker.
                // Errors (e.g. OutOfMemoryError) are intentionally not swallowed.
            }
        }
    }

    private val lock = Any()
    private val strategy = options.backpressureStrategy
    private val callbackExecutor = options.callbackExecutor
    private val minIntervalNanos: Long =
        if (options.maxFps > 0.0) (1_000_000_000.0 / options.maxFps).toLong() else 0L

    private var closed = false
    private var busy = false
    private var preparing = false
    private var currentFrame: Frame? = null
    private var pendingFrame: Frame? = null
    private var hasAccepted = false
    private var lastAcceptedNanos = 0L

    private var submittedFrames = 0L
    private var acceptedFrames = 0L
    private var processedFrames = 0L
    private var droppedFrames = 0L
    private var replacedFrames = 0L
    private var failedFrames = 0L
    private var lastProcessingDurationNanos = 0L

    /**
     * Creates a processor that borrows [detector] and delivers results to [callback] on the
     * detector's worker executor using default [QrcodeFrameProcessorOptions].
     */
    constructor(detector: QrcodeDetector, callback: QrcodeCallback) : this(
        detector,
        QrcodeFrameProcessorOptions(),
        callback,
        detector.executor,
        { System.nanoTime() },
    )

    /** Creates a processor with explicit [options]; see the two-argument constructor. */
    constructor(
        detector: QrcodeDetector,
        options: QrcodeFrameProcessorOptions,
        callback: QrcodeCallback,
    ) : this(detector, options, callback, detector.executor, { System.nanoTime() })

    /**
     * Submits a direct [ByteBuffer] frame for zero-copy decode.
     *
     * [pixels] is read starting at its current position; its position and limit are never
     * modified. Heap buffers are rejected with [QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT].
     * See the class documentation for the `onRelease` contract.
     */
    @JvmOverloads
    fun submit(
        pixels: ByteBuffer?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int = 0,
        ownership: InputOwnership = InputOwnership.BORROW,
        onRelease: Runnable? = null,
    ): QrcodeFrameSubmitResult {
        val buffer = pixels ?: return reject()
        if (detector.validateDirectPixelBuffer(buffer, format, width, height, stride) != null) {
            return reject()
        }
        val frozen = buffer.duplicate()
        return when (ownership) {
            InputOwnership.BORROW -> acceptBorrow(onRelease) {
                detector.detectQRCodeSync(frozen, format, width, height, stride)
            }
            InputOwnership.COPY -> acceptCopy(
                snapshot = { detector.snapshotDirectPixelBuffer(frozen, format, width, height, stride) },
                decodeSnapshot = { packed -> detector.detectQRCodeSync(packed, format, width, height, 0) },
                onRelease = onRelease,
            )
        }
    }

    /**
     * Submits a direct [ByteBuffer] region frame.
     *
     * [region] uses top-left full-image pixel coordinates and must lie completely inside the
     * described image; invalid regions are rejected with
     * [QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT] before any snapshot or gate. A null
     * [region] is equivalent to the full-image overload. See the class documentation for the
     * `onRelease` contract.
     */
    @JvmOverloads
    fun submit(
        pixels: ByteBuffer?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?,
        ownership: InputOwnership = InputOwnership.BORROW,
        onRelease: Runnable? = null,
    ): QrcodeFrameSubmitResult {
        val buffer = pixels ?: return reject()
        if (detector.validateDirectPixelBuffer(buffer, format, width, height, stride) != null) {
            return reject()
        }
        if (region != null && !region.fits(width, height)) return reject()
        val frozen = buffer.duplicate()
        return when (ownership) {
            InputOwnership.BORROW -> acceptBorrow(
                onRelease = onRelease,
                decode = {
                    detector.detectQRCodeSync(frozen, format, width, height, stride, region)
                },
                region = region,
            )
            InputOwnership.COPY -> acceptCopy(
                snapshot = {
                    detector.snapshotDirectPixelBuffer(
                        frozen, format, width, height, stride, region
                    )
                },
                decodeSnapshot = { packed ->
                    decodePackedSnapshot(packed, format, width, height, region)
                },
                onRelease = onRelease,
                region = region,
                originX = region?.x ?: 0,
                originY = region?.y ?: 0,
            )
        }
    }

    /**
     * Submits a raw pixel [ByteArray] frame.
     *
     * The layout is validated synchronously; invalid dimensions or a too-small buffer return
     * [QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT]. See the class documentation for the
     * `onRelease` contract.
     */
    @JvmOverloads
    fun submit(
        pixels: ByteArray?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int = 0,
        ownership: InputOwnership = InputOwnership.BORROW,
        onRelease: Runnable? = null,
    ): QrcodeFrameSubmitResult {
        val input = pixels ?: return reject()
        if (!validateByteArray(input, format, width, height, stride)) {
            return reject()
        }
        return when (ownership) {
            InputOwnership.BORROW -> acceptBorrow(onRelease) {
                detector.detectQRCodeSync(input, format, width, height, stride)
            }
            InputOwnership.COPY -> acceptCopy(
                snapshot = { packByteArray(input, format, width, height, stride) },
                decodeSnapshot = { packed -> detector.detectQRCodeSync(packed, format, width, height, 0) },
                onRelease = onRelease,
            )
        }
    }

    /**
     * Submits a raw pixel [ByteArray] region frame.
     *
     * [region] uses top-left full-image pixel coordinates and must lie completely inside the
     * described image; invalid regions are rejected with
     * [QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT] before any snapshot or gate. A null
     * [region] is equivalent to the full-image overload. See the class documentation for the
     * `onRelease` contract.
     */
    @JvmOverloads
    fun submit(
        pixels: ByteArray?,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
        region: QrcodeRegion?,
        ownership: InputOwnership = InputOwnership.BORROW,
        onRelease: Runnable? = null,
    ): QrcodeFrameSubmitResult {
        val input = pixels ?: return reject()
        if (!validateByteArray(input, format, width, height, stride)) return reject()
        if (region != null && !region.fits(width, height)) return reject()
        return when (ownership) {
            InputOwnership.BORROW -> acceptBorrow(
                onRelease = onRelease,
                decode = {
                    detector.detectQRCodeSync(input, format, width, height, stride, region)
                },
                region = region,
            )
            InputOwnership.COPY -> acceptCopy(
                snapshot = {
                    if (region == null) {
                        packByteArray(input, format, width, height, stride)
                    } else {
                        detector.snapshotPixelArray(input, format, width, height, stride, region)
                    }
                },
                decodeSnapshot = { packed ->
                    decodePackedSnapshot(packed, format, width, height, region)
                },
                onRelease = onRelease,
                region = region,
                originX = region?.x ?: 0,
                originY = region?.y ?: 0,
            )
        }
    }

    /** Returns an immutable snapshot of the current counters. */
    fun getStats(): QrcodeFrameProcessorStats = synchronized(lock) {
        QrcodeFrameProcessorStats(
            submittedFrames = submittedFrames,
            acceptedFrames = acceptedFrames,
            processedFrames = processedFrames,
            droppedFrames = droppedFrames,
            replacedFrames = replacedFrames,
            failedFrames = failedFrames,
            lastProcessingDurationNanos = lastProcessingDurationNanos,
        )
    }

    /** True once [close] has run. The borrowed detector may still be open. */
    fun isClosed(): Boolean = synchronized(lock) { closed }

    /**
     * Stops accepting frames without blocking on an in-flight decode, releases any queued frame,
     * and suppresses callbacks not yet delivered. Idempotent. The borrowed detector is never closed.
     */
    override fun close() {
        val droppedPending = synchronized(lock) {
            if (closed) return
            closed = true
            val pending = pendingFrame
            pendingFrame = null
            pending
        }
        droppedPending?.releaseOnce()
    }

    private fun reject(): QrcodeFrameSubmitResult {
        synchronized(lock) { submittedFrames++ }
        return QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT
    }

    /**
     * Gate evaluated under [lock]. Returns a terminal dropped result (updating counters) or `null`
     * when the frame may proceed. Order: closed, throttle, preparing, busy.
     */
    private fun gateLocked(now: Long): QrcodeFrameSubmitResult? {
        if (closed || detector.isClosed) {
            droppedFrames++
            return QrcodeFrameSubmitResult.DROPPED_CLOSED
        }
        if (minIntervalNanos > 0 && hasAccepted && now - lastAcceptedNanos < minIntervalNanos) {
            droppedFrames++
            return QrcodeFrameSubmitResult.DROPPED_THROTTLED
        }
        // A snapshot is being prepared outside the lock; never start a second one.
        if (preparing) {
            droppedFrames++
            return QrcodeFrameSubmitResult.DROPPED_BUSY
        }
        if (busy && strategy == QrcodeFrameBackpressureStrategy.DROP_IF_BUSY) {
            droppedFrames++
            return QrcodeFrameSubmitResult.DROPPED_BUSY
        }
        return null
    }

    private fun acceptBorrow(
        onRelease: Runnable?,
        region: QrcodeRegion? = null,
        decode: () -> QrcodeResults,
    ): QrcodeFrameSubmitResult {
        val now = nanoClock()
        val frame = Frame(decode, onRelease, region)
        var startWorker = false
        var replaced: Frame? = null
        synchronized(lock) {
            submittedFrames++
            val gate = gateLocked(now)
            if (gate != null) return gate
            acceptedFrames++
            lastAcceptedNanos = now
            hasAccepted = true
            if (!busy) {
                busy = true
                currentFrame = frame
                startWorker = true
            } else {
                replaced = pendingFrame
                pendingFrame = frame
                if (replaced != null) replacedFrames++
            }
        }
        replaced?.releaseOnce()
        if (startWorker) dispatchWorker()
        return QrcodeFrameSubmitResult.ACCEPTED
    }

    private fun acceptCopy(
        snapshot: () -> ByteArray?,
        decodeSnapshot: (ByteArray) -> QrcodeResults,
        onRelease: Runnable?,
        region: QrcodeRegion? = null,
        originX: Int = 0,
        originY: Int = 0,
    ): QrcodeFrameSubmitResult {
        synchronized(lock) {
            submittedFrames++
            val gate = gateLocked(nanoClock())
            if (gate != null) return gate
            preparing = true
        }
        val packed = try {
            snapshot()
        } catch (t: Throwable) {
            synchronized(lock) { preparing = false }
            throw t
        }
        if (packed == null) {
            // Defensive: validation already rejected invalid layouts before reserving preparation.
            synchronized(lock) { preparing = false }
            return QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT
        }
        val frame = Frame({ decodeSnapshot(packed) }, onRelease, region, originX, originY)
        var startWorker = false
        var replaced: Frame? = null
        val accepted = synchronized(lock) {
            preparing = false
            if (closed || detector.isClosed) {
                droppedFrames++
                false
            } else {
                acceptedFrames++
                lastAcceptedNanos = nanoClock()
                hasAccepted = true
                if (!busy) {
                    busy = true
                    currentFrame = frame
                    startWorker = true
                } else {
                    replaced = pendingFrame
                    pendingFrame = frame
                    if (replaced != null) replacedFrames++
                }
                true
            }
        }
        if (!accepted) return QrcodeFrameSubmitResult.DROPPED_CLOSED
        // COPY snapshots live entirely in memory, so the caller's source is free immediately.
        frame.releaseOnce()
        replaced?.releaseOnce()
        if (startWorker) dispatchWorker()
        return QrcodeFrameSubmitResult.ACCEPTED
    }

    private fun dispatchWorker() {
        workerExecutor.execute { drainLoop() }
    }

    private fun drainLoop() {
        while (true) {
            val frame = synchronized(lock) {
                val next = currentFrame
                currentFrame = null
                next
            } ?: return
            val start = nanoClock()
            val results = frame.decode()
            val elapsed = nanoClock() - start
            var deliver = false
            val hasMore = synchronized(lock) {
                processedFrames++
                lastProcessingDurationNanos = elapsed
                if (results.errorCode != QrcodeErrorCode.OK) failedFrames++
                deliver = !closed
                val next = pendingFrame
                pendingFrame = null
                currentFrame = next
                if (next == null) {
                    busy = false
                    false
                } else {
                    true
                }
            }
            frame.releaseOnce()
            if (deliver) dispatchCallback(results)
            if (!hasMore) return
        }
    }

    private fun dispatchCallback(results: QrcodeResults) {
        val executor = callbackExecutor
        if (executor == null) {
            deliverCallback(results)
            return
        }
        try {
            executor.execute { deliverCallback(results) }
        } catch (ignored: Exception) {
            // A rejecting/unstable callback executor must not kill the worker; the result is dropped.
        }
    }

    private fun deliverCallback(results: QrcodeResults) {
        // Suppress results posted before close but executed afterwards.
        if (isClosed()) return
        try {
            callback.onResult(results)
        } catch (ignored: Exception) {
            // A throwing callback must not stop subsequent frames from being processed.
            // Errors (e.g. OutOfMemoryError) are intentionally not swallowed.
        }
    }

    private fun decodePackedSnapshot(
        packed: ByteArray,
        format: PixelFormat,
        width: Int,
        height: Int,
        region: QrcodeRegion?,
    ): QrcodeResults = if (region == null) {
        detector.detectQRCodeSync(packed, format, width, height, 0)
    } else {
        detector.detectPackedSnapshotSync(
            packed, format, region.width, region.height, region.x, region.y
        )
    }

    private fun validateByteArray(
        pixels: ByteArray,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
    ): Boolean {
        if (detector.validatePixelArrayLayout(pixels, format, width, height, stride) != null) {
            return false
        }
        // Packed full-frame snapshots are backed by a single ByteArray; keep them addressable.
        return width.toLong() * format.bytesPerPixel * height <= Int.MAX_VALUE
    }

    private fun packByteArray(
        pixels: ByteArray,
        format: PixelFormat,
        width: Int,
        height: Int,
        stride: Int,
    ): ByteArray {
        val rowBytes = (width.toLong() * format.bytesPerPixel).toInt()
        val rowStep = if (stride == 0) rowBytes else stride
        val size = rowBytes * height
        if (rowStep == rowBytes) return pixels.copyOf(size)
        val packed = ByteArray(size)
        for (y in 0 until height) {
            System.arraycopy(pixels, y * rowStep, packed, y * rowBytes, rowBytes)
        }
        return packed
    }
}
