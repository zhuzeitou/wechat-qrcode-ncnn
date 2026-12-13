import Foundation
#if canImport(CoreVideo)
import CoreVideo
#endif

public enum QrcodePixelBufferOwnership: Sendable, Equatable {
    /// Retain the frame and read it on the detector queue. Do not modify it until return.
    case borrow
    /// Copy active pixels when the async method starts, before waiting for the detector.
    case copy
}

/// An immutable, tightly packed frame. Bi-planar camera input stores only the luma plane.
public struct QrcodePixelSnapshot: Sendable, Equatable {
    let data: Data
    let layout: PixelLayout

    public var format: QrcodePixelFormat { layout.format }
    public var width: Int { layout.width }
    public var height: Int { layout.height }
    public var bytesPerRow: Int { layout.rowBytes }

    #if canImport(CoreVideo)
    /// Copies synchronously, so the caller can return the original frame immediately.
    public init(copying pixelBuffer: CVPixelBuffer) throws {
        try self.init(copying: pixelBuffer, accessor: DefaultPixelBufferAccessor.shared)
    }

    init(copying pixelBuffer: CVPixelBuffer, accessor: any PixelBufferAccessor) throws {
        (data, layout) = try PixelBufferAdapter.copyTightlyPacked(pixelBuffer, accessor: accessor)
    }
    #endif
}

public extension QrcodeDetector {
    func detectSync(snapshot: QrcodePixelSnapshot) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(snapshot:)"
        try ensureOpen(operation: op)
        return try executor.runSync { try decodePixelData(snapshot.data, layout: snapshot.layout, operation: op) }
    }

    func detect(snapshot: QrcodePixelSnapshot) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let op = "QrcodeDetector.detect(snapshot:)"
        try ensureOpen(operation: op)
        return try await runAsync { cancelled in
            try self.decodePixelData(snapshot.data, layout: snapshot.layout, operation: op, isCancelled: cancelled)
        }
    }
}
