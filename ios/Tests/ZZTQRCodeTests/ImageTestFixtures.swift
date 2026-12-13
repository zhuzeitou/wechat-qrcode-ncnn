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
        let qr = TestFixtures.renderPixels(matrix: matrix, format: .rgba, moduleSize: moduleSize,
                                           quietZone: quietZone, extraStride: extraStride)
        var pixels = qr.data
        if transparentBackground {
            for y in 0..<qr.height {
                for x in 0..<qr.width {
                    let start = y * qr.stride + x * 4
                    if pixels[start] == 255 { pixels.resetBytes(in: start..<(start + 4)) }
                }
            }
        }
        return try makeCGImage(fromPixels: pixels, width: qr.width, height: qr.height, bytesPerRow: qr.stride,
                               colorSpace: colorSpace, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
    }

    static func makeCMYKCGImage(matrix: [String] = TestFixtures.qrV1Hello) throws -> CGImage {
        let qr = TestFixtures.renderPixels(matrix: matrix, format: .gray)
        var pixels = Data(count: qr.data.count * 4)
        for i in qr.data.indices { pixels[i * 4 + 3] = 255 - qr.data[i] }
        return try makeCGImage(fromPixels: pixels, width: qr.width, height: qr.height, bytesPerRow: qr.width * 4,
                               colorSpace: CGColorSpaceCreateDeviceCMYK(), bitmapInfo: CGImageAlphaInfo.none.rawValue)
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
        let qr = TestFixtures.renderPixels(matrix: matrix, format: .gray, moduleSize: moduleSize, quietZone: quietZone)
        var pixels = Data(repeating: 255, count: canvasWidth * canvasHeight)
        for y in 0..<qr.height {
            let start = (y + offsetY) * canvasWidth + offsetX
            pixels.replaceSubrange(start..<(start + qr.width), with: qr.data[(y * qr.width)..<((y + 1) * qr.width)])
        }
        return try makeGrayImage(data: pixels, width: canvasWidth, height: canvasHeight, stride: canvasWidth)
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

#if canImport(CoreVideo)
import CoreVideo

extension ImageTestFixtures {
    // Ownership moves to Core Video only when creation succeeds.
    private final class Storage {
        let bytes: UnsafeMutableRawPointer
        let chroma: UnsafeMutableRawPointer?
        let onRelease: @Sendable () -> Void

        init(count: Int, chromaCount: Int = 0, onRelease: @escaping @Sendable () -> Void) {
            bytes = .allocate(byteCount: count, alignment: 64)
            chroma = chromaCount == 0 ? nil : .allocate(byteCount: chromaCount, alignment: 64)
            self.onRelease = onRelease
        }

        deinit {
            bytes.deallocate()
            chroma?.deallocate()
            onRelease()
        }
    }

    static func makeCVPixelBuffer(matrix: [String] = TestFixtures.qrV1Hello, format: OSType,
                                  moduleSize: Int = 8, quietZone: Int = 4, extraStride: Int = 0,
                                  onRelease: @escaping @Sendable () -> Void = {}) throws -> CVPixelBuffer {
        let pixelFormat: QrcodePixelFormat = format == kCVPixelFormatType_32BGRA ? .bgra : .gray
        let qr = TestFixtures.renderPixels(matrix: matrix, format: pixelFormat, moduleSize: moduleSize,
                                           quietZone: quietZone, extraStride: extraStride)
        var output: CVPixelBuffer?
        if extraStride > 0 {
            let storage = Storage(count: qr.data.count, onRelease: onRelease)
            qr.data.copyBytes(to: storage.bytes.assumingMemoryBound(to: UInt8.self), count: qr.data.count)
            let owner = Unmanaged.passRetained(storage)
            let status = CVPixelBufferCreateWithBytes(nil, qr.width, qr.height, format, storage.bytes, qr.stride,
                { context, _ in Unmanaged<Storage>.fromOpaque(context!).release() }, owner.toOpaque(), nil, &output)
            guard status == kCVReturnSuccess, let output else {
                owner.release()
                throw QrcodeError.internalError
            }
            return output
        }
        guard CVPixelBufferCreate(nil, qr.width, qr.height, format, nil, &output) == kCVReturnSuccess,
              let output, CVPixelBufferLockBaseAddress(output, []) == kCVReturnSuccess else {
            throw QrcodeError.internalError
        }
        defer { CVPixelBufferUnlockBaseAddress(output, []) }
        guard let base = CVPixelBufferGetBaseAddress(output) else { throw QrcodeError.internalError }
        let stride = CVPixelBufferGetBytesPerRow(output)
        for y in 0..<qr.height {
            qr.data.copyBytes(to: base.advanced(by: y * stride).assumingMemoryBound(to: UInt8.self),
                              from: (y * qr.stride)..<((y + 1) * qr.stride))
        }
        return output
    }

    static func makeNV12PixelBuffer(matrix: [String] = TestFixtures.qrV1Hello, videoRange: Bool,
                                    moduleSize: Int = 8, quietZone: Int = 4, darkLuma: Int? = nil,
                                    lightLuma: Int? = nil, gradientDelta: Int = 0,
                                    cbCrFill: UInt8? = 128) throws -> CVPixelBuffer {
        let qr = TestFixtures.renderPixels(matrix: matrix, format: .gray, moduleSize: moduleSize, quietZone: quietZone)
        let type = videoRange ? kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange : kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
        var output: CVPixelBuffer?
        guard CVPixelBufferCreate(nil, qr.width, qr.height, type, nil, &output) == kCVReturnSuccess,
              let output else { throw QrcodeError.internalError }
        try fillNV12(output, pixels: qr.data, videoRange: videoRange, dark: darkLuma, light: lightLuma,
                     gradient: gradientDelta, chroma: cbCrFill)
        return output
    }

    static func makeNonContiguousNV12PixelBuffer(matrix: [String] = TestFixtures.qrV1Hello, videoRange: Bool,
                                                 extraYStride: Int = 64, cbCrFill: UInt8 = 128,
                                                 onRelease: @escaping @Sendable () -> Void = {}) throws -> CVPixelBuffer {
        let qr = TestFixtures.renderPixels(matrix: matrix, format: .gray)
        let type = videoRange ? kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange : kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
        var widths = [qr.width, qr.width / 2], heights = [qr.height, qr.height / 2]
        var strides = [qr.width + extraYStride, qr.width]
        let storage = Storage(count: strides[0] * qr.height, chromaCount: strides[1] * heights[1], onRelease: onRelease)
        var addresses: [UnsafeMutableRawPointer?] = [storage.bytes, storage.chroma]
        let owner = Unmanaged.passRetained(storage)
        var output: CVPixelBuffer?
        let status = CVPixelBufferCreateWithPlanarBytes(nil, qr.width, qr.height, type, nil, 0, 2,
            &addresses, &widths, &heights, &strides,
            { context, _, _, _, _ in Unmanaged<Storage>.fromOpaque(context!).release() },
            owner.toOpaque(), nil, &output)
        guard status == kCVReturnSuccess, let output else {
            owner.release()
            throw QrcodeError.internalError
        }
        try fillNV12(output, pixels: qr.data, videoRange: videoRange, chroma: cbCrFill)
        return output
    }

    private static func fillNV12(_ buffer: CVPixelBuffer, pixels: Data, videoRange: Bool,
                                 dark: Int? = nil, light: Int? = nil, gradient: Int = 0,
                                 chroma: UInt8?) throws {
        guard CVPixelBufferLockBaseAddress(buffer, []) == kCVReturnSuccess else { throw QrcodeError.internalError }
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let y = CVPixelBufferGetBaseAddressOfPlane(buffer, 0)?.assumingMemoryBound(to: UInt8.self),
              let uv = CVPixelBufferGetBaseAddressOfPlane(buffer, 1)?.assumingMemoryBound(to: UInt8.self) else {
            throw QrcodeError.internalError
        }
        let width = CVPixelBufferGetWidthOfPlane(buffer, 0)
        let height = CVPixelBufferGetHeightOfPlane(buffer, 0)
        let stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0)
        let low = videoRange ? 16 : 0, high = videoRange ? 235 : 255
        for row in 0..<height {
            let delta = gradient * 2 * row / (height - 1) - gradient
            for x in 0..<width {
                let level = pixels[row * width + x] == 0 ? (dark ?? low) : (light ?? high)
                y[row * stride + x] = UInt8(min(high, max(low, level + delta)))
            }
        }
        let uvStride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 1)
        for row in 0..<CVPixelBufferGetHeightOfPlane(buffer, 1) {
            for x in 0..<width { uv[row * uvStride + x] = chroma ?? (x.isMultiple(of: 2) ? 255 : 0) }
        }
    }

    static func makeUnsupportedCVPixelBuffer() throws -> CVPixelBuffer {
        var output: CVPixelBuffer?
        guard CVPixelBufferCreate(nil, 32, 32, kCVPixelFormatType_32ARGB, nil, &output) == kCVReturnSuccess,
              let output else { throw QrcodeError.internalError }
        return output
    }
}
#endif

#if canImport(UIKit)
import UIKit

extension ImageTestFixtures {
    static func makeOrientedUIImage(uprightWidth w: Int = 360, uprightHeight h: Int = 480,
                                    offsetX: Int = 30, offsetY: Int = 40,
                                    matrix: [String] = TestFixtures.qrV1Hello,
                                    orientation: UIImage.Orientation, scale: CGFloat = 1) throws -> UIImage {
        let swaps = [UIImage.Orientation.left, .right, .leftMirrored, .rightMirrored].contains(orientation)
        let width = swaps ? h : w
        let height = swaps ? w : h
        let qr = TestFixtures.renderPixels(matrix: matrix, format: .gray)
        var pixels = Data(repeating: 255, count: width * height)
        // Write upright QR pixels into the corresponding raw sensor locations.
        for row in 0..<qr.height {
            for column in 0..<qr.width {
                let x = offsetX + column, y = offsetY + row
                let raw: (Int, Int)
                switch orientation {
                case .up: raw = (x, y)
                case .down: raw = (w - 1 - x, h - 1 - y)
                case .left: raw = (h - 1 - y, x)
                case .right: raw = (y, w - 1 - x)
                case .upMirrored: raw = (w - 1 - x, y)
                case .downMirrored: raw = (x, h - 1 - y)
                case .leftMirrored: raw = (y, x)
                case .rightMirrored: raw = (h - 1 - y, w - 1 - x)
                @unknown default: throw QrcodeError.invalidArgument
                }
                pixels[raw.1 * width + raw.0] = qr.data[row * qr.width + column]
            }
        }
        let cg = try makeGrayImage(data: pixels, width: width, height: height, stride: width)
        return UIImage(cgImage: cg, scale: scale, orientation: orientation)
    }
}
#endif
