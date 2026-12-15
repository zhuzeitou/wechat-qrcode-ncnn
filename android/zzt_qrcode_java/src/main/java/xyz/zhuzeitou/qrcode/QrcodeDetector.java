package xyz.zhuzeitou.qrcode;

import android.graphics.Bitmap;
import android.os.Build;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * QR Code Detector.
 * <p>
 * This class provides methods to detect and decode QR codes from image files or raw pixel data.
 * It wraps the native C++ implementation.
 * <p>
 * Implements {@link AutoCloseable} to ensure the native detector is released. {@link #close()} is
 * idempotent and non-blocking: it atomically clears the handle and releases the native detector at
 * most once without waiting for queued or in-flight work.
 */
public class QrcodeDetector implements AutoCloseable {
    /**
     * Pixel format definition.
     */
    public enum PixelFormat {
        /**
         * Single channel Gray
         */
        GRAY(0, 1),
        /**
         * 3 channels RGB
         */
        RGB(1, 3),
        /**
         * 3 channels BGR
         */
        BGR(2, 3),
        /**
         * 4 channels RGBA
         */
        RGBA(3, 4),
        /**
         * 4 channels BGRA
         */
        BGRA(4, 4),
        /**
         * 4 channels ARGB
         */
        ARGB(5, 4),
        /**
         * 4 channels ABGR
         */
        ABGR(6, 4);

        private final int nativeValue;
        private final int bytesPerPixel;

        PixelFormat(int nativeValue, int bytesPerPixel) {
            this.nativeValue = nativeValue;
            this.bytesPerPixel = bytesPerPixel;
        }

        int nativeValue() {
            return nativeValue;
        }

        int bytesPerPixel() {
            return bytesPerPixel;
        }
    }

    /**
     * Buffer ownership policy for asynchronous byte-array detection methods.
     */
    public enum InputOwnership {
        /**
         * Borrow the caller-provided buffer without copying. The caller must keep the array
         * unmodified until the asynchronous callback completes.
         */
        BORROW,
        /**
         * Snapshot the input buffer synchronously on the calling thread before scheduling
         * background decoding. Raw pixel buffers with stride padding are compacted to tightly
         * packed rows. Callers may reuse or mutate the original array immediately after submission.
         */
        COPY
    }

    /**
     * Callback interface for asynchronous detection.
     */
    public interface QrcodeCallback {
        /**
         * Called when detection is complete.
         *
         * @param results The detection results.
         */
        void onResult(QrcodeResults results);
    }

    private interface NativeDecodeCall {
        long execute(long handle);
    }

    private interface AsyncDecodeTask {
        QrcodeResults run();
    }

    private static final int DETECTOR_LOG_FLAG_NONE = 0;
    private static final int DETECTOR_LOG_FLAG_PROPAGATE_TO_RUNTIME = 1;

    private static final AtomicInteger workerId = new AtomicInteger(1);
    private static final ExecutorService threadPool = Executors.newFixedThreadPool(
            Math.max(1, Runtime.getRuntime().availableProcessors() - 1),
            runnable -> {
                Thread thread = new Thread(runnable, "zzt-qrcode-worker-" + workerId.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            }
    );

    private final NativeBridge bridge;
    private final Executor executor;
    private final ManagedLogRoute logRoute;
    private final AtomicLong nativeDetector;

    /**
     * Creates a new QrcodeDetector instance.
     * <p>
     * Initializes the native detector.
     *
     * @throws QrcodeInitializationException if native detector initialization fails.
     */
    public QrcodeDetector() {
        this(NativeBridge.DEFAULT, threadPool, null);
    }

    /**
     * Creates a new QrcodeDetector instance with the specified logging options.
     *
     * @param options Optional logging options; {@code null} uses the runtime logger.
     * @throws QrcodeInitializationException if native detector initialization fails or the
     *                                       configured logger is already closed.
     */
    public QrcodeDetector(QrcodeDetectorOptions options) {
        this(NativeBridge.DEFAULT, threadPool, options);
    }

    QrcodeDetector(NativeBridge bridge) {
        this(bridge, threadPool, null);
    }

    QrcodeDetector(NativeBridge bridge, Executor executor) {
        this(bridge, executor, null);
    }

    QrcodeDetector(NativeBridge bridge, Executor executor, QrcodeDetectorOptions options) {
        this.bridge = bridge;
        this.executor = executor;
        QrcodeLogger logger = options != null ? options.getLogger() : null;
        boolean propagateToRuntime = options != null && options.isPropagateToRuntime();
        this.logRoute = new ManagedLogRoute(logger, propagateToRuntime);

        long handle = 0L;
        int error;
        if (logger == null && !propagateToRuntime) {
            handle = bridge.createDetector();
            error = bridge.getLastError();
        } else {
            int logFlags = propagateToRuntime
                    ? DETECTOR_LOG_FLAG_PROPAGATE_TO_RUNTIME
                    : DETECTOR_LOG_FLAG_NONE;
            if (logger != null) {
                long loggerHandle = logger.tryBorrowNativeHandle();
                if (loggerHandle == 0L) {
                    QrcodeResults.QrcodeErrorCode errorCode = QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE;
                    logRoute.log(bridge, LogLevel.ERROR, errorCode, "QrcodeDetector.init",
                            "QrcodeDetector: failed to initialize native detector (" + errorCode + ")");
                    throw new QrcodeInitializationException(errorCode);
                }
                try {
                    handle = bridge.createDetectorWithOptions(loggerHandle, logFlags);
                    error = bridge.getLastError();
                } finally {
                    logger.endBorrowNativeHandle();
                }
            } else {
                handle = bridge.createDetectorWithOptions(0L, logFlags);
                error = bridge.getLastError();
            }
        }

        if (handle == 0L || error != QrcodeResults.QrcodeErrorCode.OK.getValue()) {
            if (handle != 0L) {
                bridge.releaseDetector(handle);
            }
            QrcodeResults.QrcodeErrorCode errorCode = error != QrcodeResults.QrcodeErrorCode.OK.getValue()
                    ? QrcodeResults.QrcodeErrorCode.fromValue(error)
                    : QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL;
            logRoute.log(bridge, LogLevel.ERROR, errorCode, "QrcodeDetector.init",
                    "QrcodeDetector: failed to initialize native detector (" + errorCode + ")");
            throw new QrcodeInitializationException(errorCode);
        }
        this.nativeDetector = new AtomicLong(handle);
    }

    /**
     * Releases the native detector resources.
     * <p>
     * Idempotent and non-blocking: atomically clears the handle and releases the underlying native
     * detector at most once without blocking on queued or in-flight work. Subsequent or queued
     * decode operations that observe a closed handle return
     * {@link QrcodeResults.QrcodeErrorCode#ERROR_INVALID_HANDLE}.
     */
    @Override
    public void close() {
        long handle = nativeDetector.getAndSet(0L);
        if (handle != 0L) {
            bridge.releaseDetector(handle);
        }
    }

    /**
     * Package-internal access to the detector's shared work executor, reused by
     * {@link QrcodeFrameProcessor} for drain-loop dispatch.
     */
    Executor executor() {
        return executor;
    }

    private void executeAsync(QrcodeCallback callback, AsyncDecodeTask task) {
        executor.execute(() -> {
            QrcodeResults results = task.run();
            if (callback != null) {
                callback.onResult(results);
            }
        });
    }

    private void dispatchError(QrcodeCallback callback, QrcodeResults.QrcodeErrorCode errorCode) {
        QrcodeResults errorResult = QrcodeResults.fromError(errorCode);
        executeAsync(callback, () -> errorResult);
    }

    /**
     * Resolves the tightly packed byte count for a strided pixel array, or {@code -1} when the
     * array, format, dimensions, or stride are invalid. Package-internal so the frame processor can
     * validate frames without allocating.
     */
    static int computePackedPixelBytes(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride
    ) {
        if (pixels == null || pixels.length == 0 || format == null || width <= 0 || height <= 0 || stride < 0) {
            return -1;
        }
        long minRowBytes = (long) width * format.bytesPerPixel();
        if (minRowBytes > pixels.length) {
            return -1;
        }
        if (stride > 0 && (long) stride < minRowBytes) {
            return -1;
        }
        long effectiveStride = stride == 0 ? minRowBytes : (long) stride;
        long requiredBytes = effectiveStride * (long) (height - 1) + minRowBytes;
        if (pixels.length < requiredBytes) {
            return -1;
        }
        return (int) (minRowBytes * (long) height);
    }

    /**
     * Immutable layout of a direct {@link ByteBuffer} pixel view, resolved at submission time
     * without reading or mutating the caller's position/limit beyond the initial snapshot.
     * <p>
     * Package-internal so the frame processor can reuse the exact same validation and
     * offset/length derivation as {@link QrcodeDetector}.
     */
    static final class DirectPixelBufferLayout {
        final int offset;
        final int length;
        final int rowBytes;
        final int effectiveStride;

        DirectPixelBufferLayout(int offset, int length, int rowBytes, int effectiveStride) {
            this.offset = offset;
            this.length = length;
            this.rowBytes = rowBytes;
            this.effectiveStride = effectiveStride;
        }
    }

    /**
     * Validates a direct {@link ByteBuffer} pixel view and resolves its native offset/length.
     * <p>
     * Heap buffers are rejected so that no hidden copy is performed. The caller's
     * {@code position()} and {@code limit()} are never modified.
     *
     * @return the resolved layout, or {@code null} when the buffer/format/dimensions/stride are
     *         invalid or the buffer does not expose enough readable bytes.
     */
    static DirectPixelBufferLayout validateDirectPixelBuffer(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride
    ) {
        if (pixels == null || !pixels.isDirect() || format == null || width <= 0 || height <= 0 || stride < 0) {
            return null;
        }
        long minRowBytes = (long) width * format.bytesPerPixel();
        if (minRowBytes > Integer.MAX_VALUE) {
            return null;
        }
        if (stride > 0 && (long) stride < minRowBytes) {
            return null;
        }
        long effectiveStride = stride == 0 ? minRowBytes : (long) stride;
        long requiredBytes = effectiveStride * (long) (height - 1) + minRowBytes;
        if (requiredBytes > Integer.MAX_VALUE) {
            return null;
        }
        int remaining = pixels.remaining();
        if (remaining <= 0 || remaining < requiredBytes) {
            return null;
        }
        return new DirectPixelBufferLayout(pixels.position(), remaining, (int) minRowBytes, (int) effectiveStride);
    }

    /**
     * Copies a pixel array into a tightly packed byte array, stripping stride padding. Returns
     * {@code null} when the array/format/dimensions/stride are invalid.
     * <p>
     * Package-internal so the frame processor can snapshot {@code InputOwnership.COPY} frames
     * identically to {@link QrcodeDetector}.
     */
    static byte[] snapshotPixelArray(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride
    ) {
        int packedBytes = computePackedPixelBytes(pixels, format, width, height, stride);
        if (packedBytes < 0) {
            return null;
        }
        return packPixelRows(pixels, height, stride, packedBytes);
    }

    /**
     * Copies only the region of interest from a full-image pixel array into a tightly packed ROI
     * byte array. Returns {@code null} when the full layout or region is invalid.
     */
    static byte[] snapshotPixelArray(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region
    ) {
        if (region == null) {
            return snapshotPixelArray(pixels, format, width, height, stride);
        }
        if (computePackedPixelBytes(pixels, format, width, height, stride) < 0
                || !region.fits(width, height)) {
            return null;
        }
        return copyPixelArrayRegion(pixels, format, width, height, stride, region);
    }

    private static byte[] copyPixelArrayRegion(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region
    ) {
        int bytesPerPixel = format.bytesPerPixel();
        int rowBytes = region.width * bytesPerPixel;
        int effectiveStride = stride == 0 ? width * bytesPerPixel : stride;
        int sourceColumnOffset = region.x * bytesPerPixel;
        byte[] snapshot = new byte[rowBytes * region.height];
        for (int row = 0; row < region.height; row++) {
            System.arraycopy(
                    pixels,
                    (region.y + row) * effectiveStride + sourceColumnOffset,
                    snapshot,
                    row * rowBytes,
                    rowBytes
            );
        }
        return snapshot;
    }

    private static byte[] packPixelRows(byte[] pixels, int height, int stride, int packedBytes) {
        byte[] compacted = new byte[packedBytes];
        int rowBytes = packedBytes / height;
        if (stride == 0 || stride == rowBytes) {
            System.arraycopy(pixels, 0, compacted, 0, packedBytes);
        } else {
            for (int row = 0; row < height; row++) {
                System.arraycopy(pixels, row * stride, compacted, row * rowBytes, rowBytes);
            }
        }
        return compacted;
    }

    /**
     * Copies the active rows of a direct {@link ByteBuffer} pixel view into a tightly packed byte
     * array, stripping stride padding. Returns {@code null} when the view is invalid.
     * <p>
     * Package-internal so the frame processor can snapshot {@code InputOwnership.COPY} frames
     * identically to {@link QrcodeDetector}.
     */
    static byte[] snapshotDirectPixelBuffer(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride
    ) {
        DirectPixelBufferLayout layout = validateDirectPixelBuffer(pixels, format, width, height, stride);
        if (layout == null) {
            return null;
        }
        byte[] snapshot = new byte[layout.rowBytes * height];
        ByteBuffer view = pixels.duplicate();
        if (layout.effectiveStride == layout.rowBytes) {
            view.position(layout.offset);
            view.get(snapshot);
        } else {
            for (int row = 0; row < height; row++) {
                view.position(layout.offset + row * layout.effectiveStride);
                view.get(snapshot, row * layout.rowBytes, layout.rowBytes);
            }
        }
        return snapshot;
    }

    /**
     * Copies only the region of interest from a full-image direct {@link ByteBuffer} pixel view
     * into a tightly packed ROI byte array without modifying the caller's position or limit.
     * Returns {@code null} when the full layout or region is invalid.
     */
    static byte[] snapshotDirectPixelBuffer(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region
    ) {
        if (region == null) {
            return snapshotDirectPixelBuffer(pixels, format, width, height, stride);
        }
        DirectPixelBufferLayout layout = validateDirectPixelBuffer(pixels, format, width, height, stride);
        if (layout == null || !region.fits(width, height)) {
            return null;
        }
        return copyDirectPixelBufferRegion(pixels, format, width, height, region, layout);
    }

    private static byte[] copyDirectPixelBufferRegion(
            ByteBuffer pixels,
            PixelFormat format,
            int width,
            int height,
            QrcodeRegion region,
            DirectPixelBufferLayout layout
    ) {
        int bytesPerPixel = format.bytesPerPixel();
        int rowBytes = region.width * bytesPerPixel;
        int sourceColumnOffset = region.x * bytesPerPixel;
        byte[] snapshot = new byte[rowBytes * region.height];
        ByteBuffer view = pixels.duplicate();
        for (int row = 0; row < region.height; row++) {
            view.position(layout.offset + (region.y + row) * layout.effectiveStride + sourceColumnOffset);
            view.get(snapshot, row * rowBytes, rowBytes);
        }
        return snapshot;
    }

    /**
     * Package-internal closed-state check shared with the frame processor.
     */
    boolean isClosed() {
        return nativeDetector.get() == 0L;
    }

    /**
     * Routing decision for {@link #detectQRCodeSync(Bitmap)}. Extracted so the CPU-visible vs
     * native-lock choice is unit-testable without constructing an Android {@link Bitmap}.
     */
    enum BitmapDecodeMode {
        NATIVE_BITMAP,
        PIXEL_COPY,
        INT_ARGB
    }

    static BitmapDecodeMode selectBitmapDecodeMode(Bitmap.Config config, boolean nativeBitmapSupported) {
        if (config == Bitmap.Config.ALPHA_8 || config == Bitmap.Config.ARGB_8888) {
            return nativeBitmapSupported ? BitmapDecodeMode.NATIVE_BITMAP : BitmapDecodeMode.PIXEL_COPY;
        }
        return BitmapDecodeMode.INT_ARGB;
    }

    private void logInvalidDirectBuffer(String operation, ByteBuffer pixels) {
        String detail = pixels != null && !pixels.isDirect()
                ? "heap ByteBuffer is not supported; allocate a direct buffer"
                : "invalid direct pixel buffer layout";
        logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                operation, operation + ": " + detail);
    }

    private boolean regionFitsOrLog(QrcodeRegion region, int width, int height, String operation) {
        if (region.fits(width, height)) {
            return true;
        }
        logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                operation, operation + ": invalid ROI (" + region.x + ", " + region.y + ", "
                        + region.width + ", " + region.height + ") for " + width + "x" + height);
        return false;
    }

    private byte[] copyEncodedImageOrDispatchError(byte[] image, QrcodeCallback callback) {
        if (image == null || image.length == 0) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return null;
        }
        if (nativeDetector.get() == 0L) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, "detectQRCode",
                    "detectQRCode(byte[], COPY): detector handle is invalid or already closed");
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
            return null;
        }
        return Arrays.copyOf(image, image.length);
    }

    private byte[] copyCompactedPixelsOrDispatchError(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeCallback callback
    ) {
        int packedBytes = computePackedPixelBytes(pixels, format, width, height, stride);
        if (packedBytes < 0) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return null;
        }
        if (nativeDetector.get() == 0L) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, "detectQRCode",
                    "detectQRCode(pixels, COPY): detector handle is invalid or already closed");
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
            return null;
        }
        return packPixelRows(pixels, height, stride, packedBytes);
    }

    private byte[] copyPixelArrayRegionOrDispatchError(
            byte[] pixels,
            PixelFormat format,
            int width,
            int height,
            int stride,
            QrcodeRegion region,
            QrcodeCallback callback
    ) {
        if (computePackedPixelBytes(pixels, format, width, height, stride) < 0 || !region.fits(width, height)) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return null;
        }
        if (nativeDetector.get() == 0L) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, "detectQRCode",
                    "detectQRCode(pixels, ROI, COPY): detector handle is invalid or already closed");
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
            return null;
        }
        return copyPixelArrayRegion(pixels, format, width, height, stride, region);
    }

    private QrcodeResults runNativeDecode(String operation, NativeDecodeCall decodeCall) {
        return runNativeDecode(operation, 0, 0, decodeCall);
    }

    private QrcodeResults runNativeDecode(String operation, int originX, int originY, NativeDecodeCall decodeCall) {
        long handle = nativeDetector.get();
        if (handle == 0L) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, operation,
                    operation + ": detector handle is invalid or already closed");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
        }

        long result = 0L;
        try {
            result = decodeCall.execute(handle);
            int error = bridge.getLastError();
            return QrcodeResults.parseResult(result, error, bridge, logRoute, originX, originY);
        } catch (Exception e) {
            logRoute.log(bridge, LogLevel.ERROR, QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, operation,
                    operation + " failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL);
        } finally {
            if (result != 0L) {
                bridge.releaseResult(result);
            }
        }
    }

    /**
     * Decodes a tightly packed ROI snapshot synchronously and translates returned points by the
     * ROI origin. The snapshot is already cropped, so the non-ROI pixel entrypoint is used with
     * stride 0 and the origin is applied exactly once.
     */
    QrcodeResults detectPackedSnapshotSync(
            byte[] snapshot,
            PixelFormat format,
            int width,
            int height,
            int originX,
            int originY
    ) {
        if (snapshot == null || format == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return runNativeDecode("detectQRCodeSync(pixels)", originX, originY,
                handle -> bridge.detectAndDecodePixels(handle, snapshot, format.nativeValue(), width, height, 0));
    }

    /**
     * Detects and decodes a QR code from an image file path synchronously.
     *
     * @param path The path to the image file.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(String path) {
        if (path == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return runNativeDecode("detectQRCodeSync(path)", handle -> bridge.detectAndDecodePath(handle, path));
    }

    /**
     * Detects and decodes a QR code from an image file path asynchronously.
     *
     * @param path     The path to the image file.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(String path, QrcodeCallback callback) {
        executeAsync(callback, () -> detectQRCodeSync(path));
    }

    /**
     * Detects and decodes a QR code from image file data (byte array) synchronously.
     *
     * @param image The image file data (e.g., JPEG or PNG bytes).
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(byte[] image) {
        if (image == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return runNativeDecode("detectQRCodeSync(byte[])", handle -> bridge.detectAndDecodeData(handle, image));
    }

    /**
     * Detects and decodes a QR code from image file data (byte array) asynchronously using
     * {@link InputOwnership#BORROW}.
     * <p>
     * The caller must keep {@code image} unmodified until {@code callback} is invoked.
     *
     * @param image    The image file data (e.g., JPEG or PNG bytes).
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(byte[] image, QrcodeCallback callback) {
        detectQRCode(image, InputOwnership.BORROW, callback);
    }

    /**
     * Detects and decodes a QR code from image file data (byte array) asynchronously with the
     * specified buffer ownership policy.
     * <p>
     * When {@code ownership} is {@link InputOwnership#COPY}, the input bytes are validated and
     * copied synchronously on the calling thread before background execution is scheduled, failing
     * closed before allocation if the detector has already been closed.
     *
     * @param image     The image file data (e.g., JPEG or PNG bytes).
     * @param ownership Buffer ownership policy ({@link InputOwnership#BORROW} or {@link InputOwnership#COPY}).
     * @param callback  The callback to receive the results.
     */
    public void detectQRCode(byte[] image, InputOwnership ownership, QrcodeCallback callback) {
        if (ownership == null) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        if (ownership == InputOwnership.BORROW) {
            executeAsync(callback, () -> detectQRCodeSync(image));
            return;
        }
        byte[] snapshot = copyEncodedImageOrDispatchError(image, callback);
        if (snapshot != null) {
            executeAsync(callback, () -> detectQRCodeSync(snapshot));
        }
    }

    /**
     * Package-internal seam around the Android {@link Bitmap} pixel accessors used by Bitmap
     * decoding. Real Android {@link Bitmap} is final, so JVM unit tests exercise all three decode
     * routes through this interface instead of subclassing {@code Bitmap}.
     */
    interface BitmapPixelAccess {
        int getByteCount(Bitmap image);

        int getRowBytes(Bitmap image);

        void copyPixelsToBuffer(Bitmap image, byte[] destination);

        void getPixels(Bitmap image, int[] pixels, int offset, int stride, int x, int y, int width, int height);
    }

    private static final BitmapPixelAccess REAL_BITMAP_ACCESS = new BitmapPixelAccess() {
        @Override
        public int getByteCount(Bitmap image) {
            return image.getByteCount();
        }

        @Override
        public int getRowBytes(Bitmap image) {
            return image.getRowBytes();
        }

        @Override
        public void copyPixelsToBuffer(Bitmap image, byte[] destination) {
            image.copyPixelsToBuffer(ByteBuffer.wrap(destination));
        }

        @Override
        public void getPixels(Bitmap image, int[] pixels, int offset, int stride, int x, int y, int width, int height) {
            image.getPixels(pixels, offset, stride, x, y, width, height);
        }
    };

    QrcodeResults decodeBitmapRouted(
            int width,
            int height,
            Bitmap.Config config,
            QrcodeRegion region,
            Bitmap image,
            BitmapPixelAccess pixels
    ) {
        if (region != null && !regionFitsOrLog(region, width, height, "detectQRCodeSync(Bitmap)")) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        long handle = nativeDetector.get();
        if (handle == 0L) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                    "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap): detector handle is invalid or already closed");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
        }

        long result = 0L;
        try {
            BitmapDecodeMode decodeMode = selectBitmapDecodeMode(config, bridge.isNativeBitmapSupported());
            int originX = 0;
            int originY = 0;
            if (decodeMode == BitmapDecodeMode.NATIVE_BITMAP) {
                // Native path locks the Bitmap pixels in place: zero copy, no Java heap allocation.
                if (region == null) {
                    result = bridge.detectAndDecodeBitmap(handle, image);
                } else {
                    result = bridge.detectAndDecodeBitmapRoi(handle, image, region.x, region.y,
                            region.width, region.height);
                }
            } else if (decodeMode == BitmapDecodeMode.PIXEL_COPY) {
                int byteCount = pixels.getByteCount(image);
                if (byteCount <= 0) {
                    logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                            "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap): invalid bitmap byteCount (" + byteCount + ")");
                    return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
                }
                byte[] pixelBytes = new byte[byteCount];
                pixels.copyPixelsToBuffer(image, pixelBytes);
                PixelFormat format = config == Bitmap.Config.ALPHA_8 ? PixelFormat.GRAY : PixelFormat.RGBA;
                int stride = Math.max(0, pixels.getRowBytes(image));
                if (region == null) {
                    result = bridge.detectAndDecodePixels(handle, pixelBytes, format.nativeValue(), width, height, stride);
                } else {
                    result = bridge.detectAndDecodePixelsRoi(handle, pixelBytes, format.nativeValue(), width, height,
                            stride, region.x, region.y, region.width, region.height);
                }
            } else {
                int regionWidth = region == null ? width : region.width;
                int regionHeight = region == null ? height : region.height;
                int regionX = region == null ? 0 : region.x;
                int regionY = region == null ? 0 : region.y;
                long pixelCount = (long) regionWidth * (long) regionHeight;
                if (pixelCount > Integer.MAX_VALUE) {
                    logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                            "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap): bitmap pixel count overflow ("
                                    + regionWidth + "x" + regionHeight + ")");
                    return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
                }
                int[] argbPixels = new int[(int) pixelCount];
                pixels.getPixels(image, argbPixels, 0, regionWidth, regionX, regionY, regionWidth, regionHeight);
                result = bridge.detectAndDecodePixels(handle, argbPixels, PixelFormat.BGRA.nativeValue(),
                        regionWidth, regionHeight, 0);
                originX = regionX;
                originY = regionY;
            }
            int error = bridge.getLastError();
            return QrcodeResults.parseResult(result, error, bridge, logRoute, originX, originY);
        } catch (IllegalStateException e) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap): invalid bitmap state: " + e.getMessage());
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        } catch (IllegalArgumentException e) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap): invalid bitmap argument: " + e.getMessage());
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        } catch (Exception e) {
            logRoute.log(bridge, LogLevel.ERROR, QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL,
                    "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap) failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL);
        } finally {
            if (result != 0L) {
                bridge.releaseResult(result);
            }
        }
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap synchronously.
     *
     * @param image The Android Bitmap image.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(Bitmap image) {
        return detectQRCodeSyncBitmap(image, null);
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap synchronously within a region of
     * interest.
     * <p>
     * When {@code region} is non-null, detection is restricted to the region and returned result
     * points are in full-image top-left coordinates. Passing {@code null} delegates to
     * {@link #detectQRCodeSync(Bitmap)}.
     *
     * @param image  The Android Bitmap image.
     * @param region The region of interest, or {@code null} for the full image.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(Bitmap image, QrcodeRegion region) {
        if (region == null) {
            return detectQRCodeSync(image);
        }
        return detectQRCodeSyncBitmap(image, region);
    }

    private QrcodeResults detectQRCodeSyncBitmap(final Bitmap image, final QrcodeRegion region) {
        if (image == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        if (image.isRecycled()) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap): bitmap is recycled");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        int width = image.getWidth();
        int height = image.getHeight();
        if (width <= 0 || height <= 0) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap): invalid bitmap dimensions (" + width + "x" + height + ")");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        Bitmap.Config config = image.getConfig();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && config == Bitmap.Config.HARDWARE) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    "detectQRCodeSync(Bitmap)", "detectQRCodeSync(Bitmap): HARDWARE bitmap is not readable on CPU");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return decodeBitmapRouted(width, height, config, region, image, REAL_BITMAP_ACCESS);
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap asynchronously.
     * <p>
     * This overload borrows {@code image} until the background worker finishes reading its pixels;
     * callers must not mutate or recycle {@code image} until {@code callback} is invoked.
     *
     * @param image    The Android Bitmap image.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(Bitmap image, QrcodeCallback callback) {
        executeAsync(callback, () -> detectQRCodeSync(image));
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap asynchronously within a region of
     * interest.
     * <p>
     * Passing {@code region == null} delegates to {@link #detectQRCode(Bitmap, QrcodeCallback)}.
     * When non-null, {@code image} is borrowed until the callback is invoked; callers must not
     * mutate or recycle it before then. Returned result points are in full-image top-left
     * coordinates.
     *
     * @param image    The Android Bitmap image.
     * @param region   The region of interest, or {@code null} for the full image.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(Bitmap image, QrcodeRegion region, QrcodeCallback callback) {
        if (region == null) {
            detectQRCode(image, callback);
            return;
        }
        executeAsync(callback, () -> detectQRCodeSync(image, region));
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
    public QrcodeResults detectQRCodeSync(byte[] pixels, PixelFormat format, int width, int height) {
        return detectQRCodeSync(pixels, format, width, height, 0);
    }

    /**
     * Decodes raw pixels with an optional gap between rows.
     *
     * @param pixels The raw pixel data.
     * @param format The pixel format.
     * @param width  The image width.
     * @param height The image height.
     * @param stride Distance in bytes between row starts, or 0 for tightly packed rows.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(byte[] pixels, PixelFormat format, int width, int height, int stride) {
        if (pixels == null || format == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return runNativeDecode("detectQRCodeSync(pixels)",
                handle -> bridge.detectAndDecodePixels(handle, pixels, format.nativeValue(), width, height, stride));
    }

    /**
     * Decodes raw pixels synchronously within a region of interest.
     * <p>
     * Passing {@code region == null} delegates to
     * {@link #detectQRCodeSync(byte[], PixelFormat, int, int, int)}. When non-null, the full
     * parent pixel array layout and region bounds are validated before any native call. Returned
     * result points are in full-image top-left coordinates.
     *
     * @param pixels The raw full-image pixel data.
     * @param format The pixel format.
     * @param width  The full image width.
     * @param height The full image height.
     * @param stride Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param region The region of interest, or {@code null} for the full image.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(byte[] pixels, PixelFormat format, int width, int height, int stride,
                                          QrcodeRegion region) {
        if (region == null) {
            return detectQRCodeSync(pixels, format, width, height, stride);
        }
        if (computePackedPixelBytes(pixels, format, width, height, stride) < 0) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    "detectQRCodeSync(pixels)", "detectQRCodeSync(pixels): invalid pixel array layout");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        if (!regionFitsOrLog(region, width, height, "detectQRCodeSync(pixels)")) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return runNativeDecode("detectQRCodeSync(pixels)",
                handle -> bridge.detectAndDecodePixelsRoi(handle, pixels, format.nativeValue(), width, height,
                        stride, region.x, region.y, region.width, region.height));
    }

    /**
     * Detects and decodes a QR code from raw pixel data asynchronously using
     * {@link InputOwnership#BORROW}.
     * <p>
     * Keep {@code pixels} unchanged until {@code callback} is invoked.
     *
     * @param pixels   The raw pixel data.
     * @param format   The pixel format.
     * @param width    The image width.
     * @param height   The image height.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(byte[] pixels, PixelFormat format, int width, int height, QrcodeCallback callback) {
        detectQRCode(pixels, format, width, height, 0, InputOwnership.BORROW, callback);
    }

    /**
     * Decodes raw pixels asynchronously using {@link InputOwnership#BORROW}.
     * <p>
     * Keep {@code pixels} unchanged until {@code callback} is invoked.
     *
     * @param pixels   The raw pixel data.
     * @param format   The pixel format.
     * @param width    The image width.
     * @param height   The image height.
     * @param stride   Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(byte[] pixels, PixelFormat format, int width, int height, int stride,
                             QrcodeCallback callback) {
        detectQRCode(pixels, format, width, height, stride, InputOwnership.BORROW, callback);
    }

    /**
     * Decodes raw pixels asynchronously with the specified buffer ownership policy.
     * <p>
     * When {@code ownership} is {@link InputOwnership#COPY}, pixel arguments are validated and
     * compacted to tightly packed rows synchronously on the calling thread before background
     * execution is scheduled, failing closed before allocation if the detector has already been
     * closed. The background decode then receives the compacted buffer with {@code stride == 0}.
     * When {@code ownership} is {@link InputOwnership#BORROW}, callers must keep {@code pixels}
     * unchanged until {@code callback} is invoked.
     *
     * @param pixels    The raw pixel data.
     * @param format    The pixel format.
     * @param width     The image width.
     * @param height    The image height.
     * @param stride    Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param ownership Buffer ownership policy ({@link InputOwnership#BORROW} or {@link InputOwnership#COPY}).
     * @param callback  The callback to receive the results.
     */
    public void detectQRCode(byte[] pixels, PixelFormat format, int width, int height, int stride,
                             InputOwnership ownership, QrcodeCallback callback) {
        if (ownership == null) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        if (ownership == InputOwnership.BORROW) {
            executeAsync(callback, () -> detectQRCodeSync(pixels, format, width, height, stride));
            return;
        }
        byte[] snapshot = copyCompactedPixelsOrDispatchError(pixels, format, width, height, stride, callback);
        if (snapshot != null) {
            executeAsync(callback, () -> detectQRCodeSync(snapshot, format, width, height, 0));
        }
    }

    /**
     * Detects raw pixels asynchronously within a region of interest using
     * {@link InputOwnership#BORROW}.
     * <p>
     * Passing {@code region == null} delegates to the non-ROI overload. Keep {@code pixels}
     * unchanged until {@code callback} is invoked.
     *
     * @param pixels   The raw full-image pixel data.
     * @param format   The pixel format.
     * @param width    The full image width.
     * @param height   The full image height.
     * @param stride   Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param region   The region of interest, or {@code null} for the full image.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(byte[] pixels, PixelFormat format, int width, int height, int stride,
                             QrcodeRegion region, QrcodeCallback callback) {
        if (region == null) {
            detectQRCode(pixels, format, width, height, stride, callback);
            return;
        }
        detectQRCode(pixels, format, width, height, stride, region, InputOwnership.BORROW, callback);
    }

    /**
     * Decodes raw pixels asynchronously within a region of interest with the specified buffer
     * ownership policy.
     * <p>
     * Passing {@code region == null} delegates to the non-ROI overload. When {@code ownership} is
     * {@link InputOwnership#COPY}, the full pixel layout and region are validated on the calling
     * thread, the detector closed state is checked, and only the ROI bytes are copied before
     * background decoding is scheduled. Callers may mutate {@code pixels} immediately after this
     * method returns in COPY mode. Returned result points are in full-image top-left coordinates.
     *
     * @param pixels    The raw full-image pixel data.
     * @param format    The pixel format.
     * @param width     The full image width.
     * @param height    The full image height.
     * @param stride    Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param region    The region of interest, or {@code null} for the full image.
     * @param ownership Buffer ownership policy ({@link InputOwnership#BORROW} or {@link InputOwnership#COPY}).
     * @param callback  The callback to receive the results.
     */
    public void detectQRCode(byte[] pixels, PixelFormat format, int width, int height, int stride,
                             QrcodeRegion region, InputOwnership ownership, QrcodeCallback callback) {
        if (region == null) {
            detectQRCode(pixels, format, width, height, stride, ownership, callback);
            return;
        }
        if (ownership == null) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        if (ownership == InputOwnership.BORROW) {
            executeAsync(callback, () -> detectQRCodeSync(pixels, format, width, height, stride, region));
            return;
        }
        byte[] snapshot = copyPixelArrayRegionOrDispatchError(pixels, format, width, height, stride, region, callback);
        if (snapshot != null) {
            executeAsync(callback, () -> detectPackedSnapshotSync(snapshot, format, region.width, region.height,
                    region.x, region.y));
        }
    }

    /**
     * Detects and decodes a QR code from a direct {@link ByteBuffer} synchronously.
     * <p>
     * The buffer must be direct (see {@link ByteBuffer#allocateDirect(int)}); heap buffers are
     * rejected with {@link QrcodeResults.QrcodeErrorCode#ERROR_INVALID_ARGUMENT} instead of being
     * silently copied. The caller's {@code position()} and {@code limit()} are never modified.
     *
     * @param pixels The direct pixel buffer; readable bytes start at {@code pixels.position()}.
     * @param format The pixel format.
     * @param width  The image width.
     * @param height The image height.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(ByteBuffer pixels, PixelFormat format, int width, int height) {
        return detectQRCodeSync(pixels, format, width, height, 0);
    }

    /**
     * Decodes raw pixels from a direct {@link ByteBuffer} with an optional gap between rows.
     * <p>
     * Zero-copy: the native decoder reads the buffer in place. The buffer must be direct, expose at
     * least {@code max(stride, width * bytesPerPixel)} bytes per row for {@code height} rows, and
     * must not be mutated concurrently. The caller's {@code position()} and {@code limit()} are
     * never modified.
     *
     * @param pixels The direct pixel buffer; readable bytes start at {@code pixels.position()}.
     * @param format The pixel format.
     * @param width  The image width.
     * @param height The image height.
     * @param stride Distance in bytes between row starts, or 0 for tightly packed rows.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(ByteBuffer pixels, PixelFormat format, int width, int height, int stride) {
        DirectPixelBufferLayout layout = validateDirectPixelBuffer(pixels, format, width, height, stride);
        if (layout == null) {
            logInvalidDirectBuffer("detectQRCodeSync(ByteBuffer)", pixels);
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return runNativeDecode("detectQRCodeSync(ByteBuffer)",
                handle -> bridge.detectAndDecodePixels(handle, pixels, format.nativeValue(), width, height, stride,
                        layout.offset, layout.length));
    }

    /**
     * Decodes raw pixels from a direct {@link ByteBuffer} synchronously within a region of
     * interest.
     * <p>
     * Passing {@code region == null} delegates to
     * {@link #detectQRCodeSync(ByteBuffer, PixelFormat, int, int, int)}. When non-null, the direct
     * full-image buffer layout and region bounds are validated before any native call while the
     * caller's {@code position()} and {@code limit()} are preserved. Returned result points are in
     * full-image top-left coordinates.
     *
     * @param pixels The direct full-image pixel buffer.
     * @param format The pixel format.
     * @param width  The full image width.
     * @param height The full image height.
     * @param stride Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param region The region of interest, or {@code null} for the full image.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(ByteBuffer pixels, PixelFormat format, int width, int height, int stride,
                                          QrcodeRegion region) {
        if (region == null) {
            return detectQRCodeSync(pixels, format, width, height, stride);
        }
        DirectPixelBufferLayout layout = validateDirectPixelBuffer(pixels, format, width, height, stride);
        if (layout == null) {
            logInvalidDirectBuffer("detectQRCodeSync(ByteBuffer)", pixels);
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        if (!regionFitsOrLog(region, width, height, "detectQRCodeSync(ByteBuffer)")) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return runNativeDecode("detectQRCodeSync(ByteBuffer)",
                handle -> bridge.detectAndDecodePixelsRoi(handle, pixels, format.nativeValue(), width, height,
                        stride, layout.offset, layout.length, region.x, region.y, region.width, region.height));
    }

    /**
     * Detects and decodes a QR code from a direct {@link ByteBuffer} asynchronously using
     * {@link InputOwnership#BORROW}.
     * <p>
     * The buffer's position/limit are snapshotted at submission; the caller must keep the pixel
     * bytes unchanged until {@code callback} is invoked.
     *
     * @param pixels   The direct pixel buffer.
     * @param format   The pixel format.
     * @param width    The image width.
     * @param height   The image height.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(ByteBuffer pixels, PixelFormat format, int width, int height, QrcodeCallback callback) {
        detectQRCode(pixels, format, width, height, 0, InputOwnership.BORROW, callback);
    }

    /**
     * Detects and decodes a QR code from a direct {@link ByteBuffer} asynchronously using
     * {@link InputOwnership#BORROW}.
     * <p>
     * The buffer's position/limit are snapshotted at submission; the caller must keep the pixel
     * bytes unchanged until {@code callback} is invoked.
     *
     * @param pixels   The direct pixel buffer.
     * @param format   The pixel format.
     * @param width    The image width.
     * @param height   The image height.
     * @param stride   Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(ByteBuffer pixels, PixelFormat format, int width, int height, int stride,
                             QrcodeCallback callback) {
        detectQRCode(pixels, format, width, height, stride, InputOwnership.BORROW, callback);
    }

    /**
     * Decodes raw pixels from a direct {@link ByteBuffer} asynchronously with the specified buffer
     * ownership policy.
     * <p>
     * {@code ownership == COPY} validates directness, layout, and the closed-handle state on the
     * calling thread before allocating, then snapshots the active rows into a tightly packed byte
     * array (stride padding stripped); the original buffer may be mutated immediately after this
     * method returns. {@code ownership == BORROW} captures the buffer's position/limit at
     * submission and reads the buffer in place on the worker thread; the caller must keep the
     * pixel bytes unchanged until {@code callback} is invoked. In both modes the caller's
     * {@code position()} and {@code limit()} are never modified.
     *
     * @param pixels    The direct pixel buffer; heap buffers are rejected.
     * @param format    The pixel format.
     * @param width     The image width.
     * @param height    The image height.
     * @param stride    Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param ownership Buffer ownership policy ({@link InputOwnership#BORROW} or {@link InputOwnership#COPY}).
     * @param callback  The callback to receive the results.
     */
    public void detectQRCode(ByteBuffer pixels, PixelFormat format, int width, int height, int stride,
                             InputOwnership ownership, QrcodeCallback callback) {
        if (ownership == null) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        DirectPixelBufferLayout layout = validateDirectPixelBuffer(pixels, format, width, height, stride);
        if (layout == null) {
            logInvalidDirectBuffer("detectQRCode(ByteBuffer)", pixels);
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        if (nativeDetector.get() == 0L) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, "detectQRCode",
                    "detectQRCode(ByteBuffer): detector handle is invalid or already closed");
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
            return;
        }
        if (ownership == InputOwnership.BORROW) {
            // Freeze the view (position/limit) at submission without copying pixel bytes.
            ByteBuffer frozenView = pixels.duplicate();
            executeAsync(callback, () -> runNativeDecode("detectQRCode(ByteBuffer)",
                    handle -> bridge.detectAndDecodePixels(handle, frozenView, format.nativeValue(), width, height,
                            stride, layout.offset, layout.length)));
            return;
        }
        byte[] snapshot = snapshotDirectPixelBuffer(pixels, format, width, height, stride);
        if (snapshot == null) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        executeAsync(callback, () -> detectQRCodeSync(snapshot, format, width, height, 0));
    }

    /**
     * Detects a QR code from a direct {@link ByteBuffer} asynchronously within a region of
     * interest using {@link InputOwnership#BORROW}.
     * <p>
     * Passing {@code region == null} delegates to the non-ROI overload. The buffer's
     * position/limit are snapshotted at submission; the caller must keep pixel bytes unchanged
     * until {@code callback} is invoked.
     *
     * @param pixels   The direct full-image pixel buffer.
     * @param format   The pixel format.
     * @param width    The full image width.
     * @param height   The full image height.
     * @param stride   Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param region   The region of interest, or {@code null} for the full image.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(ByteBuffer pixels, PixelFormat format, int width, int height, int stride,
                             QrcodeRegion region, QrcodeCallback callback) {
        if (region == null) {
            detectQRCode(pixels, format, width, height, stride, callback);
            return;
        }
        detectQRCode(pixels, format, width, height, stride, region, InputOwnership.BORROW, callback);
    }

    /**
     * Decodes raw pixels from a direct {@link ByteBuffer} asynchronously within a region of
     * interest with the specified buffer ownership policy.
     * <p>
     * Passing {@code region == null} delegates to the non-ROI overload. When {@code ownership} is
     * {@link InputOwnership#COPY}, directness/layout and the region are validated on the calling
     * thread, the detector closed state is checked, and only the ROI rows are copied into a
     * tightly packed snapshot before background decoding is scheduled. Callers may mutate the
     * original buffer immediately after return in COPY mode. In BORROW mode the view is frozen via
     * {@code duplicate()} and decoded in place. In both modes the caller's {@code position()} and
     * {@code limit()} are never modified and returned result points are in full-image top-left
     * coordinates.
     *
     * @param pixels    The direct full-image pixel buffer.
     * @param format    The pixel format.
     * @param width     The full image width.
     * @param height    The full image height.
     * @param stride    Distance in bytes between row starts, or 0 for tightly packed rows.
     * @param region    The region of interest, or {@code null} for the full image.
     * @param ownership Buffer ownership policy ({@link InputOwnership#BORROW} or {@link InputOwnership#COPY}).
     * @param callback  The callback to receive the results.
     */
    public void detectQRCode(ByteBuffer pixels, PixelFormat format, int width, int height, int stride,
                             QrcodeRegion region, InputOwnership ownership, QrcodeCallback callback) {
        if (region == null) {
            detectQRCode(pixels, format, width, height, stride, ownership, callback);
            return;
        }
        if (ownership == null) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        DirectPixelBufferLayout layout = validateDirectPixelBuffer(pixels, format, width, height, stride);
        if (layout == null) {
            logInvalidDirectBuffer("detectQRCode(ByteBuffer)", pixels);
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        if (!regionFitsOrLog(region, width, height, "detectQRCode(ByteBuffer)")) {
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
            return;
        }
        if (nativeDetector.get() == 0L) {
            logRoute.log(bridge, LogLevel.WARN, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, "detectQRCode",
                    "detectQRCode(ByteBuffer): detector handle is invalid or already closed");
            dispatchError(callback, QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
            return;
        }
        if (ownership == InputOwnership.BORROW) {
            ByteBuffer frozenView = pixels.duplicate();
            executeAsync(callback, () -> detectQRCodeSync(frozenView, format, width, height, stride, region));
            return;
        }
        byte[] snapshot = copyDirectPixelBufferRegion(pixels, format, width, height, region, layout);
        executeAsync(callback, () -> detectPackedSnapshotSync(snapshot, format, region.width, region.height,
                region.x, region.y));
    }
}
