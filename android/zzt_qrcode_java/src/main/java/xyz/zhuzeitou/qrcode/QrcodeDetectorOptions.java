package xyz.zhuzeitou.qrcode;

/**
 * Immutable options for configuring per-detector logging when constructing a {@link QrcodeDetector}.
 */
public final class QrcodeDetectorOptions {
    private final QrcodeLogger logger;
    private final boolean propagateToRuntime;

    /**
     * Creates default options with no custom logger and runtime propagation disabled.
     */
    public QrcodeDetectorOptions() {
        this(null, false);
    }

    /**
     * Creates options attaching {@code logger} without propagating detector logs to {@link QrcodeLog}.
     *
     * @param logger Optional custom logger; {@code null} uses the runtime logger.
     */
    public QrcodeDetectorOptions(QrcodeLogger logger) {
        this(logger, false);
    }

    /**
     * Creates detector logging options.
     *
     * @param logger             Optional custom logger; {@code null} uses the runtime logger.
     * @param propagateToRuntime Whether events should also be forwarded to {@link QrcodeLog}.
     */
    public QrcodeDetectorOptions(QrcodeLogger logger, boolean propagateToRuntime) {
        this.logger = logger;
        this.propagateToRuntime = propagateToRuntime;
    }

    public QrcodeLogger getLogger() {
        return logger;
    }

    public boolean isPropagateToRuntime() {
        return propagateToRuntime;
    }
}
