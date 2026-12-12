package xyz.zhuzeitou.qrcode;

/**
 * Routes managed wrapper diagnostics identically to the native {@code LogRoute} table:
 * <ul>
 *   <li>{@code customLogger == null}: runtime log only</li>
 *   <li>{@code customLogger != null && !propagateToRuntime}: custom logger only (never falls back to runtime)</li>
 *   <li>{@code customLogger != null && propagateToRuntime}: custom logger first, then runtime</li>
 * </ul>
 */
final class ManagedLogRoute {
    static final ManagedLogRoute RUNTIME = new ManagedLogRoute(null, false);

    private final QrcodeLogger customLogger;
    private final boolean propagateToRuntime;

    ManagedLogRoute(QrcodeLogger customLogger, boolean propagateToRuntime) {
        this.customLogger = customLogger;
        this.propagateToRuntime = propagateToRuntime;
    }

    void log(
            NativeBridge bridge,
            LogLevel level,
            QrcodeResults.QrcodeErrorCode errorCode,
            String operation,
            String message
    ) {
        if (customLogger != null) {
            customLogger.logManaged(level, errorCode, operation, message);
            if (!propagateToRuntime) {
                return;
            }
        }
        bridge.log(level, errorCode, operation, message);
    }
}
