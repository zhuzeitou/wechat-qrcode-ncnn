#if canImport(UIKit)
import CoreImage
import UIKit

// CIContext is thread-safe and expensive to create. The box also supports older SDK annotations.
private let imageContext = UncheckedSendableBox(CIContext(options: nil))

// Capture immutable sources and geometry, not UIKit drawing state. External backing
// storage (e.g. CIImage made from a camera frame) must remain read-only until return.
private struct UIImageAdapter: @unchecked Sendable {
    private enum Source {
        case cg(CGImage)
        case ci(CIImage, CGRect)
    }
    private let source: Source
    let renderer: CGImageAdapter

    init(_ image: UIImage) throws {
        let width: Int, height: Int
        if let cg = image.cgImage {
            guard !cg.isMask else { throw QrcodeError.invalidArgument }
            source = .cg(cg)
            width = cg.width
            height = cg.height
        } else if let ci = image.ciImage {
            let extent = ci.extent
            guard !extent.isNull, !extent.isEmpty, !extent.isInfinite,
                  extent.origin.x.isFinite, extent.origin.y.isFinite,
                  extent.width.isFinite, extent.height.isFinite else { throw QrcodeError.invalidArgument }
            let rect = extent.integral
            guard let columns = Int(exactly: rect.width), let rows = Int(exactly: rect.height) else {
                throw QrcodeError.invalidArgument
            }
            source = .ci(ci, rect)
            width = columns
            height = rows
        } else {
            throw QrcodeError.invalidArgument
        }
        renderer = try Self.orientationPlan(image.imageOrientation, width: width, height: height)
    }

    func resolve() throws -> CGImage {
        switch source {
        case .cg(let image): return image
        case .ci(let image, let rect):
            guard let cg = imageContext.value.createCGImage(image, from: rect) else { throw QrcodeError.internalError }
            return cg
        }
    }

    // Transforms use Quartz's y-up drawing space; memory row zero is the top of the output.
    private static func orientationPlan(_ orientation: UIImage.Orientation, width: Int, height: Int) throws -> CGImageAdapter {
        let w = CGFloat(width), h = CGFloat(height)
        let transform: CGAffineTransform
        switch orientation {
        case .up: transform = .identity
        case .down: transform = CGAffineTransform(a: -1, b: 0, c: 0, d: -1, tx: w, ty: h)
        case .upMirrored: transform = CGAffineTransform(a: -1, b: 0, c: 0, d: 1, tx: w, ty: 0)
        case .downMirrored: transform = CGAffineTransform(a: 1, b: 0, c: 0, d: -1, tx: 0, ty: h)
        case .left: transform = CGAffineTransform(a: 0, b: 1, c: -1, d: 0, tx: h, ty: 0)
        case .right: transform = CGAffineTransform(a: 0, b: -1, c: 1, d: 0, tx: 0, ty: w)
        case .leftMirrored: transform = CGAffineTransform(a: 0, b: -1, c: -1, d: 0, tx: h, ty: w)
        case .rightMirrored: transform = CGAffineTransform(a: 0, b: 1, c: 1, d: 0, tx: 0, ty: 0)
        @unknown default: throw QrcodeError.invalidArgument
        }
        let swapsAxes = transform.a == 0
        let layout = try PixelLayout(format: .gray, width: swapsAxes ? height : width, height: swapsAxes ? width : height)
        return CGImageAdapter(layout: layout, transform: transform)
    }
}

public extension QrcodeDetector {
    /// Returns positions in upright pixels, independent of UIImage.scale.
    func detectSync(image: UIImage) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(image:)"
        try ensureOpen(operation: op)
        let prepared = try logRoute.adapting(op, "invalid UIImage backing or geometry") { try UIImageAdapter(image) }
        return try executor.runSync { try decodeImage(prepared.renderer, operation: op, source: prepared.resolve) }
    }

    /// Keep any externally backed CIImage pixels unchanged until this call returns.
    func detect(image: UIImage) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let op = "QrcodeDetector.detect(image:)"
        try ensureOpen(operation: op)
        let prepared = try logRoute.adapting(op, "invalid UIImage backing or geometry") { try UIImageAdapter(image) }
        return try await runAsync { cancelled in
            try self.decodeImage(prepared.renderer, operation: op, isCancelled: cancelled, source: prepared.resolve)
        }
    }
}
#endif
