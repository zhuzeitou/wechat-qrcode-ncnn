import Foundation

/// Reuse one detector for serial requests. Independent detectors can run in parallel.
public final class QrcodeDetector: @unchecked Sendable {
    private let bridge: any NativeBridge
    private let lifetime: DetectorLifetime
    private let executor = DetectorExecutor()

    public convenience init() throws {
        try self.init(bridge: DefaultNativeBridge.shared)
    }

    init(bridge: any NativeBridge) throws {
        let (status, handle) = bridge.createDetector()
        if let error = QrcodeError(nativeStatus: status) {
            if let handle { _ = bridge.releaseDetector(handle) }
            throw error
        }
        guard let handle else { throw QrcodeError.internalError }
        self.bridge = bridge
        lifetime = DetectorLifetime(handle: handle, bridge: bridge)
    }

    public var isClosed: Bool { lifetime.isClosed }

    /// Reject new requests immediately. An active request releases the handle when it exits.
    public func close() { lifetime.close() }

    deinit { lifetime.close() }

    public func detectSync(data: Data) throws -> [QrcodeResult] {
        try validateData(data)
        return try executor.runSync {
            try execute { self.decode(data, using: $0) }
        }
    }

    public func detectSync(fileURL: URL) throws -> [QrcodeResult] {
        let path = try validatedPath(fileURL)
        return try executor.runSync {
            try execute { bridge.detectAndDecodePath($0, path: path) }
        }
    }

    /// The pointer is borrowed only for this call. Stride is in bytes; zero means packed rows.
    public func detectSync(pixels: UnsafeRawBufferPointer, format: QrcodePixelFormat,
                           width: Int, height: Int, stride: Int = 0) throws -> [QrcodeResult] {
        try validatePixelBuffer(byteCount: pixels.count, format: format, width: width, height: height, stride: stride)
        return try executor.runSync {
            try decodePixels(pixels, format: format, width: width, height: height, stride: stride)
        }
    }

    public func detectSync(pixels: Data, format: QrcodePixelFormat,
                           width: Int, height: Int, stride: Int = 0) throws -> [QrcodeResult] {
        try validatePixelBuffer(byteCount: pixels.count, format: format, width: width, height: height, stride: stride)
        return try executor.runSync {
            try pixels.withUnsafeBytes {
                try decodePixels($0, format: format, width: width, height: height, stride: stride)
            }
        }
    }

    private func execute(_ detect: (NativeDetectorHandle) -> NativeDetection) throws -> [QrcodeResult] {
        guard let handle = lifetime.tryAcquireLease() else { throw QrcodeError.invalidHandle }
        defer { lifetime.releaseLease() }
        let (status, result) = detect(handle)
        return try ResultParser.parseAndRelease(status: status, result: result, bridge: bridge)
    }

    private func decode(_ data: Data, using handle: NativeDetectorHandle) -> NativeDetection {
        data.withUnsafeBytes { bytes in
            // validateData guarantees non-empty storage and an Int32 byte count.
            bridge.detectAndDecodeData(handle, data: bytes.bindMemory(to: UInt8.self).baseAddress!,
                                       length: Int32(bytes.count))
        }
    }

    private func decodePixels(_ pixels: UnsafeRawBufferPointer, format: QrcodePixelFormat,
                              width: Int, height: Int, stride: Int) throws -> [QrcodeResult] {
        guard let base = pixels.bindMemory(to: UInt8.self).baseAddress else { throw QrcodeError.invalidArgument }
        return try execute {
            bridge.detectAndDecodePixels($0, pixels: base, format: format, width: Int32(width),
                                         height: Int32(height), stride: Int32(stride))
        }
    }

    private func validateData(_ data: Data) throws {
        guard !isClosed else { throw QrcodeError.invalidHandle }
        guard !data.isEmpty, data.count <= Int32.max else { throw QrcodeError.invalidArgument }
    }

    private func validatedPath(_ fileURL: URL) throws -> [UInt8] {
        guard !isClosed else { throw QrcodeError.invalidHandle }
        // Foundation can leave %00 escaped in .path, indistinguishable there
        // from a literal "%00" filename. Check the encoded path, not the query.
        guard fileURL.isFileURL,
              let components = URLComponents(url: fileURL, resolvingAgainstBaseURL: true),
              !components.percentEncodedPath.contains("%00") else { throw QrcodeError.invalidArgument }
        let path = fileURL.path
        guard !path.isEmpty, !path.utf8.contains(0) else { throw QrcodeError.invalidArgument }
        var utf8 = Array(path.utf8)
        utf8.append(0)
        return utf8
    }

    private func validatePixelBuffer(byteCount: Int, format: QrcodePixelFormat,
                                     width: Int, height: Int, stride: Int) throws {
        guard !isClosed else { throw QrcodeError.invalidHandle }
        guard width > 0, width <= Int32.max, height > 0, height <= Int32.max,
              stride >= 0, stride <= Int32.max else { throw QrcodeError.invalidArgument }
        let (row, rowOverflow) = width.multipliedReportingOverflow(by: format.bytesPerPixel)
        guard !rowOverflow, row > 0, stride == 0 || stride >= row else { throw QrcodeError.invalidArgument }
        // Only the first height - 1 rows need padding.
        let (prefix, prefixOverflow) = (stride == 0 ? row : stride).multipliedReportingOverflow(by: height - 1)
        let (required, overflow) = prefix.addingReportingOverflow(row)
        guard !prefixOverflow, !overflow, byteCount >= required else { throw QrcodeError.invalidArgument }
    }
}
