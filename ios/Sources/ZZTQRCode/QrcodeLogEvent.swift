/// An owned snapshot. IDs are diagnostic identifiers, not handles; zero means unassociated.
public struct QrcodeLogEvent: Sendable, Equatable {
    public let level: QrcodeLogLevel
    public let errorCode: Int32
    public let operation: String
    public let message: String
    public let detectorID: UInt64
    public let resultID: UInt64

    /// Status is independent of severity: a warning can describe a successful fallback.
    public var error: QrcodeError? { QrcodeError(nativeStatus: errorCode) }

    public init(level: QrcodeLogLevel, errorCode: Int32, operation: String,
                message: String, detectorID: UInt64 = 0, resultID: UInt64 = 0) {
        self.level = level
        self.errorCode = errorCode
        self.operation = operation
        self.message = message
        self.detectorID = detectorID
        self.resultID = resultID
    }

    static func decodeUTF8(_ bytes: UnsafePointer<UInt8>?, count: Int) -> String {
        guard let bytes, count > 0 else { return "" }
        return String(decoding: UnsafeBufferPointer(start: bytes, count: count), as: UTF8.self)
    }
}
