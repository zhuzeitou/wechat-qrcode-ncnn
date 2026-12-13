import CoreGraphics

enum ResultParser {
    static func parseAndRelease(status: Int32, result: NativeResultHandle?,
                                bridge: any NativeBridge) throws -> [QrcodeResult] {
        defer { if let result { _ = bridge.releaseResult(result) } }
        try check(status)
        guard let result else { throw QrcodeError.internalError }
        let count = bridge.getResultSize(result)
        try check(count.status)
        guard count.size >= 0 else { throw QrcodeError.internalError }

        return try (0..<count.size).map { index in
            let text = try readText(result, index: index, bridge: bridge)
            let points = try readPoints(result, index: index, bridge: bridge)
            return QrcodeResult(text: text, resultPoints: points)
        }
    }

    private static func check(_ status: Int32) throws {
        if let error = QrcodeError(nativeStatus: status) { throw error }
    }

    private static func readText(_ result: NativeResultHandle, index: Int32,
                                 bridge: any NativeBridge) throws -> String {
        var size: Int32 = 0
        try check(bridge.getResultText(result, index: index, buffer: nil, bufferSize: &size))
        guard size >= 1 else { throw QrcodeError.internalError }
        if size == 1 { return "" }

        var bytes = [UInt8](repeating: 0, count: Int(size))
        var written = size
        try check(bridge.getResultText(result, index: index, buffer: &bytes, bufferSize: &written))
        guard written >= 1, written <= size else { throw QrcodeError.internalError }
        // Only the final NUL is a terminator. Embedded zero bytes are payload.
        return String(decoding: bytes.prefix(Int(written - 1)), as: UTF8.self)
    }

    private static func readPoints(_ result: NativeResultHandle, index: Int32,
                                   bridge: any NativeBridge) throws -> [CGPoint] {
        var size: Int32 = 0
        try check(bridge.getResultPoints(result, index: index, buffer: nil, bufferSize: &size))
        guard size >= 0, size.isMultiple(of: 2) else { throw QrcodeError.internalError }
        if size == 0 { return [] }

        var floats = [Float](repeating: 0, count: Int(size))
        var written = size
        try check(bridge.getResultPoints(result, index: index, buffer: &floats, bufferSize: &written))
        guard written >= 0, written <= size, written.isMultiple(of: 2) else {
            throw QrcodeError.internalError
        }
        return stride(from: 0, to: Int(written), by: 2).map {
            CGPoint(x: CGFloat(floats[$0]), y: CGFloat(floats[$0 + 1]))
        }
    }
}
