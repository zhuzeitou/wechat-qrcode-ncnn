package xyz.zhuzeitou.qrcode;

import android.graphics.Bitmap;
import android.os.Build;

import java.nio.ByteBuffer;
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
 * Implements {@link AutoCloseable} to ensure the native detector is released.
 */
public class QrcodeDetector implements AutoCloseable {
    /**
     * Pixel format definition.
     */
    public enum PixelFormat {
        /**
         * Single channel Gray
         */
        GRAY(0),
        /**
         * 3 channels RGB
         */
        RGB(1),
        /**
         * 3 channels BGR
         */
        BGR(2),
        /**
         * 4 channels RGBA
         */
        RGBA(3),
        /**
         * 4 channels BGRA
         */
        BGRA(4),
        /**
         * 4 channels ARGB
         */
        ARGB(5),
        /**
         * 4 channels ABGR
         */
        ABGR(6);

        private final int nativeValue;

        PixelFormat(int nativeValue) {
            this.nativeValue = nativeValue;
        }

        int nativeValue() {
            return nativeValue;
        }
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
    private final AtomicLong nativeDetector;

    /**
     * Creates a new QrcodeDetector instance.
     * <p>
     * Initializes the native detector.
     *
     * @throws QrcodeInitializationException if native detector initialization fails.
     */
    public QrcodeDetector() {
        this(NativeBridge.DEFAULT, threadPool);
    }

    QrcodeDetector(NativeBridge bridge) {
        this(bridge, threadPool);
    }

    QrcodeDetector(NativeBridge bridge, Executor executor) {
        this.bridge = bridge;
        this.executor = executor;
        long handle = bridge.createDetector();
        int error = bridge.getLastError();
        if (handle == 0L || error != QrcodeResults.QrcodeErrorCode.OK.getValue()) {
            if (handle != 0L) {
                bridge.releaseDetector(handle);
            }
            QrcodeResults.QrcodeErrorCode errorCode = error != QrcodeResults.QrcodeErrorCode.OK.getValue()
                    ? QrcodeResults.QrcodeErrorCode.fromValue(error)
                    : QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL;
            bridge.log(LogLevel.ERROR, "QrcodeDetector: failed to initialize native detector (" + errorCode + ")");
            throw new QrcodeInitializationException(errorCode);
        }
        this.nativeDetector = new AtomicLong(handle);
    }

    /**
     * Releases the native detector resources.
     * <p>
     * Should be called when the detector is no longer needed to prevent memory leaks.
     */
    @Override
    public void close() {
        long handle = nativeDetector.getAndSet(0L);
        if (handle != 0L) {
            bridge.releaseDetector(handle);
        }
    }

    private QrcodeResults runNativeDecode(String operation, NativeDecodeCall decodeCall) {
        long handle = nativeDetector.get();
        if (handle == 0L) {
            bridge.log(LogLevel.WARN, operation + ": detector handle is invalid or already closed");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
        }

        long result = 0L;
        try {
            result = decodeCall.execute(handle);
            int error = bridge.getLastError();
            return QrcodeResults.parseResult(result, error, bridge);
        } catch (Exception e) {
            bridge.log(LogLevel.ERROR, operation + " failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL);
        } finally {
            if (result != 0L) {
                bridge.releaseResult(result);
            }
        }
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
        executor.execute(() -> {
            QrcodeResults results = detectQRCodeSync(path);
            if (callback != null) {
                callback.onResult(results);
            }
        });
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
     * Detects and decodes a QR code from image file data (byte array) asynchronously.
     *
     * @param image    The image file data (e.g., JPEG or PNG bytes).
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(byte[] image, QrcodeCallback callback) {
        executor.execute(() -> {
            QrcodeResults results = detectQRCodeSync(image);
            if (callback != null) {
                callback.onResult(results);
            }
        });
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap synchronously.
     *
     * @param image The Android Bitmap image.
     * @return The detection results.
     */
    public QrcodeResults detectQRCodeSync(Bitmap image) {
        if (image == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        if (image.isRecycled()) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): bitmap is recycled");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        int width = image.getWidth();
        int height = image.getHeight();
        if (width <= 0 || height <= 0) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): invalid bitmap dimensions (" + width + "x" + height + ")");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        Bitmap.Config config = image.getConfig();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && config == Bitmap.Config.HARDWARE) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): HARDWARE bitmap is not readable on CPU");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        long handle = nativeDetector.get();
        if (handle == 0L) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): detector handle is invalid or already closed");
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE);
        }

        long result = 0L;
        try {
            if (config == Bitmap.Config.ALPHA_8 || config == Bitmap.Config.ARGB_8888) {
                int byteCount = image.getByteCount();
                if (byteCount <= 0) {
                    bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): invalid bitmap byteCount (" + byteCount + ")");
                    return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
                }
                byte[] pixels = new byte[byteCount];
                image.copyPixelsToBuffer(ByteBuffer.wrap(pixels));
                PixelFormat format = config == Bitmap.Config.ALPHA_8 ? PixelFormat.GRAY : PixelFormat.RGBA;
                int stride = Math.max(0, image.getRowBytes());
                result = bridge.detectAndDecodePixels(handle, pixels, format.nativeValue(), width, height, stride);
            } else {
                long pixelCount = (long) width * (long) height;
                if (pixelCount > Integer.MAX_VALUE) {
                    bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): bitmap pixel count overflow (" + width + "x" + height + ")");
                    return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
                }
                int[] pixels = new int[(int) pixelCount];
                image.getPixels(pixels, 0, width, 0, 0, width, height);
                result = bridge.detectAndDecodePixels(handle, pixels, PixelFormat.BGRA.nativeValue(), width, height, 0);
            }
            int error = bridge.getLastError();
            return QrcodeResults.parseResult(result, error, bridge);
        } catch (IllegalStateException e) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): invalid bitmap state: " + e.getMessage());
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        } catch (IllegalArgumentException e) {
            bridge.log(LogLevel.WARN, "detectQRCodeSync(Bitmap): invalid bitmap argument: " + e.getMessage());
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        } catch (Exception e) {
            bridge.log(LogLevel.ERROR, "detectQRCodeSync(Bitmap) failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL);
        } finally {
            if (result != 0L) {
                bridge.releaseResult(result);
            }
        }
    }

    /**
     * Detects and decodes a QR code from an Android Bitmap asynchronously.
     *
     * @param image    The Android Bitmap image.
     * @param callback The callback to receive the results.
     */
    public void detectQRCode(Bitmap image, QrcodeCallback callback) {
        executor.execute(() -> {
            QrcodeResults results = detectQRCodeSync(image);
            if (callback != null) {
                callback.onResult(results);
            }
        });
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
     * @param stride Distance in bytes between row starts, or 0 for tightly packed rows.
     */
    public QrcodeResults detectQRCodeSync(byte[] pixels, PixelFormat format, int width, int height, int stride) {
        if (pixels == null || format == null) {
            return QrcodeResults.fromError(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT);
        }
        return runNativeDecode("detectQRCodeSync(pixels)",
                handle -> bridge.detectAndDecodePixels(handle, pixels, format.nativeValue(), width, height, stride));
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
    public void detectQRCode(byte[] pixels, PixelFormat format, int width, int height, QrcodeCallback callback) {
        detectQRCode(pixels, format, width, height, 0, callback);
    }

    /**
     * Decodes raw pixels asynchronously. Keep the buffer unchanged until the callback.
     * @param stride Distance in bytes between row starts, or 0 for tightly packed rows.
     */
    public void detectQRCode(byte[] pixels, PixelFormat format, int width, int height, int stride,
                             QrcodeCallback callback) {
        executor.execute(() -> {
            QrcodeResults results = detectQRCodeSync(pixels, format, width, height, stride);
            if (callback != null) {
                callback.onResult(results);
            }
        });
    }
}
