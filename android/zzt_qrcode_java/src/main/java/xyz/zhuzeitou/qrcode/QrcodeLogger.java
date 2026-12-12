package xyz.zhuzeitou.qrcode;

import java.util.Objects;

/**
 * Caller-owned per-detector logger instance.
 * <p>
 * Attach a {@link QrcodeLogger} to one or more detectors via {@link QrcodeDetectorOptions}.
 * Native log sinks are registered lazily when the first subscriber is added and torn down when all
 * subscribers are removed or {@link #close()} is called.
 */
public final class QrcodeLogger implements AutoCloseable {
    private final NativeBridge bridge;
    private final ManagedLogSink sink;
    private final Object handleLock = new Object();
    private long nativeHandle;
    private boolean closed;
    private int activeBorrows;

    /**
     * Creates a new {@link QrcodeLogger} with {@link LogLevel#WARN} minimum level.
     *
     * @throws QrcodeInitializationException if native logger creation fails.
     */
    public QrcodeLogger() {
        this(LogLevel.WARN);
    }

    /**
     * Creates a new {@link QrcodeLogger} with the specified minimum log level.
     *
     * @param minLevel Initial minimum log severity.
     * @throws IllegalArgumentException      if {@code minLevel} is {@code null}.
     * @throws QrcodeInitializationException if native logger creation fails.
     */
    public QrcodeLogger(LogLevel minLevel) {
        this(minLevel, NativeBridge.DEFAULT, QrcodeLog.AndroidMainThreadDispatcher.INSTANCE);
    }

    QrcodeLogger(LogLevel minLevel, NativeBridge bridge, MainThreadDispatcher dispatcher) {
        if (minLevel == null) {
            throw new IllegalArgumentException("minLevel must not be null");
        }
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        Objects.requireNonNull(dispatcher, "dispatcher");
        long[] outHandle = new long[1];
        int error = bridge.createLogger(outHandle);
        long handle = outHandle[0];
        if (error != QrcodeResults.QrcodeErrorCode.OK.getValue() || handle == 0L) {
            if (handle != 0L) {
                try {
                    bridge.releaseLogger(handle);
                } catch (RuntimeException ignored) {
                    // Preserve original initialization failure.
                }
            }
            QrcodeResults.QrcodeErrorCode errorCode = error != QrcodeResults.QrcodeErrorCode.OK.getValue()
                    ? QrcodeResults.QrcodeErrorCode.fromValue(error)
                    : QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL;
            throw new QrcodeInitializationException(
                    errorCode,
                    "Failed to initialize QRCode logger: " + errorCode
            );
        }
        this.nativeHandle = handle;
        this.sink = new ManagedLogSink(
                new BridgeSinkBackend(bridge, handle),
                dispatcher,
                minLevel,
                this::releaseNativeHandleIfReady
        );
    }

    public void add(QrcodeLogCallback callback) {
        sink.add(callback);
    }

    public void remove(QrcodeLogCallback callback) {
        sink.remove(callback);
    }

    public void clear() {
        sink.clear();
    }

    public void addMainThread(QrcodeLogCallback callback) {
        sink.addMainThread(callback);
    }

    public void removeMainThread(QrcodeLogCallback callback) {
        sink.removeMainThread(callback);
    }

    public void clearMainThread() {
        sink.clearMainThread();
    }

    public int setMinimumLevel(LogLevel minLevel) {
        if (minLevel == null) {
            return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue();
        }
        return sink.setMinimumLevel(minLevel);
    }

    public boolean isClosed() {
        synchronized (handleLock) {
            return closed;
        }
    }

    @Override
    public void close() {
        synchronized (handleLock) {
            if (closed) {
                return;
            }
            closed = true;
        }
        sink.close();
        releaseNativeHandleIfReady();
    }

    long tryBorrowNativeHandle() {
        synchronized (handleLock) {
            if (closed || nativeHandle == 0L) {
                return 0L;
            }
            ++activeBorrows;
            return nativeHandle;
        }
    }

    void endBorrowNativeHandle() {
        synchronized (handleLock) {
            if (activeBorrows > 0) {
                --activeBorrows;
            }
        }
        releaseNativeHandleIfReady();
    }

    void logManaged(
            LogLevel level,
            QrcodeResults.QrcodeErrorCode errorCode,
            String operation,
            String message
    ) {
        if (level == null || message == null || !sink.shouldDispatch(level)) {
            return;
        }
        sink.dispatch(new QrcodeLogEvent(level, errorCode, operation, message, 0L, 0L));
    }

    private void releaseNativeHandleIfReady() {
        long handleToRelease = 0L;
        synchronized (handleLock) {
            if (closed && activeBorrows == 0 && nativeHandle != 0L && sink.isQuiesced()) {
                handleToRelease = nativeHandle;
                nativeHandle = 0L;
            }
        }
        if (handleToRelease != 0L) {
            try {
                bridge.releaseLogger(handleToRelease);
            } catch (RuntimeException ignored) {
                // Do not leak exceptions from close or deferred teardown.
            }
        }
    }
}
