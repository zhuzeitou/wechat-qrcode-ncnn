package xyz.zhuzeitou.qrcode;

import java.util.concurrent.Executor;

/**
 * Immutable options for configuring a {@link QrcodeFrameProcessor}.
 */
public final class QrcodeFrameProcessorOptions {
    private final QrcodeFrameBackpressureStrategy backpressureStrategy;
    private final double maxFps;
    private final Executor callbackExecutor;

    /**
     * Creates options with {@link QrcodeFrameBackpressureStrategy#DROP_IF_BUSY}, no FPS limit, and
     * callbacks delivered on the decoding worker thread.
     */
    public QrcodeFrameProcessorOptions() {
        this(QrcodeFrameBackpressureStrategy.DROP_IF_BUSY);
    }

    /**
     * Creates options with no FPS limit and callbacks delivered on the decoding worker thread.
     *
     * @param backpressureStrategy Backpressure policy; must not be {@code null}.
     */
    public QrcodeFrameProcessorOptions(QrcodeFrameBackpressureStrategy backpressureStrategy) {
        this(backpressureStrategy, 0.0);
    }

    /**
     * Creates options with callbacks delivered on the decoding worker thread.
     *
     * @param backpressureStrategy Backpressure policy; must not be {@code null}.
     * @param maxFps               Maximum accepted frames per second; {@code 0.0} means unlimited.
     *                             Negative, {@code NaN}, and infinite values are rejected.
     */
    public QrcodeFrameProcessorOptions(
            QrcodeFrameBackpressureStrategy backpressureStrategy,
            double maxFps
    ) {
        this(backpressureStrategy, maxFps, null);
    }

    /**
     * Creates options.
     *
     * @param backpressureStrategy Backpressure policy; must not be {@code null}.
     * @param maxFps               Maximum accepted frames per second; {@code 0.0} means unlimited.
     *                             Negative, {@code NaN}, and infinite values are rejected.
     * @param callbackExecutor     Optional executor for delivering results, e.g.
     *                             {@code Handler(Looper.getMainLooper())::post}; {@code null}
     *                             delivers on the decoding worker thread.
     * @throws IllegalArgumentException if the strategy is {@code null} or {@code maxFps} is
     *                                  negative, {@code NaN}, or infinite.
     */
    public QrcodeFrameProcessorOptions(
            QrcodeFrameBackpressureStrategy backpressureStrategy,
            double maxFps,
            Executor callbackExecutor
    ) {
        if (backpressureStrategy == null) {
            throw new IllegalArgumentException("backpressureStrategy must not be null");
        }
        if (Double.isNaN(maxFps) || Double.isInfinite(maxFps) || maxFps < 0.0) {
            throw new IllegalArgumentException("maxFps must be finite and >= 0.0");
        }
        this.backpressureStrategy = backpressureStrategy;
        this.maxFps = maxFps;
        this.callbackExecutor = callbackExecutor;
    }

    public QrcodeFrameBackpressureStrategy getBackpressureStrategy() {
        return backpressureStrategy;
    }

    /**
     * @return the configured maximum frames per second; {@code 0.0} means unlimited.
     */
    public double getMaxFps() {
        return maxFps;
    }

    /**
     * @return the executor used to deliver results, or {@code null} for the decoding worker thread.
     */
    public Executor getCallbackExecutor() {
        return callbackExecutor;
    }
}
