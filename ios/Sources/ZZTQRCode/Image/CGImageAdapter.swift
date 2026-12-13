#if canImport(CoreGraphics) && canImport(Darwin)
import CoreGraphics
import Foundation

struct CGImageAdapter: Sendable {
    let layout: PixelLayout
    let transform: CGAffineTransform
}

extension CGImageAdapter {

    init(_ image: CGImage) throws {
        guard !image.isMask else { throw QrcodeError.invalidArgument }
        layout = try PixelLayout(format: .gray, width: image.width, height: image.height)
        transform = .identity
    }

    func renderGray8(_ image: CGImage) throws -> Data {
        guard let storage = malloc(layout.tightlyPackedByteCount) else { throw QrcodeError.outOfMemory }
        var data = Data(bytesNoCopy: storage, count: layout.tightlyPackedByteCount, deallocator: .free)
        try data.withUnsafeMutableBytes { (pixels: UnsafeMutableRawBufferPointer) in
            guard let context = CGContext(data: pixels.baseAddress, width: layout.width, height: layout.height,
                                          bitsPerComponent: 8, bytesPerRow: layout.rowBytes,
                                          space: CGColorSpaceCreateDeviceGray(),
                                          bitmapInfo: CGImageAlphaInfo.none.rawValue) else {
                throw QrcodeError.internalError
            }
            // Composite before discarding alpha. A bitmap context already writes the top row first.
            context.setFillColor(gray: 1, alpha: 1)
            context.fill(CGRect(x: 0, y: 0, width: layout.width, height: layout.height))
            context.setBlendMode(.normal)
            context.setShouldAntialias(false)
            context.interpolationQuality = .none
            if !transform.isIdentity { context.concatenate(transform) }
            context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        }
        return data
    }
}

extension QrcodeDetector {
    /// Coordinates are pixels from the top left. Transparent pixels are drawn over white.
    public func detectSync(cgImage: CGImage) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(cgImage:)"
        try ensureOpen(operation: op)
        let adapter = try logRoute.adapting(op, "invalid CGImage mask or dimensions") { try CGImageAdapter(cgImage) }
        return try executor.runSync { try decodeImage(adapter, operation: op) { cgImage } }
    }

    public func detect(cgImage: CGImage) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let op = "QrcodeDetector.detect(cgImage:)"
        try ensureOpen(operation: op)
        let adapter = try logRoute.adapting(op, "invalid CGImage mask or dimensions") { try CGImageAdapter(cgImage) }
        let source = UncheckedSendableBox(cgImage)
        return try await runAsync { cancelled in
            try self.decodeImage(adapter, operation: op, isCancelled: cancelled) { source.value }
        }
    }

    func decodeImage(_ adapter: CGImageAdapter, operation: String, isCancelled: () -> Bool = { false },
                     source: () throws -> CGImage) throws -> [QrcodeResult] {
        if isCancelled() { throw CancellationError() }
        try ensureOpen(operation: operation)
        let image = try logRoute.adapting(operation, "failed to resolve image backing", source)
        if isCancelled() { throw CancellationError() }
        let gray = try logRoute.adapting(operation, "failed to render grayscale image") { try adapter.renderGray8(image) }
        if isCancelled() { throw CancellationError() }
        return try decodePixelData(gray, layout: adapter.layout, operation: operation, isCancelled: isCancelled)
    }
}
#endif
