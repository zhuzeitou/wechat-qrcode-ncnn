/// Native events already follow the detector's C++ route. Only Swift failures use this one.
struct ManagedLogRoute: Sendable {
    private let logger: QrcodeLogger?
    private let propagateToRuntime: Bool
    private let runtimeSink: ManagedLogSink

    init(options: QrcodeDetectorOptions = QrcodeDetectorOptions(), runtimeSink: ManagedLogSink = QrcodeLog.runtimeSink) {
        logger = options.logger
        propagateToRuntime = options.propagateToRuntime
        self.runtimeSink = runtimeSink
    }

    func emit(level: QrcodeLogLevel, error: QrcodeError, operation: String, message: String) {
        let event = QrcodeLogEvent(level: level, errorCode: error.rawCode, operation: operation, message: message)
        if let logger {
            logger.dispatchManaged(event)
            if !propagateToRuntime { return }
        }
        runtimeSink.dispatchManaged(event)
    }

    func diagnosed(_ error: QrcodeError, operation: String, message: String) -> QrcodeError {
        let level: QrcodeLogLevel = error == .invalidArgument || error == .invalidHandle ? .warn : .error
        emit(level: level, error: error, operation: operation, message: "\(operation): \(message)")
        return error
    }

    // Scope this only around Swift input preparation, not native status translation.
    func adapting<T>(_ operation: String, _ message: @autoclosure () -> String, _ body: () throws -> T) throws -> T {
        do { return try body() }
        catch let error as QrcodeError {
            throw diagnosed(error, operation: operation, message: message())
        }
    }
}
