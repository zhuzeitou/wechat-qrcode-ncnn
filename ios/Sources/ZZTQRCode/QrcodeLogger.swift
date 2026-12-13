/// Caller-owned log destination. Detectors can share it and never close it.
public final class QrcodeLogger: Sendable {
    private let lifetime: LoggerLifetime
    private let sink: ManagedLogSink

    public convenience init(minimumLevel: QrcodeLogLevel = .warn) throws {
        try self.init(minimumLevel: minimumLevel, bridge: DefaultNativeLogBridge.shared)
    }

    init(minimumLevel: QrcodeLogLevel = .warn, bridge: any NativeLogBridge,
         dispatcher: any MainActorDispatcher = DefaultMainActorDispatcher.shared) throws {
        let (status, handle) = bridge.createLogger()
        if let error = QrcodeError(nativeStatus: status) {
            if let handle { _ = bridge.releaseLogger(handle) }
            throw error
        }
        guard let handle else { throw QrcodeError.internalError }
        let lifetime = LoggerLifetime(handle: handle, bridge: bridge)
        self.lifetime = lifetime
        sink = ManagedLogSink(backend: LoggerSinkBackend(lifetime: lifetime, bridge: bridge),
                              dispatcher: dispatcher, minimumLevel: minimumLevel) { closed in
            if closed { lifetime.markSinkQuiesced() }
        }
    }

    public var isClosed: Bool { lifetime.isClosed }
    public var minimumLevel: QrcodeLogLevel { sink.minimumLevel }

    public func setMinimumLevel(_ level: QrcodeLogLevel) throws { try sink.setMinimumLevel(level) }

    /// Retain the token. Handlers run synchronously on emitting threads and may overlap.
    public func subscribe(_ handler: @escaping @Sendable (QrcodeLogEvent) -> Void) throws -> QrcodeLogSubscription {
        try sink.subscribe(handler)
    }

    public func subscribeOnMainActor(
        _ handler: @escaping @MainActor @Sendable (QrcodeLogEvent) -> Void
    ) throws -> QrcodeLogSubscription {
        try sink.subscribeOnMainActor(handler)
    }

    /// Silence this destination without stopping detectors or changing propagation.
    public func close() {
        if lifetime.beginClose() { sink.close() }
    }

    deinit { close() }

    func tryBorrowNativeHandle() -> NativeLoggerHandle? { lifetime.tryBorrowHandle() }
    func endBorrowNativeHandle() { lifetime.endBorrow() }
    func dispatchManaged(_ event: QrcodeLogEvent) { sink.dispatchManaged(event) }
    var isQuiescedForTesting: Bool { sink.isQuiesced }
}
