import Foundation

public enum QrcodeError: Error, LocalizedError, Sendable, Equatable {
    case invalidHandle
    case invalidIndex
    case bufferTooSmall
    case decodeFailed
    case invalidArgument
    case outOfMemory
    case internalError
    case unknown(Int32)

    init?(nativeStatus: Int32) {
        switch nativeStatus {
        case 0: return nil
        case -1: self = .invalidHandle
        case -2: self = .invalidIndex
        case -3: self = .bufferTooSmall
        case -4: self = .decodeFailed
        case -5: self = .invalidArgument
        case -6: self = .outOfMemory
        case -7: self = .internalError
        default: self = .unknown(nativeStatus)
        }
    }

    public var rawCode: Int32 {
        switch self {
        case .invalidHandle: return -1
        case .invalidIndex: return -2
        case .bufferTooSmall: return -3
        case .decodeFailed: return -4
        case .invalidArgument: return -5
        case .outOfMemory: return -6
        case .internalError: return -7
        case .unknown(let code): return code
        }
    }

    public var errorDescription: String? {
        switch self {
        case .invalidHandle: return "The detector or result handle is closed or invalid."
        case .invalidIndex: return "The result index is out of range."
        case .bufferTooSmall: return "The output buffer is too small."
        case .decodeFailed: return "The image could not be read or decoded."
        case .invalidArgument: return "An input argument is invalid."
        case .outOfMemory: return "Not enough memory to complete the operation."
        case .internalError: return "An internal QR code detection error occurred."
        case .unknown(let code): return "Unknown QR code error (\(code))."
        }
    }
}
