package xyz.zhuzeitou.qrcode;

import java.nio.ByteBuffer;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

import xyz.zhuzeitou.qrcode.QrcodeDetector.InputOwnership;
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat;
import xyz.zhuzeitou.qrcode.QrcodeDetector.QrcodeCallback;

/**
 * Single-worker frame pipeline around a borrowed {@link QrcodeDetector} for real-time camera
 * input.
 * <p>
 * A processor decodes at most one frame at a time and offers explicit backpressure
 * ({@link QrcodeFrameBackpressureStrategy}), monotonic {@code maxFps} throttling, and an explicit
 * frame lifecycle. It is designed for CameraX {@code ImageProxy} ({@code plane.buffer} plus
 * {@code imageProxy::close}) and Camera2 {@code Image} buffers without depending on CameraX, Media,
 * or any other Android camera API.
 * <p>
 * <b>Ownership.</b> The processor only borrows the {@link QrcodeDetector}; {@link #close()} never
 * closes it. Closing the detector while frames are in flight makes subsequent submissions return
 * {@link QrcodeFrameSubmitResult#DROPPED_CLOSED} and in-flight decodes report
 * {@link QrcodeResults.QrcodeErrorCode#ERROR_INVALID_HANDLE} results (suppressed once the processor
 * itself is closed).
 * <p>
 * <b>Frame release contract ({@code onRelease}).</b> When {@link #submit} returns
 * {@link QrcodeFrameSubmitResult#ACCEPTED}, {@code onRelease} runs <em>exactly once</em>:
 * <ul>
 *   <li>{@link InputOwnership#COPY}: synchronously after the snapshot is copied, before
 *       {@link #submit} returns. The caller may reuse the camera buffer immediately.</li>
 *   <li>{@link InputOwnership#BORROW}: after the decode completes, when a newer frame replaces it
 *       under {@link QrcodeFrameBackpressureStrategy#KEEP_LATEST}, when the executor rejects the
 *       worker, or when {@link #close()} detaches it while pending.</li>
 * </ul>
 * For every non-{@link QrcodeFrameSubmitResult#ACCEPTED} result the processor does <b>not</b> take
 * ownership and never invokes {@code onRelease}; the caller keeps its buffer.
 * <p>
 * <b>Threading.</b> All state transitions happen under one internal monitor, but pixel copies,
 * native decodes, {@code onRelease} callbacks, and {@link QrcodeCallback} deliveries always run
 * outside that monitor. Callbacks are delivered on the configured executor or, when none is
 * configured, on the decoding worker thread. A callback queued before {@link #close()} is
 * suppressed if it has not started by the time the processor observes the close. User callback
 * exceptions are caught so the drain loop keeps running.
 */
public final class QrcodeFrameProcessor implements AutoCloseable {
    private final Object lock = new Object();
    private final QrcodeDetector detector;
    private final QrcodeCallback callback;
    private final QrcodeFrameBackpressureStrategy strategy;
    private final long minIntervalNanos;
    private final Executor callbackExecutor;
    private final Executor workerExecutor;
    private final LongSupplier nanoClock;

    private boolean closed;
    private boolean busy;
    private boolean hasAccepted;
    private long lastAcceptedNanos;
    private Frame pendingFrame;

    private long submittedFrames;
    private long acceptedFrames;
    private long processedFrames;
    private long droppedFrames;
    private long replacedFrames;
    private long failedFrames;
    private long lastProcessingDurationNanos;

    /**
     * Creates a processor with default options ({@link QrcodeFrameBackpressureStrategy#DROP_IF_BUSY},
     * unlimited FPS, callbacks on the decoding worker thread).
     *
     * @param detector The detector to borrow; must not be {@code null}.
     * @param callback The callback to receive results; must not be {@code null}.
     * @throws IllegalArgumentException if {@code detector} or {@code callback} is {@code null}.
     */
    public QrcodeFrameProcessor(QrcodeDetector detector, QrcodeCallback callback) {
        this(detector, new QrcodeFrameProcessorOptions(), callback);
    }

    /**
     * Creates a processor.
     *
     * @param detector The detector to borrow; must not be {@code null}.
     * @param options  The pipeline options; must not be {@code null}.
     * @param callback The callback to receive results; must not be {@code null}.
     * @throws IllegalArgumentException if any argument is {@code null}.
     */
    public QrcodeFrameProcessor(
            QrcodeDetector detector,
            QrcodeFrameProcessorOptions options,
            QrcodeCallback callback
    ) {
        this(detector, options, callback, detector == null ? null : detector.executor(), System::nanoTime);
    }

    /**
     * Test seam: allows deterministic worker dispatch and a fake monotonic clock.
     */
    QrcodeFrameProcessor(
            QrcodeDetector detector,
            QrcodeFrameProcessorOptions options,
            QrcodeCallback callback,
            Executor workerExecutor,
            LongSupplier nanoClock
    ) {
        if (detector == null) {
            throw new IllegalArgumentException("detector must not be null");
        }
        if (options == null) {
            throw new IllegalArgumentException("options must not be null");
        }
        if (callback == null) {
            throw new IllegalArgumentException("callback must not be null");
        }
        if (workerExecutor == null) {
            throw new IllegalArgumentException("workerExecutor must not be null");
        }
        if (nanoClock == null) {
            throw new IllegalArgumentException("nanoClock must not be null");
        }
        this.detector = detector;
        this.callback = callback;
        this.strategy = options.getBackpressureStrategy();
        this.callbackExecutor = options.getCallbackExecutor();
        this.workerExecutor = workerExecutor;
        this.nanoClock = nanoClock;
        double maxFps = options.getMaxFps();
        this.minIntervalNanos = maxFps > 0.0 ? (long) (1_000_000_000.0 / maxFps) : 0L;
    }

    /**
     * Submits a direct {@link ByteBuffer} frame using {@link InputOwnership#BORROW}, no row stride,
     * and no release callback.
     *
     * @see #submit(ByteBuffer, PixelFormat, int, int, int, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(ByteBuffer pixels, PixelFormat format, int width, int height) {
        return submit(pixels, format, width, height, 0, InputOwnership.BORROW, null);
    }

    /**
     * Submits a direct {@link ByteBuffer} frame using {@link InputOwnership#BORROW} and no release
     * callback.
     *
     * @see #submit(ByteBuffer, PixelFormat, int, int, int, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride
    ) {
        return submit(pixels, format, width, height, stride, InputOwnership.BORROW, null);
    }

    /**
     * Submits a direct {@link ByteBuffer} frame without a release callback.
     *
     * @see #submit(ByteBuffer, PixelFormat, int, int, int, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            InputOwnership ownership
    ) {
        return submit(pixels, format, width, height, stride, ownership, null);
    }

    /**
     * Submits a direct {@link ByteBuffer} frame such as a CameraX Y-plane buffer.
     * <p>
     * The buffer's {@code position()} and {@code limit()} are snapshotted at submission and never
     * modified. {@link InputOwnership#BORROW} decodes the pixels in place, so their content must
     * stay unchanged until {@code onRelease} runs; {@link InputOwnership#COPY} snapshots the active
     * rows (stripping stride padding) synchronously, so the buffer may be reused immediately.
     *
     * @param pixels    The direct pixel buffer; heap buffers are rejected.
     * @param format    The pixel format.
     * @param width     The image width in pixels.
     * @param height    The image height in pixels.
     * @param stride    Bytes between row starts, or 0 for tightly packed rows.
     * @param ownership Buffer ownership policy.
     * @param onRelease Optional callback invoked exactly once when the processor releases the frame
     *                  (see the class-level release contract); {@code null} is allowed.
     * @return the submission result; only {@link QrcodeFrameSubmitResult#ACCEPTED} transfers
     *         release ownership to the processor.
     */
    public QrcodeFrameSubmitResult submit(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            InputOwnership ownership,
            Runnable onRelease
    ) {
        return submit(pixels, format, width, height, stride, null, ownership, onRelease);
    }

    /**
     * Submits a direct {@link ByteBuffer} frame within a region of interest using
     * {@link InputOwnership#BORROW} and no release callback.
     *
     * @see #submit(ByteBuffer, PixelFormat, int, int, int, QrcodeRegion, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region
    ) {
        return submit(pixels, format, width, height, stride, region, InputOwnership.BORROW, null);
    }

    /**
     * Submits a direct {@link ByteBuffer} frame within a region of interest without a release
     * callback.
     *
     * @see #submit(ByteBuffer, PixelFormat, int, int, int, QrcodeRegion, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region,
            InputOwnership ownership
    ) {
        return submit(pixels, format, width, height, stride, region, ownership, null);
    }

    /**
     * Submits a direct {@link ByteBuffer} frame within a region of interest.
     * <p>
     * Passing {@code region == null} behaves identically to the full-frame overload. Invalid
     * regions are rejected with {@link QrcodeFrameSubmitResult#REJECTED_INVALID_ARGUMENT} before
     * any copy, gate, or release callback. {@link InputOwnership#COPY} snapshots only the ROI rows
     * into a tightly packed array synchronously, while {@link InputOwnership#BORROW} decodes the
     * full image in place with the region forwarded to native. Returned result points are in
     * full-image top-left coordinates.
     *
     * @param pixels    The direct full-image pixel buffer.
     * @param format    The pixel format.
     * @param width     The full image width in pixels.
     * @param height    The full image height in pixels.
     * @param stride    Bytes between row starts, or 0 for tightly packed rows.
     * @param region    The region of interest, or {@code null} for the full image.
     * @param ownership Buffer ownership policy.
     * @param onRelease Optional release callback; see the class-level release contract.
     * @return the submission result.
     */
    public QrcodeFrameSubmitResult submit(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region,
            InputOwnership ownership,
            Runnable onRelease
    ) {
        QrcodeDetector.DirectPixelBufferLayout layout = null;
        if (pixels != null && format != null && ownership != null) {
            layout = QrcodeDetector.validateDirectPixelBuffer(pixels, format, width, height, stride);
        }
        if (layout == null || (region != null && !region.fits(width, height))) {
            synchronized (lock) {
                submittedFrames++;
            }
            return QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT;
        }
        if (ownership == InputOwnership.COPY) {
            if (region == null) {
                return submitCopy(
                        () -> QrcodeDetector.snapshotDirectPixelBuffer(pixels, format, width, height, stride),
                        format,
                        width,
                        height,
                        0,
                        0,
                        onRelease);
            }
            return submitCopy(
                    () -> QrcodeDetector.snapshotDirectPixelBuffer(pixels, format, width, height, stride, region),
                    format,
                    region.width,
                    region.height,
                    region.x,
                    region.y,
                    onRelease);
        }
        ByteBuffer frozenView = pixels.duplicate();
        return acceptBorrowed(Frame.buffer(frozenView, format, width, height, stride, region, onRelease));
    }

    /**
     * Submits a {@code byte[]} frame using {@link InputOwnership#BORROW}, no row stride, and no
     * release callback.
     *
     * @see #submit(byte[], PixelFormat, int, int, int, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(byte[] pixels, PixelFormat format, int width, int height) {
        return submit(pixels, format, width, height, 0, InputOwnership.BORROW, null);
    }

    /**
     * Submits a {@code byte[]} frame using {@link InputOwnership#BORROW} and no release callback.
     *
     * @see #submit(byte[], PixelFormat, int, int, int, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride
    ) {
        return submit(pixels, format, width, height, stride, InputOwnership.BORROW, null);
    }

    /**
     * Submits a {@code byte[]} frame without a release callback.
     *
     * @see #submit(byte[], PixelFormat, int, int, int, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            InputOwnership ownership
    ) {
        return submit(pixels, format, width, height, stride, ownership, null);
    }

    /**
     * Submits a {@code byte[]} frame.
     * <p>
     * {@link InputOwnership#BORROW} decodes the array in place, so its content must stay unchanged
     * until {@code onRelease} runs; {@link InputOwnership#COPY} snapshots the active rows (stripping
     * stride padding) synchronously, so the array may be reused immediately.
     *
     * @param pixels    The pixel bytes.
     * @param format    The pixel format.
     * @param width     The image width in pixels.
     * @param height    The image height in pixels.
     * @param stride    Bytes between row starts, or 0 for tightly packed rows.
     * @param ownership Buffer ownership policy.
     * @param onRelease Optional callback invoked exactly once when the processor releases the frame
     *                  (see the class-level release contract); {@code null} is allowed.
     * @return the submission result; only {@link QrcodeFrameSubmitResult#ACCEPTED} transfers
     *         release ownership to the processor.
     */
    public QrcodeFrameSubmitResult submit(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            InputOwnership ownership,
            Runnable onRelease
    ) {
        return submit(pixels, format, width, height, stride, null, ownership, onRelease);
    }

    /**
     * Submits a {@code byte[]} frame within a region of interest using
     * {@link InputOwnership#BORROW} and no release callback.
     *
     * @see #submit(byte[], PixelFormat, int, int, int, QrcodeRegion, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region
    ) {
        return submit(pixels, format, width, height, stride, region, InputOwnership.BORROW, null);
    }

    /**
     * Submits a {@code byte[]} frame within a region of interest without a release callback.
     *
     * @see #submit(byte[], PixelFormat, int, int, int, QrcodeRegion, InputOwnership, Runnable)
     */
    public QrcodeFrameSubmitResult submit(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region,
            InputOwnership ownership
    ) {
        return submit(pixels, format, width, height, stride, region, ownership, null);
    }

    /**
     * Submits a {@code byte[]} frame within a region of interest.
     * <p>
     * Passing {@code region == null} behaves identically to the full-frame overload. Invalid
     * regions are rejected with {@link QrcodeFrameSubmitResult#REJECTED_INVALID_ARGUMENT} before
     * any copy, gate, or release callback. {@link InputOwnership#COPY} snapshots only the ROI rows
     * into a tightly packed array synchronously, while {@link InputOwnership#BORROW} decodes the
     * full image in place with the region forwarded to native. Returned result points are in
     * full-image top-left coordinates.
     *
     * @param pixels    The full-image pixel bytes.
     * @param format    The pixel format.
     * @param width     The full image width in pixels.
     * @param height    The full image height in pixels.
     * @param stride    Bytes between row starts, or 0 for tightly packed rows.
     * @param region    The region of interest, or {@code null} for the full image.
     * @param ownership Buffer ownership policy.
     * @param onRelease Optional release callback; see the class-level release contract.
     * @return the submission result.
     */
    public QrcodeFrameSubmitResult submit(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region,
            InputOwnership ownership,
            Runnable onRelease
    ) {
        boolean valid = pixels != null
                && format != null
                && ownership != null
                && QrcodeDetector.computePackedPixelBytes(pixels, format, width, height, stride) >= 0
                && (region == null || region.fits(width, height));
        if (!valid) {
            synchronized (lock) {
                submittedFrames++;
            }
            return QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT;
        }
        if (ownership == InputOwnership.COPY) {
            if (region == null) {
                return submitCopy(
                        () -> QrcodeDetector.snapshotPixelArray(pixels, format, width, height, stride),
                        format,
                        width,
                        height,
                        0,
                        0,
                        onRelease);
            }
            return submitCopy(
                    () -> QrcodeDetector.snapshotPixelArray(pixels, format, width, height, stride, region),
                    format,
                    region.width,
                    region.height,
                    region.x,
                    region.y,
                    onRelease);
        }
        return acceptBorrowed(Frame.pixels(pixels, format, width, height, stride, region, onRelease));
    }

    /**
     * @return an immutable snapshot of the processor counters.
     */
    public QrcodeFrameProcessorStats getStats() {
        synchronized (lock) {
            return new QrcodeFrameProcessorStats(
                    submittedFrames,
                    acceptedFrames,
                    processedFrames,
                    droppedFrames,
                    replacedFrames,
                    failedFrames,
                    lastProcessingDurationNanos);
        }
    }

    /**
     * @return {@code true} once {@link #close()} has been called.
     */
    public boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    /**
     * Closes the processor.
     * <p>
     * Idempotent and non-blocking: never waits for an in-flight decode, immediately detaches and
     * releases any pending frame, suppresses results that have not been delivered yet, and leaves
     * the borrowed {@link QrcodeDetector} open.
     */
    @Override
    public void close() {
        Frame dropped;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            dropped = pendingFrame;
            pendingFrame = null;
        }
        if (dropped != null) {
            dropped.releaseOnce();
        }
    }

    /**
     * Runs the COPY gate under the monitor, then the snapshot outside it so camera buffers return
     * promptly.
     */
    private QrcodeFrameSubmitResult submitCopy(
            SnapshotSupplier snapshotter,
            PixelFormat format,
            int width,
            int height,
            int originX,
            int originY,
            Runnable onRelease
    ) {
        boolean reservedBusy;
        synchronized (lock) {
            submittedFrames++;
            long now = nanoClock.getAsLong();
            QrcodeFrameSubmitResult rejection = checkLocked(now);
            if (rejection != null) {
                return rejection;
            }
            reservedBusy = strategy == QrcodeFrameBackpressureStrategy.DROP_IF_BUSY;
            if (reservedBusy) {
                // Reserve the worker slot before copying so concurrent submissions see busy.
                busy = true;
            }
        }
        byte[] snapshot;
        try {
            snapshot = snapshotter.snapshot();
        } catch (RuntimeException e) {
            if (reservedBusy) {
                releaseReservation();
            }
            return QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT;
        } catch (Error e) {
            if (reservedBusy) {
                releaseReservation();
            }
            throw e;
        }
        if (snapshot == null) {
            if (reservedBusy) {
                releaseReservation();
            }
            return QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT;
        }
        return installSnapshot(snapshot, format, width, height, originX, originY, reservedBusy, onRelease);
    }

    /**
     * Installs a copied frame and finishes acceptance. Must be called outside the monitor.
     */
    private QrcodeFrameSubmitResult installSnapshot(
            byte[] snapshot,
            PixelFormat format,
            int width,
            int height,
            int originX,
            int originY,
            boolean reservedBusy,
            Runnable onRelease
    ) {
        Frame frame = Frame.copiedSnapshot(snapshot, format, width, height, originX, originY);
        Frame replaced = null;
        boolean startWorker = false;
        synchronized (lock) {
            if (closed || detector.isClosed()) {
                if (reservedBusy) {
                    busy = false;
                }
                droppedFrames++;
                return QrcodeFrameSubmitResult.DROPPED_CLOSED;
            }
            long now = nanoClock.getAsLong();
            acceptedFrames++;
            lastAcceptedNanos = now;
            hasAccepted = true;
            if (reservedBusy || !busy) {
                busy = true;
                pendingFrame = frame;
                startWorker = true;
            } else {
                replaced = pendingFrame;
                pendingFrame = frame;
                if (replaced != null) {
                    replacedFrames++;
                }
            }
        }
        if (replaced != null) {
            replaced.releaseOnce();
        }
        if (onRelease != null) {
            runRelease(onRelease);
        }
        if (startWorker) {
            dispatchWorker();
        }
        return QrcodeFrameSubmitResult.ACCEPTED;
    }

    /**
     * Accepts a borrowed frame and schedules the drain loop. Called outside the monitor after the
     * caller-side view has been frozen.
     */
    private QrcodeFrameSubmitResult acceptBorrowed(Frame frame) {
        Frame replaced = null;
        boolean startWorker = false;
        synchronized (lock) {
            submittedFrames++;
            long now = nanoClock.getAsLong();
            QrcodeFrameSubmitResult rejection = checkLocked(now);
            if (rejection != null) {
                return rejection;
            }
            acceptedFrames++;
            lastAcceptedNanos = now;
            hasAccepted = true;
            if (busy) {
                replaced = pendingFrame;
                pendingFrame = frame;
                if (replaced != null) {
                    replacedFrames++;
                }
            } else {
                busy = true;
                pendingFrame = frame;
                startWorker = true;
            }
        }
        if (replaced != null) {
            replaced.releaseOnce();
        }
        if (startWorker) {
            dispatchWorker();
        }
        return QrcodeFrameSubmitResult.ACCEPTED;
    }

    /**
     * Closed/throttle/busy gate. Must be called while holding {@link #lock}.
     *
     * @return the rejection result, or {@code null} when the frame may proceed.
     */
    private QrcodeFrameSubmitResult checkLocked(long now) {
        if (closed || detector.isClosed()) {
            droppedFrames++;
            return QrcodeFrameSubmitResult.DROPPED_CLOSED;
        }
        if (minIntervalNanos > 0 && hasAccepted && now - lastAcceptedNanos < minIntervalNanos) {
            droppedFrames++;
            return QrcodeFrameSubmitResult.DROPPED_THROTTLED;
        }
        if (busy && strategy == QrcodeFrameBackpressureStrategy.DROP_IF_BUSY) {
            droppedFrames++;
            return QrcodeFrameSubmitResult.DROPPED_BUSY;
        }
        return null;
    }

    private void releaseReservation() {
        synchronized (lock) {
            busy = false;
        }
    }

    private void dispatchWorker() {
        try {
            workerExecutor.execute(this::drainLoop);
        } catch (RuntimeException e) {
            // Executor rejected the work: never leave the processor stuck busy.
            Frame orphan;
            synchronized (lock) {
                busy = false;
                orphan = pendingFrame;
                pendingFrame = null;
            }
            if (orphan != null) {
                orphan.releaseOnce();
            }
        }
    }

    /**
     * Single drain loop per busy period; items are popped under the monitor and decoded outside it.
     */
    private void drainLoop() {
        while (true) {
            Frame current;
            synchronized (lock) {
                current = pendingFrame;
                if (current == null) {
                    busy = false;
                    return;
                }
                pendingFrame = null;
            }

            long start = nanoClock.getAsLong();
            QrcodeResults results;
            try {
                if (current.pixelBytes != null) {
                    if (current.region != null) {
                        results = detector.detectQRCodeSync(current.pixelBytes, current.format,
                                current.width, current.height, current.stride, current.region);
                    } else if (current.originX != 0 || current.originY != 0) {
                        results = detector.detectPackedSnapshotSync(current.pixelBytes, current.format,
                                current.width, current.height, current.originX, current.originY);
                    } else {
                        results = detector.detectQRCodeSync(current.pixelBytes, current.format,
                                current.width, current.height, current.stride);
                    }
                } else if (current.region != null) {
                    results = detector.detectQRCodeSync(current.pixelBuffer, current.format,
                            current.width, current.height, current.stride, current.region);
                } else {
                    results = detector.detectQRCodeSync(current.pixelBuffer, current.format,
                            current.width, current.height, current.stride);
                }
            } catch (RuntimeException e) {
                results = QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL);
            } finally {
                // Free camera buffer pools before delivering the result.
                current.releaseOnce();
            }
            long elapsed = nanoClock.getAsLong() - start;
            if (elapsed < 0L) {
                elapsed = 0L;
            }

            boolean hasNext;
            boolean deliver;
            synchronized (lock) {
                processedFrames++;
                lastProcessingDurationNanos = elapsed;
                if (results.errorCode != QrcodeResults.QrcodeErrorCode.OK) {
                    failedFrames++;
                }
                deliver = !closed;
                // Leave the next frame in the slot until the loop claims it. A newer
                // submission or close can still replace or release it during delivery.
                hasNext = pendingFrame != null;
                if (!hasNext) {
                    busy = false;
                }
            }
            if (deliver) {
                deliverResult(results);
            }
            if (!hasNext) {
                return;
            }
        }
    }

    private void deliverResult(final QrcodeResults results) {
        Runnable delivery = () -> {
            synchronized (lock) {
                if (closed) {
                    return;
                }
            }
            try {
                callback.onResult(results);
            } catch (RuntimeException ignored) {
                // User callback failures must not terminate the drain loop.
            }
        };
        Executor executor = callbackExecutor;
        if (executor == null) {
            delivery.run();
            return;
        }
        try {
            executor.execute(delivery);
        } catch (RuntimeException ignored) {
            // A rejecting callback executor drops the delivery instead of failing the worker.
        }
    }

    private static void runRelease(Runnable onRelease) {
        try {
            onRelease.run();
        } catch (RuntimeException ignored) {
            // Release failures must not corrupt processor state.
        }
    }

    private interface SnapshotSupplier {
        byte[] snapshot();
    }

    /**
     * One in-flight or pending frame. The release callback is guarded so it runs exactly once even
     * if a close races with a replacement.
     */
    private static final class Frame {
        final byte[] pixelBytes;
        final ByteBuffer pixelBuffer;
        final PixelFormat format;
        final int width;
        final int height;
        final int stride;
        final QrcodeRegion region;
        final int originX;
        final int originY;
        private final Runnable onRelease;
        private boolean released;

        private Frame(
                byte[] pixelBytes,
                ByteBuffer pixelBuffer,
                PixelFormat format,
                int width,
                int height,
                int stride,
                QrcodeRegion region,
                int originX,
                int originY,
                Runnable onRelease
        ) {
            this.pixelBytes = pixelBytes;
            this.pixelBuffer = pixelBuffer;
            this.format = format;
            this.width = width;
            this.height = height;
            this.stride = stride;
            this.region = region;
            this.originX = originX;
            this.originY = originY;
            this.onRelease = onRelease;
        }

        static Frame pixels(
                byte[] pixelBytes,
                PixelFormat format,
                int width,
                int height,
                int stride,
                QrcodeRegion region,
                Runnable onRelease
        ) {
            return new Frame(pixelBytes, null, format, width, height, stride, region, 0, 0, onRelease);
        }

        static Frame copiedSnapshot(
                byte[] snapshot,
                PixelFormat format,
                int width,
                int height,
                int originX,
                int originY
        ) {
            return new Frame(snapshot, null, format, width, height, 0, null, originX, originY, null);
        }

        static Frame buffer(
                ByteBuffer pixelBuffer,
                PixelFormat format,
                int width,
                int height,
                int stride,
                QrcodeRegion region,
                Runnable onRelease
        ) {
            return new Frame(null, pixelBuffer, format, width, height, stride, region, 0, 0, onRelease);
        }

        void releaseOnce() {
            Runnable release;
            synchronized (this) {
                if (released) {
                    return;
                }
                released = true;
                release = onRelease;
            }
            if (release != null) {
                runRelease(release);
            }
        }
    }
}
