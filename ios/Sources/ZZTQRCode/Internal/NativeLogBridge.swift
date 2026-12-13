import zzt_qrcode

struct NativeLoggerHandle: Hashable, @unchecked Sendable {
    let rawValue: OpaquePointer
}

typealias NativeLogSinkID = UInt64
typealias NativeSinkRegistration = (status: Int32, sinkID: NativeLogSinkID)

protocol NativeLogSinkTarget: AnyObject, Sendable {
    func receiveNativeLog(_ event: QrcodeLogEvent, lifetimeToken: UInt64)
    func nativeLogSinkDidDestroy(lifetimeToken: UInt64)
}

protocol NativeLogBridge: Sendable {
    func addRuntimeLogSink(target: any NativeLogSinkTarget, lifetimeToken: UInt64,
                           minLevel: QrcodeLogLevel) -> NativeSinkRegistration
    func removeRuntimeLogSink(_ sinkID: NativeLogSinkID) -> Int32
    func setRuntimeLogSinkLevel(_ sinkID: NativeLogSinkID, minLevel: QrcodeLogLevel) -> Int32
    func createLogger() -> (status: Int32, handle: NativeLoggerHandle?)
    func releaseLogger(_ handle: NativeLoggerHandle) -> Int32
    func addLoggerLogSink(_ logger: NativeLoggerHandle, target: any NativeLogSinkTarget,
                          lifetimeToken: UInt64, minLevel: QrcodeLogLevel) -> NativeSinkRegistration
    func removeLoggerLogSink(_ logger: NativeLoggerHandle, sinkID: NativeLogSinkID) -> Int32
    func setLoggerLogSinkLevel(_ logger: NativeLoggerHandle, sinkID: NativeLogSinkID,
                               minLevel: QrcodeLogLevel) -> Int32
}

private final class LogCallbackContext: Sendable {
    let target: any NativeLogSinkTarget
    let lifetimeToken: UInt64

    init(target: any NativeLogSinkTarget, lifetimeToken: UInt64) {
        self.target = target
        self.lifetimeToken = lifetimeToken
    }
}

private func nativeLogEventTrampoline(_ pointer: UnsafePointer<zzt_qrcode_log_event_t>?,
                                      _ userData: UnsafeMutableRawPointer?) {
    guard let userData, let event = DefaultNativeLogBridge.decodeNativeEvent(pointer) else { return }
    let context = Unmanaged<LogCallbackContext>.fromOpaque(userData).takeUnretainedValue()
    context.target.receiveNativeLog(event, lifetimeToken: context.lifetimeToken)
}

private func nativeLogDestroyTrampoline(_ userData: UnsafeMutableRawPointer?) {
    guard let userData else { return }
    let context = Unmanaged<LogCallbackContext>.fromOpaque(userData).takeRetainedValue()
    context.target.nativeLogSinkDidDestroy(lifetimeToken: context.lifetimeToken)
}

private extension QrcodeLogLevel {
    var native: zzt_qrcode_log_level_t {
        switch self {
        case .verbose: return ZZT_QRCODE_LOG_LEVEL_VERBOSE
        case .debug: return ZZT_QRCODE_LOG_LEVEL_DEBUG
        case .info: return ZZT_QRCODE_LOG_LEVEL_INFO
        case .warn: return ZZT_QRCODE_LOG_LEVEL_WARN
        case .error: return ZZT_QRCODE_LOG_LEVEL_ERROR
        }
    }
}

struct DefaultNativeLogBridge: NativeLogBridge {
    static let shared = DefaultNativeLogBridge()

    static func decodeNativeEvent(_ pointer: UnsafePointer<zzt_qrcode_log_event_t>?) -> QrcodeLogEvent? {
        guard let pointer, pointer.pointee.struct_size >= MemoryLayout<zzt_qrcode_log_event_t>.size else { return nil }
        let raw = pointer.pointee
        guard let level = QrcodeLogLevel(rawValue: raw.level) else { return nil }
        func copy(_ source: UnsafePointer<CChar>?, length: UInt32) -> String {
            guard let source, length > 0 else { return "" }
            return source.withMemoryRebound(to: UInt8.self, capacity: Int(length)) {
                QrcodeLogEvent.decodeUTF8($0, count: Int(length))
            }
        }
        return QrcodeLogEvent(level: level, errorCode: raw.error_code,
                              operation: copy(raw.operation, length: raw.operation_len),
                              message: copy(raw.message, length: raw.message_len),
                              detectorID: raw.detector_id, resultID: raw.result_id)
    }

    private func registerSink(target: any NativeLogSinkTarget, lifetimeToken: UInt64, minLevel: QrcodeLogLevel,
                              install: (UnsafePointer<zzt_qrcode_log_sink_options_t>,
                                        UnsafeMutablePointer<NativeLogSinkID>) -> zzt_qrcode_error_t) -> NativeSinkRegistration {
        let retained = Unmanaged.passRetained(LogCallbackContext(target: target, lifetimeToken: lifetimeToken))
        var options = zzt_qrcode_log_sink_options_t(
            struct_size: UInt32(MemoryLayout<zzt_qrcode_log_sink_options_t>.size),
            callback: nativeLogEventTrampoline, user_data: retained.toOpaque(),
            destroy_user_data: nativeLogDestroyTrampoline, min_level: minLevel.rawValue
        )
        var id: NativeLogSinkID = 0
        let status = install(&options, &id)
        // Only successful registration transfers the retain to destroy_user_data.
        guard status == ZZT_QRCODE_OK, id != 0 else {
            retained.release()
            return (status == ZZT_QRCODE_OK ? QrcodeError.internalError.rawCode : Int32(status.rawValue), 0)
        }
        return (0, id)
    }

    func addRuntimeLogSink(target: any NativeLogSinkTarget, lifetimeToken: UInt64,
                           minLevel: QrcodeLogLevel) -> NativeSinkRegistration {
        registerSink(target: target, lifetimeToken: lifetimeToken, minLevel: minLevel) {
            zzt_qrcode_add_runtime_log_sink($0, $1)
        }
    }

    func removeRuntimeLogSink(_ sinkID: NativeLogSinkID) -> Int32 {
        Int32(zzt_qrcode_remove_runtime_log_sink(sinkID).rawValue)
    }

    func setRuntimeLogSinkLevel(_ sinkID: NativeLogSinkID, minLevel: QrcodeLogLevel) -> Int32 {
        Int32(zzt_qrcode_set_runtime_log_sink_level(sinkID, minLevel.native).rawValue)
    }

    func createLogger() -> (status: Int32, handle: NativeLoggerHandle?) {
        var raw: OpaquePointer?
        let status = zzt_qrcode_create_logger(&raw)
        return (Int32(status.rawValue), raw.map(NativeLoggerHandle.init))
    }

    func releaseLogger(_ handle: NativeLoggerHandle) -> Int32 {
        Int32(zzt_qrcode_release_logger(handle.rawValue).rawValue)
    }

    func addLoggerLogSink(_ logger: NativeLoggerHandle, target: any NativeLogSinkTarget,
                          lifetimeToken: UInt64, minLevel: QrcodeLogLevel) -> NativeSinkRegistration {
        registerSink(target: target, lifetimeToken: lifetimeToken, minLevel: minLevel) {
            zzt_qrcode_logger_add_sink(logger.rawValue, $0, $1)
        }
    }

    func removeLoggerLogSink(_ logger: NativeLoggerHandle, sinkID: NativeLogSinkID) -> Int32 {
        Int32(zzt_qrcode_logger_remove_sink(logger.rawValue, sinkID).rawValue)
    }

    func setLoggerLogSinkLevel(_ logger: NativeLoggerHandle, sinkID: NativeLogSinkID,
                               minLevel: QrcodeLogLevel) -> Int32 {
        Int32(zzt_qrcode_logger_set_sink_level(logger.rawValue, sinkID, minLevel.native).rawValue)
    }
}
