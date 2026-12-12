package xyz.zhuzeitou.qrcode;

/**
 * Exception thrown when native QR code detector initialization fails.
 */
public class QrcodeInitializationException extends IllegalStateException {
    private final QrcodeResults.QrcodeErrorCode errorCode;

    /**
     * Creates a new QrcodeInitializationException with a default detail message.
     *
     * @param errorCode The native error code describing why initialization failed.
     */
    public QrcodeInitializationException(QrcodeResults.QrcodeErrorCode errorCode) {
        this(errorCode, "Failed to initialize QRCode detector: " + normalizeErrorCode(errorCode));
    }

    /**
     * Creates a new QrcodeInitializationException with the specified error code and detail message.
     *
     * @param errorCode The native error code describing why initialization failed.
     * @param message   The detail message.
     */
    public QrcodeInitializationException(QrcodeResults.QrcodeErrorCode errorCode, String message) {
        super(message);
        this.errorCode = normalizeErrorCode(errorCode);
    }

    /**
     * Returns the native error code associated with the initialization failure.
     *
     * @return The initialization error code.
     */
    public QrcodeResults.QrcodeErrorCode getErrorCode() {
        return errorCode;
    }

    private static QrcodeResults.QrcodeErrorCode normalizeErrorCode(QrcodeResults.QrcodeErrorCode errorCode) {
        return errorCode != null ? errorCode : QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN;
    }
}
