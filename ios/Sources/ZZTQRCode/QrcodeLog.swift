/// Process-wide logging. No native sink is installed until the first subscription.
public enum QrcodeLog {
    static let runtimeSink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: DefaultNativeLogBridge.shared))

    public static var minimumLevel: QrcodeLogLevel { runtimeSink.minimumLevel }

    public static func setMinimumLevel(_ level: QrcodeLogLevel) throws {
        try runtimeSink.setMinimumLevel(level)
    }

    /// Retain the token. Handlers run synchronously on emitting threads and may overlap.
    public static func subscribe(
        _ handler: @escaping @Sendable (QrcodeLogEvent) -> Void
    ) throws -> QrcodeLogSubscription {
        try runtimeSink.subscribe(handler)
    }

    /// Always delivered asynchronously. Cancellation drops queued events for this token.
    public static func subscribeOnMainActor(
        _ handler: @escaping @MainActor @Sendable (QrcodeLogEvent) -> Void
    ) throws -> QrcodeLogSubscription {
        try runtimeSink.subscribeOnMainActor(handler)
    }
}
