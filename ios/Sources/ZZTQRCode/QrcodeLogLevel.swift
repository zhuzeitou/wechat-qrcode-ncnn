public enum QrcodeLogLevel: Int32, Sendable, CaseIterable, Comparable, Hashable {
    case verbose = 0
    case debug = 1
    case info = 2
    case warn = 3
    case error = 4

    public static func < (lhs: Self, rhs: Self) -> Bool {
        lhs.rawValue < rhs.rawValue
    }
}
