import Foundation

/// Reuse one detector for serial requests. Independent detectors can run in parallel.
public final class QrcodeDetector: @unchecked Sendable {
    let bridge: any NativeBridge
    let lifetime: DetectorLifetime
    let executor = DetectorExecutor()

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

    /// Data uses copy-on-write. Keep bytesNoCopy storage valid and unmodified until this call returns.
    public func detect(data: Data) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        try validateData(data)
        return try await runAsync { cancelled in
            try self.execute(isCancelled: cancelled) { self.decode(data, using: $0) }
        }
    }

    /// The file is read on the detector queue, not at submission time.
    public func detect(fileURL: URL) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let path = try validatedPath(fileURL)
        return try await runAsync { cancelled in
            try self.execute(isCancelled: cancelled) { self.bridge.detectAndDecodePath($0, path: path) }
        }
    }

    /// Data uses copy-on-write. Keep bytesNoCopy storage valid and unmodified until this call returns.
    public func detect(pixels: Data, format: QrcodePixelFormat,
                       width: Int, height: Int, stride: Int = 0) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        try validatePixelBuffer(byteCount: pixels.count, format: format, width: width, height: height, stride: stride)
        return try await runAsync { cancelled in
            try pixels.withUnsafeBytes {
                try self.decodePixels($0, format: format, width: width, height: height,
                                      stride: stride, isCancelled: cancelled)
            }
        }
    }

    func runAsync(_ work: @escaping PendingAsyncWork.Operation) async throws -> [QrcodeResult] {
        let pending = PendingAsyncWork(work)
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard pending.attachAndShouldEnqueue(continuation) else { return }
                executor.enqueue {
                    let result: Result<[QrcodeResult], Error>? = {
                        guard let operation = pending.beginExecution() else { return nil }
                        return Result { try operation { pending.isCancelled } }
                    }()
                    if let result { pending.finish(with: result) }
                }
            }
        } onCancel: {
            pending.cancel()
        }
    }

    func execute(isCancelled: () -> Bool = { false },
                 _ detect: (NativeDetectorHandle) throws -> NativeDetection) throws -> [QrcodeResult] {
        guard let handle = lifetime.tryAcquireLease() else { throw QrcodeError.invalidHandle }
        defer { lifetime.releaseLease() }
        if isCancelled() { throw CancellationError() }
        let (status, result) = try detect(handle)
        if isCancelled() {
            if let result { _ = bridge.releaseResult(result) }
            throw CancellationError()
        }
        return try ResultParser.parseAndRelease(status: status, result: result, bridge: bridge)
    }

    private func decode(_ data: Data, using handle: NativeDetectorHandle) -> NativeDetection {
        data.withUnsafeBytes { bytes in
            // validateData guarantees non-empty storage and an Int32 byte count.
            bridge.detectAndDecodeData(handle, data: bytes.bindMemory(to: UInt8.self).baseAddress!,
                                       length: Int32(bytes.count))
        }
    }

    func decodePixels(_ pixels: UnsafeRawBufferPointer, format: QrcodePixelFormat,
                              width: Int, height: Int, stride: Int,
                              isCancelled: () -> Bool = { false }) throws -> [QrcodeResult] {
        guard let base = pixels.bindMemory(to: UInt8.self).baseAddress else { throw QrcodeError.invalidArgument }
        return try execute(isCancelled: isCancelled) {
            bridge.detectAndDecodePixels($0, pixels: base, format: format, width: Int32(width),
                                         height: Int32(height), stride: Int32(stride))
        }
    }

    func ensureOpen() throws {
        guard !isClosed else { throw QrcodeError.invalidHandle }
    }

    private func validateData(_ data: Data) throws {
        try ensureOpen()
        guard !data.isEmpty, data.count <= Int32.max else { throw QrcodeError.invalidArgument }
    }

    private func validatedPath(_ fileURL: URL) throws -> [UInt8] {
        try ensureOpen()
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
