import CoreGraphics

public struct QrcodeResult: Sendable, Equatable {
    public let text: String
    /// ZXing finder centers and optional alignment pattern, in image pixels.
    public let resultPoints: [CGPoint]

    public init(text: String, resultPoints: [CGPoint]) {
        self.text = text
        self.resultPoints = resultPoints
    }

    public var bottomLeft: CGPoint? { resultPoints.count >= 3 ? resultPoints[0] : nil }
    public var topLeft: CGPoint? { resultPoints.count >= 3 ? resultPoints[1] : nil }
    public var topRight: CGPoint? { resultPoints.count >= 3 ? resultPoints[2] : nil }
    public var alignmentPattern: CGPoint? { resultPoints.count >= 4 ? resultPoints[3] : nil }
}
