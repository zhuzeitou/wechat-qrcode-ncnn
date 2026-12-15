import Foundation

/// Half-open rectangle in full-image pixels, measured from the top left.
public struct QrcodeRegion: Sendable, Equatable {
    public let x: Int
    public let y: Int
    public let width: Int
    public let height: Int

    public init(x: Int, y: Int, width: Int, height: Int) {
        self.x = x
        self.y = y
        self.width = width
        self.height = height
    }

    func fits(imageWidth: Int, imageHeight: Int) -> Bool {
        guard x >= 0, y >= 0, width > 0, height > 0,
              x <= Int32.max, y <= Int32.max, width <= Int32.max, height <= Int32.max,
              x <= imageWidth, y <= imageHeight,
              width <= imageWidth - x, height <= imageHeight - y else {
            return false
        }
        return true
    }
}
