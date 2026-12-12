package xyz.zhuzeitou.qrcode

internal class ManagedLogRoute(
    private val logger: QrcodeLogger? = null,
    private val propagateToRuntime: Boolean = false
) {
    fun log(
        bridge: NativeBridge,
        level: LogLevel,
        errorCode: QrcodeResults.QrcodeErrorCode,
        operation: String,
        message: String
    ) {
        val customLogger = logger
        if (customLogger != null) {
            try {
                customLogger.dispatchManaged(
                    QrcodeLogEvent(level, errorCode, operation, message, 0L, 0L)
                )
            } catch (_: Exception) {
                // Keep managed log routing non-throwing.
            }
            if (!propagateToRuntime) return
        }
        try {
            bridge.log(level, errorCode, operation, message)
        } catch (_: Exception) {
            // Keep managed log routing non-throwing.
        }
    }

    internal companion object {
        val RUNTIME_ONLY = ManagedLogRoute()

        fun from(options: QrcodeDetectorOptions?): ManagedLogRoute {
            val customLogger = options?.logger ?: return RUNTIME_ONLY
            return ManagedLogRoute(customLogger, options.propagateToRuntime)
        }
    }
}
