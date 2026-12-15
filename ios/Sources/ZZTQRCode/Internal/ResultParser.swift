import CoreGraphics

enum ResultParser {
    private static let operation = "ResultParser.parseAndRelease"

    static func parseAndRelease(status: Int32, result: NativeResultHandle?,
                                bridge: any NativeBridge,
                                logRoute: ManagedLogRoute = ManagedLogRoute(),
                                originX: Int = 0, originY: Int = 0) throws -> [QrcodeResult] {
        defer { if let result { _ = bridge.releaseResult(result) } }
        try check(status)
        guard let result else {
            throw contractViolation(
                logRoute,
                message: "ResultParser.parseAndRelease: native bridge returned null result handle"
            )
        }
        let count = bridge.getResultSize(result)
        try check(count.status)
        guard count.size >= 0 else {
            throw contractViolation(
                logRoute,
                message: "ResultParser.parseAndRelease: invalid negative result size (\(count.size))"
            )
        }

        return try (0..<count.size).map { index in
            let text = try readText(result, index: index, bridge: bridge, logRoute: logRoute)
            let points = try readPoints(result, index: index, bridge: bridge, logRoute: logRoute,
                                        originX: originX, originY: originY)
            return QrcodeResult(text: text, resultPoints: points)
        }
    }

    private static func check(_ status: Int32) throws {
        if let error = QrcodeError(nativeStatus: status) { throw error }
    }

    private static func contractViolation(
        _ logRoute: ManagedLogRoute,
        message: @autoclosure () -> String
    ) -> QrcodeError {
        logRoute.emit(
            level: .error,
            error: .internalError,
            operation: operation,
            message: message()
        )
        return .internalError
    }

    private static func readText(_ result: NativeResultHandle, index: Int32,
                                 bridge: any NativeBridge,
                                 logRoute: ManagedLogRoute) throws -> String {
        try readBuffer(
            emptyCount: 1,
            emptyValue: "",
            defaultElement: 0 as UInt8,
            logRoute: logRoute,
            violationMessage: "ResultParser.parseAndRelease: invalid result text buffer size",
            isValidCount: { $0 >= 1 },
            query: { bridge.getResultText(result, index: index, buffer: $0, bufferSize: &$1) }
        ) { bytes, written in
            // Only the final NUL is a terminator. Embedded zero bytes are payload.
            String(decoding: bytes.prefix(written - 1), as: UTF8.self)
        }
    }

    private static func readPoints(_ result: NativeResultHandle, index: Int32,
                                   bridge: any NativeBridge,
                                   logRoute: ManagedLogRoute,
                                   originX: Int, originY: Int) throws -> [CGPoint] {
        try readBuffer(
            emptyCount: 0,
            emptyValue: [],
            defaultElement: 0 as Float,
            logRoute: logRoute,
            violationMessage: "ResultParser.parseAndRelease: invalid result points count",
            isValidCount: { $0 >= 0 && $0.isMultiple(of: 2) },
            query: { bridge.getResultPoints(result, index: index, buffer: $0, bufferSize: &$1) }
        ) { floats, written in
            stride(from: 0, to: written, by: 2).map {
                CGPoint(x: CGFloat(floats[$0]) + CGFloat(originX),
                        y: CGFloat(floats[$0 + 1]) + CGFloat(originY))
            }
        }
    }

    private static func readBuffer<Element, Output>(
        emptyCount: Int32,
        emptyValue: @autoclosure () -> Output,
        defaultElement: Element,
        logRoute: ManagedLogRoute,
        violationMessage: @autoclosure () -> String,
        isValidCount: (Int32) -> Bool,
        query: (UnsafeMutablePointer<Element>?, inout Int32) -> Int32,
        decode: ([Element], Int) -> Output
    ) throws -> Output {
        var size: Int32 = 0
        try check(query(nil, &size))
        guard isValidCount(size) else {
            throw contractViolation(logRoute, message: violationMessage())
        }
        if size == emptyCount { return emptyValue() }

        var buffer = [Element](repeating: defaultElement, count: Int(size))
        var written = size
        let status = buffer.withUnsafeMutableBufferPointer { ptr in
            query(ptr.baseAddress, &written)
        }
        try check(status)
        guard isValidCount(written), written <= size else {
            throw contractViolation(logRoute, message: violationMessage())
        }
        return decode(buffer, Int(written))
    }
}
