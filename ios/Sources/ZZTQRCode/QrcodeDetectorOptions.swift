public struct QrcodeDetectorOptions: Sendable {
    /// Without a custom logger, events go to the runtime exactly once.
    public let logger: QrcodeLogger?
    /// Also deliver to the runtime after the custom logger, with independent filtering.
    public let propagateToRuntime: Bool

    public init(logger: QrcodeLogger? = nil, propagateToRuntime: Bool = false) {
        self.logger = logger
        self.propagateToRuntime = propagateToRuntime
    }
}
