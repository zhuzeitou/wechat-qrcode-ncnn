package xyz.zhuzeitou.qrcode;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * QR Code detection results.
 * <p>
 * Contains the list of detected QR codes and the error code if any.
 */
public class QrcodeResults {
    /**
     * Point coordinates of the QR code position.
     */
    public static class ResultPoint {
        /** X coordinate */
        public float x;
        /** Y coordinate */
        public float y;

        @Override
        public String toString() {
            return "ResultPoint{" + "x=" + x + ", y=" + y + '}';
        }
    }

    /**
     * Single QR Code result.
     */
    public static class QrcodeResult {
        /** Decoded text content */
        public final String text;
        /** ZXing localization points of the QR code ([bottomLeft, topLeft, topRight], plus optional [alignmentPattern] for Version >= 2). */
        public final ResultPoint[] resultPoints;

        QrcodeResult(String text, ResultPoint[] resultPoints) {
            this.text = text;
            this.resultPoints = resultPoints;
        }

        @Override
        public String toString() {
            return "QRCodeResult{" + "text='" + text + '\'' + ", resultPoints=" + Arrays.toString(resultPoints) + '}';
        }
    }

    /**
     * Error codes for QR code detection.
     */
    public enum QrcodeErrorCode {
        /** Success */
        OK(0),
        /** Invalid handle */
        ERROR_INVALID_HANDLE(-1),
        /** Invalid index */
        ERROR_INVALID_INDEX(-2),
        /** Buffer too small */
        ERROR_BUFFER_TOO_SMALL(-3),
        /** Image decode failed */
        ERROR_DECODE_FAILED(-4),
        /** Invalid argument (e.g. null pointer or invalid size) */
        ERROR_INVALID_ARGUMENT(-5),
        /** Out of memory */
        ERROR_OUT_OF_MEMORY(-6),
        /** Internal error (C++ exception) */
        ERROR_INTERNAL(-7),
        /** Unknown error */
        ERROR_UNKNOWN(Integer.MIN_VALUE);

        private final int value;

        private static final Map<Integer, QrcodeErrorCode> VALUE_MAP;

        static {
            Map<Integer, QrcodeErrorCode> map = new HashMap<>();
            for (QrcodeErrorCode code : values()) {
                if (code != ERROR_UNKNOWN) {
                    map.put(code.value, code);
                }
            }
            VALUE_MAP = Collections.unmodifiableMap(map);
        }

        QrcodeErrorCode(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }

        static QrcodeErrorCode fromValue(int value) {
            return VALUE_MAP.getOrDefault(value, ERROR_UNKNOWN);
        }
    }

    /** Array of detected QR codes. Null if an error occurred. */
    public final QrcodeResult[] qrcodeResults;
    /** Error code of the operation. */
    public final QrcodeErrorCode errorCode;

    private QrcodeResults(QrcodeResult[] qrcodeResults, QrcodeErrorCode errorCode) {
        this.qrcodeResults = qrcodeResults;
        this.errorCode = errorCode;
    }

    @Override
    public String toString() {
        return "QrcodeResults{" + "qrcodeResults=" + Arrays.toString(qrcodeResults) + ", errorCode=" + errorCode + '}';
    }

    static QrcodeResults parseResult(long result, int error) {
        return parseResult(result, error, NativeBridge.DEFAULT, ManagedLogRoute.RUNTIME);
    }

    static QrcodeResults parseResult(long result, int error, NativeBridge bridge) {
        return parseResult(result, error, bridge, ManagedLogRoute.RUNTIME);
    }

    static QrcodeResults parseResult(long result, int error, NativeBridge bridge, ManagedLogRoute logRoute) {
        return parseResult(result, error, bridge, logRoute, 0, 0);
    }

    static QrcodeResults parseResult(long result, int error, NativeBridge bridge, ManagedLogRoute logRoute,
                                     int originX, int originY) {
        ManagedLogRoute route = logRoute != null ? logRoute : ManagedLogRoute.RUNTIME;
        try {
            if (error != QrcodeErrorCode.OK.getValue()) {
                return fromError(QrcodeErrorCode.fromValue(error));
            }

            int size = bridge.getResultSize(result);
            error = bridge.getLastError();
            if (error != QrcodeErrorCode.OK.getValue()) {
                return fromError(QrcodeErrorCode.fromValue(error));
            }
            if (size < 0) {
                route.log(bridge, LogLevel.ERROR, QrcodeErrorCode.ERROR_INTERNAL, "QrcodeResults.parseResult",
                        "parseResult: invalid negative result size (" + size + ")");
                return fromError(QrcodeErrorCode.ERROR_INTERNAL);
            }

            QrcodeResult[] results = new QrcodeResult[size];
            for (int i = 0; i < size; ++i) {
                String text = bridge.getResultText(result, i);
                error = bridge.getLastError();
                if (error != QrcodeErrorCode.OK.getValue()) {
                    return fromError(QrcodeErrorCode.fromValue(error));
                }
                if (text == null) {
                    text = "";
                }

                float[][] points = bridge.getResultPoints(result, i);
                error = bridge.getLastError();
                if (error != QrcodeErrorCode.OK.getValue()) {
                    return fromError(QrcodeErrorCode.fromValue(error));
                }

                ResultPoint[] resultPoints;
                if (points != null) {
                    resultPoints = new ResultPoint[points.length];
                    for (int j = 0; j < points.length; ++j) {
                        float[] point = points[j];
                        ResultPoint resultPoint = new ResultPoint();
                        if (point != null && point.length > 0) {
                            resultPoint.x = point[0] + originX;
                        }
                        if (point != null && point.length > 1) {
                            resultPoint.y = point[1] + originY;
                        }
                        resultPoints[j] = resultPoint;
                    }
                } else {
                    resultPoints = new ResultPoint[0];
                }
                results[i] = new QrcodeResult(text, resultPoints);
            }

            return fromResults(results);
        } catch (Exception e) {
            route.log(bridge, LogLevel.ERROR, QrcodeErrorCode.ERROR_INTERNAL, "QrcodeResults.parseResult",
                    "parseResult failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return fromError(QrcodeErrorCode.ERROR_INTERNAL);
        }
    }

    static QrcodeResults fromResults(QrcodeResult[] results) {
        return new QrcodeResults(results, QrcodeErrorCode.OK);
    }

    static QrcodeResults fromError(QrcodeErrorCode errorCode) {
        return new QrcodeResults(null, errorCode);
    }
}
