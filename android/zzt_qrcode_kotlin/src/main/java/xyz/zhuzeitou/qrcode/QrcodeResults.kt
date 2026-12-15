package xyz.zhuzeitou.qrcode

/**
 * QR Code detection results.
 *
 * Contains the list of detected QR codes and the error code if any.
 *
 * @property qrcodeResults Array of detected QR codes. Null if an error occurred.
 * @property errorCode Error code of the operation.
 */
class QrcodeResults private constructor(
    val qrcodeResults: Array<QrcodeResult>?, val errorCode: QrcodeErrorCode
) {
    /**
     * Point coordinates of the QR code position.
     *
     * @property x X coordinate.
     * @property y Y coordinate.
     */
    class ResultPoint internal constructor(
        val x: Float = 0f, val y: Float = 0f
    ) {
        override fun toString(): String {
            return "ResultPoint{x=$x, y=$y}"
        }
    }

    /**
     * Single QR Code result.
     *
     * @property text Decoded text content.
     * @property resultPoints ZXing localization points of the QR code ([bottomLeft, topLeft, topRight], plus optional [alignmentPattern] for Version >= 2).
     */
    class QrcodeResult internal constructor(
        val text: String, val resultPoints: Array<ResultPoint>
    ) {
        override fun toString(): String {
            return "QRCodeResult{text='$text', resultPoints=${resultPoints.contentToString()}}"
        }
    }

    /**
     * Error codes for QR code detection.
     */
    enum class QrcodeErrorCode(val value: Int) {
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
        ERROR_UNKNOWN(Int.MIN_VALUE);

        companion object {
            private val VALUE_MAP: Map<Int, QrcodeErrorCode> =
                entries.filter { it != ERROR_UNKNOWN }.associateBy({ it.value }, { it })

            internal fun fromValue(value: Int): QrcodeErrorCode {
                return VALUE_MAP[value] ?: ERROR_UNKNOWN
            }
        }
    }

    override fun toString(): String {
        return "QrcodeResults{qrcodeResults=${qrcodeResults.contentToString()}, errorCode=$errorCode}"
    }

    companion object {
        @JvmStatic
        internal fun parseResult(result: Long, error: Int): QrcodeResults {
            return parseResult(result, error, DefaultNativeBridge, ManagedLogRoute.RUNTIME_ONLY)
        }

        internal fun parseResult(
            result: Long,
            error: Int,
            bridge: NativeBridge,
            logRoute: ManagedLogRoute = ManagedLogRoute.RUNTIME_ONLY
        ): QrcodeResults = parseResult(result, error, bridge, logRoute, 0, 0)

        /**
         * Parses a native result, translating every point by ([originX], [originY]).
         *
         * Region decodes pass the region origin; full-frame decodes pass `0, 0`. Translation
         * happens exactly once here while constructing the points, so repeated result reads do
         * not accumulate offsets.
         */
        internal fun parseResult(
            result: Long,
            error: Int,
            bridge: NativeBridge,
            logRoute: ManagedLogRoute,
            originX: Int,
            originY: Int
        ): QrcodeResults {
            var currentError = error
            try {
                if (currentError != QrcodeErrorCode.OK.value) {
                    return fromError(QrcodeErrorCode.fromValue(currentError))
                }

                val size = bridge.getResultSize(result)
                currentError = bridge.getLastError()
                if (currentError != QrcodeErrorCode.OK.value) {
                    return fromError(QrcodeErrorCode.fromValue(currentError))
                }
                if (size < 0) {
                    logRoute.log(
                        bridge,
                        LogLevel.ERROR,
                        QrcodeErrorCode.ERROR_INTERNAL,
                        "QrcodeResults.parseResult",
                        "parseResult: invalid negative result size ($size)"
                    )
                    return fromError(QrcodeErrorCode.ERROR_INTERNAL)
                }

                val results = if (size == 0) {
                    emptyArray()
                } else {
                    Array(size) { i ->
                        val text = bridge.getResultText(result, i) ?: ""
                        currentError = bridge.getLastError()
                        if (currentError != QrcodeErrorCode.OK.value) {
                            return fromError(QrcodeErrorCode.fromValue(currentError))
                        }

                        val points: Array<FloatArray>? = bridge.getResultPoints(result, i)
                        currentError = bridge.getLastError()
                        if (currentError != QrcodeErrorCode.OK.value) {
                            return fromError(QrcodeErrorCode.fromValue(currentError))
                        }

                        val resultPoints = if (points != null) {
                            Array(points.size) { idx ->
                                val point: FloatArray? = points[idx]
                                val x = if (point != null && point.isNotEmpty()) point[0] else 0f
                                val y = if (point != null && point.size > 1) point[1] else 0f
                                ResultPoint(x + originX, y + originY)
                            }
                        } else {
                            emptyArray()
                        }
                        QrcodeResult(text, resultPoints)
                    }
                }

                return fromResult(results)
            } catch (e: Exception) {
                logRoute.log(
                    bridge,
                    LogLevel.ERROR,
                    QrcodeErrorCode.ERROR_INTERNAL,
                    "QrcodeResults.parseResult",
                    "parseResult failed: ${e.javaClass.simpleName}: ${e.message}"
                )
                return fromError(QrcodeErrorCode.ERROR_INTERNAL)
            }
        }

        @JvmStatic
        internal fun fromResult(result: Array<QrcodeResult>): QrcodeResults {
            return QrcodeResults(result, QrcodeErrorCode.OK)
        }

        @JvmStatic
        internal fun fromError(errorCode: QrcodeErrorCode): QrcodeResults {
            return QrcodeResults(null, errorCode)
        }
    }
}
