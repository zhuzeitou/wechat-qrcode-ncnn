import Foundation

#if canImport(CoreGraphics) && canImport(Darwin)
import CoreGraphics
import ZZTQRCode

/// Builders for Apple-native image inputs. Uses only public `ZZTQRCode` API so this
/// file can be copied verbatim into the external `ConsumerSmoke` test target.
internal enum ImageTestFixtures {
    // MARK: - Generic construction

    /// Creates a CGImage from raw 8-bit-per-component pixels. `bitsPerPixel` is derived
    /// from the color space model and the alpha component in `bitmapInfo`.
    static func makeCGImage(
        fromPixels pixels: Data,
        width: Int,
        height: Int,
        bytesPerRow: Int,
        colorSpace: CGColorSpace,
        bitmapInfo: UInt32
    ) throws -> CGImage {
        guard width > 0, height > 0, bytesPerRow > 0 else {
            throw QrcodeError.invalidArgument
        }
        guard let alphaInfo = CGImageAlphaInfo(rawValue: bitmapInfo & CGBitmapInfo.alphaInfoMask.rawValue) else {
            throw QrcodeError.invalidArgument
        }

        let bitsPerPixel: Int
        switch colorSpace.model {
        case .monochrome:
            guard alphaInfo == .none else { throw QrcodeError.invalidArgument }
            bitsPerPixel = 8
        case .rgb:
            bitsPerPixel = alphaInfo == .none ? 24 : 32
        case .cmyk:
            bitsPerPixel = 32
        default:
            throw QrcodeError.invalidArgument
        }

        let packedRowBytes = (width * bitsPerPixel + 7) / 8
        guard bytesPerRow >= packedRowBytes else { throw QrcodeError.invalidArgument }
        let (paddedPrefix, prefixOverflow) = bytesPerRow.multipliedReportingOverflow(by: height - 1)
        guard !prefixOverflow else { throw QrcodeError.invalidArgument }
        let (requiredByteCount, countOverflow) = paddedPrefix.addingReportingOverflow(packedRowBytes)
        guard !countOverflow, pixels.count >= requiredByteCount else {
            throw QrcodeError.invalidArgument
        }

        guard let provider = CGDataProvider(data: pixels as CFData) else {
            throw QrcodeError.internalError
        }
        guard let image = CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: bitsPerPixel,
            bytesPerRow: bytesPerRow,
            space: colorSpace,
            bitmapInfo: CGBitmapInfo(rawValue: bitmapInfo),
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        ) else {
            throw QrcodeError.internalError
        }
        return image
    }

    /// Creates an 8-bit gray CGImage backed by `data` with `stride` bytes per row.
    static func makeGrayImage(
        data: Data,
        width: Int,
        height: Int,
        stride: Int
    ) throws -> CGImage {
        try makeCGImage(
            fromPixels: data,
            width: width,
            height: height,
            bytesPerRow: stride,
            colorSpace: CGColorSpaceCreateDeviceGray(),
            bitmapInfo: CGImageAlphaInfo.none.rawValue
        )
    }

    // MARK: - QR canvases

    static func makeGray8CGImage(
        matrix: [String] = TestFixtures.qrV1Hello,
        moduleSize: Int = 8,
        quietZone: Int = 4,
        extraStride: Int = 0
    ) throws -> CGImage {
        try validateMatrix(matrix)
        try validateParameters(moduleSize: moduleSize, quietZone: quietZone, extraStride: extraStride)
        let rendered = TestFixtures.renderPixels(
            matrix: matrix,
            format: .gray,
            moduleSize: moduleSize,
            quietZone: quietZone,
            extraStride: extraStride
        )
        return try makeCGImage(
            fromPixels: rendered.data,
            width: rendered.width,
            height: rendered.height,
            bytesPerRow: rendered.stride,
            colorSpace: CGColorSpaceCreateDeviceGray(),
            bitmapInfo: CGImageAlphaInfo.none.rawValue
        )
    }

    static func makeRGBCGImage(
        matrix: [String] = TestFixtures.qrV1Hello,
        moduleSize: Int = 8,
        quietZone: Int = 4
    ) throws -> CGImage {
        try validateMatrix(matrix)
        try validateParameters(moduleSize: moduleSize, quietZone: quietZone, extraStride: 0)
        let rendered = TestFixtures.renderPixels(
            matrix: matrix,
            format: .rgb,
            moduleSize: moduleSize,
            quietZone: quietZone
        )
        return try makeCGImage(
            fromPixels: rendered.data,
            width: rendered.width,
            height: rendered.height,
            bytesPerRow: rendered.stride,
            colorSpace: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.none.rawValue
        )
    }

    /// RGBA canvas. Dark modules are opaque black; light modules are white when
    /// `transparentBackground` is `false` and fully transparent `(0, 0, 0, 0)` when `true`.
    static func makeRGBACGImage(
        matrix: [String] = TestFixtures.qrV1Hello,
        moduleSize: Int = 8,
        quietZone: Int = 4,
        colorSpace: CGColorSpace = CGColorSpaceCreateDeviceRGB(),
        transparentBackground: Bool = false,
        extraStride: Int = 0
    ) throws -> CGImage {
        let dimension = try validateMatrix(matrix)
        try validateParameters(moduleSize: moduleSize, quietZone: quietZone, extraStride: extraStride)
        let width = (dimension + 2 * quietZone) * moduleSize
        let height = width
        let rowBytes = width * 4
        let stride = rowBytes + extraStride

        var buffer = [UInt8](repeating: 0, count: stride * height)
        if !transparentBackground {
            for row in 0..<height {
                let rowStart = row * stride
                for index in rowStart..<(rowStart + rowBytes) {
                    buffer[index] = 0xFF
                }
            }
        }

        let rows = matrix.map { Array($0.utf8) }
        let hash = UInt8(ascii: "#")
        for pixelY in 0..<height {
            let moduleY = pixelY / moduleSize - quietZone
            let rowStart = pixelY * stride
            for pixelX in 0..<width {
                let moduleX = pixelX / moduleSize - quietZone
                guard moduleX >= 0, moduleX < dimension, moduleY >= 0, moduleY < dimension,
                      rows[moduleY][moduleX] == hash else { continue }
                let offset = rowStart + pixelX * 4
                buffer[offset] = 0
                buffer[offset + 1] = 0
                buffer[offset + 2] = 0
                buffer[offset + 3] = 0xFF
            }
        }

        return try makeCGImage(
            fromPixels: Data(buffer),
            width: width,
            height: height,
            bytesPerRow: stride,
            colorSpace: colorSpace,
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        )
    }

    /// CMYK canvas: dark modules are `(0, 0, 0, 255)`, light modules are `(0, 0, 0, 0)`.
    static func makeCMYKCGImage(
        matrix: [String] = TestFixtures.qrV1Hello,
        moduleSize: Int = 8,
        quietZone: Int = 4
    ) throws -> CGImage {
        let dimension = try validateMatrix(matrix)
        try validateParameters(moduleSize: moduleSize, quietZone: quietZone, extraStride: 0)
        let width = (dimension + 2 * quietZone) * moduleSize
        let height = width
        let rowBytes = width * 4

        var buffer = [UInt8](repeating: 0, count: rowBytes * height)
        let rows = matrix.map { Array($0.utf8) }
        let hash = UInt8(ascii: "#")
        for pixelY in 0..<height {
            let moduleY = pixelY / moduleSize - quietZone
            for pixelX in 0..<width {
                let moduleX = pixelX / moduleSize - quietZone
                guard moduleX >= 0, moduleX < dimension, moduleY >= 0, moduleY < dimension,
                      rows[moduleY][moduleX] == hash else { continue }
                buffer[pixelY * rowBytes + pixelX * 4 + 3] = 0xFF
            }
        }

        return try makeCGImage(
            fromPixels: Data(buffer),
            width: width,
            height: height,
            bytesPerRow: rowBytes,
            colorSpace: CGColorSpaceCreateDeviceCMYK(),
            bitmapInfo: CGImageAlphaInfo.none.rawValue
        )
    }

    /// Non-square canvas with the QR box drawn off-center. `offsetX`/`offsetY` are the
    /// top-left of the rendered box including the quiet zone (matching `renderMatrix`).
    static func makeAsymmetricCGImage(
        canvasWidth: Int,
        canvasHeight: Int,
        offsetX: Int,
        offsetY: Int,
        matrix: [String] = TestFixtures.qrV1Hello,
        moduleSize: Int = 8,
        quietZone: Int = 4
    ) throws -> CGImage {
        let dimension = try validateMatrix(matrix)
        try validateParameters(moduleSize: moduleSize, quietZone: quietZone, extraStride: 0)
        guard canvasWidth > 0, canvasHeight > 0 else { throw QrcodeError.invalidArgument }

        var buffer = [UInt8](repeating: 0xFF, count: canvasWidth * canvasHeight)
        let rows = matrix.map { Array($0.utf8) }
        let hash = UInt8(ascii: "#")
        let boxSize = (dimension + 2 * quietZone) * moduleSize
        for localY in 0..<boxSize {
            let y = offsetY + localY
            guard y >= 0, y < canvasHeight else { continue }
            let moduleY = localY / moduleSize - quietZone
            for localX in 0..<boxSize {
                let x = offsetX + localX
                guard x >= 0, x < canvasWidth else { continue }
                let moduleX = localX / moduleSize - quietZone
                guard moduleX >= 0, moduleX < dimension, moduleY >= 0, moduleY < dimension,
                      rows[moduleY][moduleX] == hash else { continue }
                buffer[y * canvasWidth + x] = 0
            }
        }

        return try makeGrayImage(
            data: Data(buffer),
            width: canvasWidth,
            height: canvasHeight,
            stride: canvasWidth
        )
    }

    static func makeBlankCGImage(width: Int, height: Int) throws -> CGImage {
        guard width > 0, height > 0 else { throw QrcodeError.invalidArgument }
        return try makeGrayImage(
            data: Data(repeating: 0xFF, count: width * height),
            width: width,
            height: height,
            stride: width
        )
    }

    /// Builds a 1-bit CGImage mask (`isMask == true`) that must be rejected by adapters.
    static func makeImageMask(width: Int, height: Int) throws -> CGImage {
        guard width > 0, height > 0 else { throw QrcodeError.invalidArgument }
        let bytesPerRow = (width + 7) / 8
        guard let provider = CGDataProvider(data: Data(repeating: 0, count: bytesPerRow * height) as CFData) else {
            throw QrcodeError.internalError
        }
        guard let image = CGImage(
            maskWidth: width,
            height: height,
            bitsPerComponent: 1,
            bitsPerPixel: 1,
            bytesPerRow: bytesPerRow,
            provider: provider,
            decode: nil,
            shouldInterpolate: false
        ) else {
            throw QrcodeError.internalError
        }
        return image
    }

    // MARK: - Helpers

    @discardableResult
    private static func validateMatrix(_ matrix: [String]) throws -> Int {
        guard let first = matrix.first, !first.isEmpty else { throw QrcodeError.invalidArgument }
        let dimension = first.utf8.count
        guard matrix.count == dimension else { throw QrcodeError.invalidArgument }
        for row in matrix where row.utf8.count != dimension {
            throw QrcodeError.invalidArgument
        }
        return dimension
    }

    private static func validateParameters(moduleSize: Int, quietZone: Int, extraStride: Int) throws {
        guard moduleSize > 0, quietZone >= 0, extraStride >= 0 else {
            throw QrcodeError.invalidArgument
        }
    }
}
#endif
