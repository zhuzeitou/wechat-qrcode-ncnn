package xyz.zhuzeitou.qrcode

/**
 * Immutable structured log event emitted by the native QR code library or managed wrapper.
 *
 * Diagnostic object IDs:
 * - [detectorId] == 0L and [resultId] == 0L mean no associated object (for example, managed
 *   wrapper logs or native validation failures before a handle is resolved).
 * - Non-zero IDs preserve the raw 64-bit diagnostic bit pattern from native code (not native
 *   handles).
 * - Normal decode completion events report [resultId] == 0L.
 */
data class QrcodeLogEvent(
    val level: LogLevel,
    val errorCode: QrcodeResults.QrcodeErrorCode,
    val operation: String,
    val message: String,
    val detectorId: Long,
    val resultId: Long
)
