public enum QrcodePixelFormat: Int32, Sendable, CaseIterable, Equatable {
    case gray = 0
    case rgb = 1
    case bgr = 2
    case rgba = 3
    case bgra = 4
    case argb = 5
    case abgr = 6

    var bytesPerPixel: Int {
        switch self {
        case .gray: return 1
        case .rgb, .bgr: return 3
        case .rgba, .bgra, .argb, .abgr: return 4
        }
    }
}
