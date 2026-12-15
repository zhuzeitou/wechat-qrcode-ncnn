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

/// An immutable, tightly packed frame, optionally cropped to a region with full-image origin.
public struct QrcodePixelSnapshot: Sendable, Equatable {
    let data: Data
    let layout: PixelLayout
    public let originX: Int
    public let originY: Int

    public var format: QrcodePixelFormat { layout.format }
    public var width: Int { layout.width }
    public var height: Int { layout.height }
    public var bytesPerRow: Int { layout.rowBytes }

    init(data: Data, layout: PixelLayout, originX: Int = 0, originY: Int = 0) {
        self.data = data
        self.layout = layout
        self.originX = originX
        self.originY = originY
    }

    #if canImport(CoreVideo)
    /// Copies synchronously, so the caller can return the original frame immediately.
    public init(copying pixelBuffer: CVPixelBuffer, region: QrcodeRegion? = nil) throws {
        try self.init(copying: pixelBuffer, region: region, accessor: DefaultPixelBufferAccessor.shared)
    }

    init(copying pixelBuffer: CVPixelBuffer, region: QrcodeRegion? = nil,
         accessor: any PixelBufferAccessor) throws {
        (data, layout, originX, originY) = try PixelBufferAdapter.copyTightlyPacked(
            pixelBuffer, region: region, accessor: accessor)
    }
    #endif
}

public extension QrcodeDetector {
    func detectSync(snapshot: QrcodePixelSnapshot) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(snapshot:)"
        try ensureOpen(operation: op)
        return try executor.runSync {
            try decodePixelData(snapshot.data, layout: snapshot.layout, operation: op,
                                originX: snapshot.originX, originY: snapshot.originY, region: nil)
        }
    }

    func detect(snapshot: QrcodePixelSnapshot) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let op = "QrcodeDetector.detect(snapshot:)"
        try ensureOpen(operation: op)
        return try await runAsync { cancelled in
            try self.decodePixelData(snapshot.data, layout: snapshot.layout, operation: op,
                                     isCancelled: cancelled, originX: snapshot.originX,
                                     originY: snapshot.originY, region: nil)
        }
    }
}
