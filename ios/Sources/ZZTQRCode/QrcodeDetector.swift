import Foundation

/// Reuse one detector for serial requests. Independent detectors can run in parallel.
public final class QrcodeDetector: @unchecked Sendable {
    let bridge: any NativeBridge
    let lifetime: DetectorLifetime
    let logRoute: ManagedLogRoute
    let executor = DetectorExecutor()
    private let onEnqueue: (@Sendable () -> Void)?

    public convenience init() throws {
        try self.init(options: QrcodeDetectorOptions())
    }

    public convenience init(options: QrcodeDetectorOptions) throws {
        try self.init(options: options, bridge: DefaultNativeBridge.shared)
    }

    init(options: QrcodeDetectorOptions = QrcodeDetectorOptions(), bridge: any NativeBridge,
         runtimeSink: ManagedLogSink = QrcodeLog.runtimeSink, onEnqueue: (@Sendable () -> Void)? = nil) throws {
        self.onEnqueue = onEnqueue
        logRoute = ManagedLogRoute(options: options, runtimeSink: runtimeSink)
        let borrowed = options.logger?.tryBorrowNativeHandle()
        guard options.logger == nil || borrowed != nil else {
            throw logRoute.diagnosed(.invalidHandle, operation: "QrcodeDetector.init", message: "logger is closed")
        }
        defer { options.logger?.endBorrowNativeHandle() }
        let (status, handle) = bridge.createDetector(logger: borrowed, propagateToRuntime: options.propagateToRuntime)
        if let error = QrcodeError(nativeStatus: status) {
            if let handle { _ = bridge.releaseDetector(handle) }
            throw error
        }
        guard let handle else {
            throw logRoute.diagnosed(.internalError, operation: "QrcodeDetector.init",
                                      message: "native bridge returned null detector handle")
        }
        self.bridge = bridge
        lifetime = DetectorLifetime(handle: handle, bridge: bridge)
    }

    public var isClosed: Bool { lifetime.isClosed }

    /// Reject new requests immediately. An active request releases the handle when it exits.
    public func close() { lifetime.close() }

    deinit { lifetime.close() }

    public func detectSync(data: Data) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(data:)"
        try validateData(data, operation: op)
        return try executor.runSync {
            try execute(operation: op) { self.decode(data, using: $0) }
        }
    }

    public func detectSync(fileURL: URL) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(fileURL:)"
        let path = try validatedPath(fileURL, operation: op)
        return try executor.runSync {
            try execute(operation: op) { bridge.detectAndDecodePath($0, path: path) }
        }
    }

    /// The pointer is borrowed only for this call. Stride is in bytes; zero means packed rows.
    /// Region coordinates are in the full image and use the top-left origin.
    public func detectSync(pixels: UnsafeRawBufferPointer, format: QrcodePixelFormat,
                           width: Int, height: Int, stride: Int = 0,
                           region: QrcodeRegion? = nil) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(pixels:)"
        let layout = try validatedLayout(format, width, height, stride, pixels.count, operation: op)
        try validateRegion(region, layout: layout, operation: op)
        return try executor.runSync {
            try decodePixels(pixels, layout: layout, operation: op, region: region)
        }
    }

    public func detectSync(pixels: Data, format: QrcodePixelFormat,
                           width: Int, height: Int, stride: Int = 0,
                           region: QrcodeRegion? = nil) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(pixels:)"
        let layout = try validatedLayout(format, width, height, stride, pixels.count, operation: op)
        try validateRegion(region, layout: layout, operation: op)
        return try executor.runSync {
            try decodePixelData(pixels, layout: layout, operation: op, region: region)
        }
    }

    /// Data uses copy-on-write. Keep bytesNoCopy storage valid and unmodified until this call returns.
    public func detect(data: Data) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let op = "QrcodeDetector.detect(data:)"
        try validateData(data, operation: op)
        return try await runAsync { cancelled in
            try self.execute(operation: op, isCancelled: cancelled) { self.decode(data, using: $0) }
        }
    }

    /// The file is read on the detector queue, not at submission time.
    public func detect(fileURL: URL) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let op = "QrcodeDetector.detect(fileURL:)"
        let path = try validatedPath(fileURL, operation: op)
        return try await runAsync { cancelled in
            try self.execute(operation: op, isCancelled: cancelled) { self.bridge.detectAndDecodePath($0, path: path) }
        }
    }

    /// Data uses copy-on-write. Keep bytesNoCopy storage valid and unmodified until this call returns.
    public func detect(pixels: Data, format: QrcodePixelFormat,
                       width: Int, height: Int, stride: Int = 0,
                       region: QrcodeRegion? = nil) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let op = "QrcodeDetector.detect(pixels:)"
        let layout = try validatedLayout(format, width, height, stride, pixels.count, operation: op)
        try validateRegion(region, layout: layout, operation: op)
        return try await runAsync { cancelled in
            try self.decodePixelData(pixels, layout: layout, operation: op, isCancelled: cancelled, region: region)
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
                onEnqueue?()
            }
        } onCancel: {
            pending.cancel()
        }
    }

    func execute(operation: String, isCancelled: () -> Bool = { false },
                 originX: Int = 0, originY: Int = 0,
                 _ detect: (NativeDetectorHandle) throws -> NativeDetection) throws -> [QrcodeResult] {
        guard let handle = lifetime.tryAcquireLease() else {
            throw logRoute.diagnosed(.invalidHandle, operation: operation, message: "detector is closed")
        }
        defer { lifetime.releaseLease() }
        if isCancelled() { throw CancellationError() }
        let (status, result) = try detect(handle)
        if isCancelled() {
            if let result { _ = bridge.releaseResult(result) }
            throw CancellationError()
        }
        return try ResultParser.parseAndRelease(status: status, result: result, bridge: bridge, logRoute: logRoute,
                                                originX: originX, originY: originY)
    }

    private func decode(_ data: Data, using handle: NativeDetectorHandle) -> NativeDetection {
        data.withUnsafeBytes { bytes in
            // validateData guarantees non-empty storage and an Int32 byte count.
            bridge.detectAndDecodeData(handle, data: bytes.bindMemory(to: UInt8.self).baseAddress!,
                                       length: Int32(bytes.count))
        }
    }

    func decodePixelData(_ data: Data, layout: PixelLayout, operation: String,
                         isCancelled: () -> Bool = { false },
                         originX: Int = 0, originY: Int = 0,
                         region: QrcodeRegion? = nil) throws -> [QrcodeResult] {
        try data.withUnsafeBytes {
            try decodePixels($0, layout: layout, operation: operation, isCancelled: isCancelled,
                             originX: originX, originY: originY, region: region)
        }
    }

    private func decodePixels(_ pixels: UnsafeRawBufferPointer, layout: PixelLayout, operation: String,
                              isCancelled: () -> Bool = { false },
                              originX: Int = 0, originY: Int = 0,
                              region: QrcodeRegion? = nil) throws -> [QrcodeResult] {
        guard let base = pixels.bindMemory(to: UInt8.self).baseAddress else {
            throw logRoute.diagnosed(.invalidArgument, operation: operation,
                                      message: layoutError(layout.width, layout.height, layout.nativeStride, pixels.count))
        }
        return try execute(operation: operation, isCancelled: isCancelled, originX: originX, originY: originY) {
            detectPixels(base, layout: layout, region: region, using: $0)
        }
    }

    func detectPixels(_ pixels: UnsafePointer<UInt8>, layout: PixelLayout,
                      region: QrcodeRegion? = nil,
                      using handle: NativeDetectorHandle) -> NativeDetection {
        bridge.detectAndDecodePixels(handle, pixels: pixels, format: layout.format, width: Int32(layout.width),
                                     height: Int32(layout.height), stride: Int32(layout.nativeStride),
                                     region: region)
    }

    func ensureOpen(operation: String) throws {
        if isClosed { throw logRoute.diagnosed(.invalidHandle, operation: operation, message: "detector is closed") }
    }

    private func validatedLayout(_ format: QrcodePixelFormat, _ width: Int, _ height: Int, _ stride: Int,
                                 _ byteCount: Int, operation: String) throws -> PixelLayout {
        try ensureOpen(operation: operation)
        return try logRoute.adapting(operation, layoutError(width, height, stride, byteCount)) {
            try PixelLayout(format: format, width: width, height: height, stride: stride, byteCount: byteCount)
        }
    }

    private func validateRegion(_ region: QrcodeRegion?, layout: PixelLayout, operation: String) throws {
        guard let region else { return }
        try logRoute.adapting(operation, "invalid roi (x=\(region.x), y=\(region.y), width=\(region.width), height=\(region.height))") {
            guard region.fits(imageWidth: layout.width, imageHeight: layout.height) else {
                throw QrcodeError.invalidArgument
            }
        }
    }

    private func layoutError(_ width: Int, _ height: Int, _ stride: Int, _ count: Int) -> String {
        "invalid pixel buffer layout (\(width)x\(height), stride=\(stride), bytes=\(count))"
    }

    private func validateData(_ data: Data, operation: String) throws {
        try ensureOpen(operation: operation)
        guard !data.isEmpty, data.count <= Int32.max else {
            throw logRoute.diagnosed(.invalidArgument, operation: operation,
                                      message: data.isEmpty ? "image data is empty" : "image data exceeds maximum supported length")
        }
    }

    private func validatedPath(_ fileURL: URL, operation: String) throws -> [UInt8] {
        try ensureOpen(operation: operation)
        // Foundation can leave %00 escaped in .path, indistinguishable there
        // from a literal "%00" filename. Check the encoded path, not the query.
        guard fileURL.isFileURL,
              let components = URLComponents(url: fileURL, resolvingAgainstBaseURL: true),
              !components.percentEncodedPath.contains("%00") else {
            throw logRoute.diagnosed(.invalidArgument, operation: operation, message: "invalid file URL")
        }
        let path = fileURL.path
        guard !path.isEmpty, !path.utf8.contains(0) else {
            throw logRoute.diagnosed(.invalidArgument, operation: operation, message: "invalid file URL")
        }
        var utf8 = Array(path.utf8)
        utf8.append(0)
        return utf8
    }
}
