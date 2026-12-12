package xyz.zhuzeitou.qrcode

/**
 * Exception thrown when native QR code detector initialization fails.
 *
 * @property errorCode The native error code describing why initialization failed.
 * @param message Detail message describing the initialization failure.
 */
class QrcodeInitializationException @JvmOverloads constructor(
    val errorCode: QrcodeResults.QrcodeErrorCode,
    message: String = "Failed to initialize QRCode detector: $errorCode"
) : IllegalStateException(message)
