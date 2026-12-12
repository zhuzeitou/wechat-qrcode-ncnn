package xyz.zhuzeitou.qrcode;

import java.util.Objects;

/**
 * Structured log event emitted by the native or managed QR code library.
 * <p>
 * Diagnostic identifiers {@link #getDetectorId()} and {@link #getResultId()} preserve the raw
 * 64-bit native bit patterns for correlation only and are not native handles. A value of {@code 0L}
 * indicates no associated object; normal decode completion events also report {@code resultId == 0L}.
 */
public final class QrcodeLogEvent {
    private final LogLevel level;
    private final QrcodeResults.QrcodeErrorCode errorCode;
    private final String operation;
    private final String message;
    private final long detectorId;
    private final long resultId;

    /**
     * Creates a new structured log event.
     *
     * @param level      Log severity (must not be null).
     * @param errorCode  Associated error code; {@code null} is normalized to
     *                   {@link QrcodeResults.QrcodeErrorCode#ERROR_UNKNOWN}.
     * @param operation  Originating operation name; {@code null} is normalized to {@code ""}.
     * @param message    Diagnostic log message; {@code null} is normalized to {@code ""}.
     * @param detectorId Raw 64-bit diagnostic detector identifier, or {@code 0L} if none.
     * @param resultId   Raw 64-bit diagnostic result identifier, or {@code 0L} if none.
     */
    public QrcodeLogEvent(
            LogLevel level,
            QrcodeResults.QrcodeErrorCode errorCode,
            String operation,
            String message,
            long detectorId,
            long resultId
    ) {
        this.level = Objects.requireNonNull(level, "level");
        this.errorCode = errorCode != null ? errorCode : QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN;
        this.operation = operation != null ? operation : "";
        this.message = message != null ? message : "";
        this.detectorId = detectorId;
        this.resultId = resultId;
    }

    public LogLevel getLevel() {
        return level;
    }

    public QrcodeResults.QrcodeErrorCode getErrorCode() {
        return errorCode;
    }

    public String getOperation() {
        return operation;
    }

    public String getMessage() {
        return message;
    }

    public long getDetectorId() {
        return detectorId;
    }

    public long getResultId() {
        return resultId;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof QrcodeLogEvent)) {
            return false;
        }
        QrcodeLogEvent that = (QrcodeLogEvent) other;
        return detectorId == that.detectorId
                && resultId == that.resultId
                && level == that.level
                && errorCode == that.errorCode
                && operation.equals(that.operation)
                && message.equals(that.message);
    }

    @Override
    public int hashCode() {
        return Objects.hash(level, errorCode, operation, message, detectorId, resultId);
    }

    @Override
    public String toString() {
        return "QrcodeLogEvent{"
                + "level=" + level
                + ", errorCode=" + errorCode
                + ", operation='" + operation + '\''
                + ", message='" + message + '\''
                + ", detectorId=" + detectorId
                + ", resultId=" + resultId
                + '}';
    }
}
