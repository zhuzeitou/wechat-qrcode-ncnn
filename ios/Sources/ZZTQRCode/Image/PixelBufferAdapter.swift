#if canImport(CoreVideo)
import CoreVideo
import Foundation

// Keep locking and pointer access together. Tests can inject lock failures without
// constructing malformed Core Video objects.
protocol PixelBufferAccessor: Sendable {
    func lock(_ buffer: CVPixelBuffer, _ flags: CVPixelBufferLockFlags) -> CVReturn
    func unlock(_ buffer: CVPixelBuffer, _ flags: CVPixelBufferLockFlags)
    func address(_ buffer: CVPixelBuffer, plane: Int?) -> UnsafeMutableRawPointer?
    func isPlanar(_ buffer: CVPixelBuffer) -> Bool
    func planeCount(_ buffer: CVPixelBuffer) -> Int
    func dataSize(_ buffer: CVPixelBuffer) -> Int
}

extension PixelBufferAccessor {
    func lock(_ buffer: CVPixelBuffer, _ flags: CVPixelBufferLockFlags) -> CVReturn {
        CVPixelBufferLockBaseAddress(buffer, flags)
    }

    func unlock(_ buffer: CVPixelBuffer, _ flags: CVPixelBufferLockFlags) {
        CVPixelBufferUnlockBaseAddress(buffer, flags)
    }

    func address(_ buffer: CVPixelBuffer, plane: Int?) -> UnsafeMutableRawPointer? {
        if let plane { return CVPixelBufferGetBaseAddressOfPlane(buffer, plane) }
        return CVPixelBufferGetBaseAddress(buffer)
    }

    func isPlanar(_ buffer: CVPixelBuffer) -> Bool { CVPixelBufferIsPlanar(buffer) }
    func planeCount(_ buffer: CVPixelBuffer) -> Int { CVPixelBufferGetPlaneCount(buffer) }
    func dataSize(_ buffer: CVPixelBuffer) -> Int { CVPixelBufferGetDataSize(buffer) }
}

struct DefaultPixelBufferAccessor: PixelBufferAccessor {
    static let shared = DefaultPixelBufferAccessor()
}

struct PixelBufferDescriptor: Sendable {
    let layout: PixelLayout
    let planeIndex: Int?
}

enum PixelBufferAdapter {
    static func validate(_ buffer: CVPixelBuffer, region: QrcodeRegion? = nil,
                         accessor: any PixelBufferAccessor) throws -> PixelBufferDescriptor {
        let type = CVPixelBufferGetPixelFormatType(buffer)
        let format: QrcodePixelFormat
        let width: Int, height: Int, stride: Int, plane: Int?
        switch type {
        case kCVPixelFormatType_32BGRA, kCVPixelFormatType_OneComponent8:
            guard !accessor.isPlanar(buffer) else { throw QrcodeError.invalidArgument }
            format = type == kCVPixelFormatType_32BGRA ? .bgra : .gray
            plane = nil
            width = CVPixelBufferGetWidth(buffer)
            height = CVPixelBufferGetHeight(buffer)
            stride = CVPixelBufferGetBytesPerRow(buffer)
        case kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange:
            guard accessor.isPlanar(buffer), accessor.planeCount(buffer) > 0 else { throw QrcodeError.invalidArgument }
            // Use unmodified luma for both ranges. Chroma can live in a separate allocation.
            format = .gray
            plane = 0
            width = CVPixelBufferGetWidthOfPlane(buffer, 0)
            height = CVPixelBufferGetHeightOfPlane(buffer, 0)
            stride = CVPixelBufferGetBytesPerRowOfPlane(buffer, 0)
        default: throw QrcodeError.invalidArgument
        }
        guard stride > 0 else { throw QrcodeError.invalidArgument }
        let layout = try PixelLayout(format: format, width: width, height: height, stride: stride)
        if let region, !region.fits(imageWidth: layout.width, imageHeight: layout.height) {
            throw QrcodeError.invalidArgument
        }
        // Core Video reports zero for discontiguous storage, not an empty Y plane.
        let size = accessor.dataSize(buffer)
        guard size == 0 || size >= layout.requiredByteCount else { throw QrcodeError.invalidArgument }
        return PixelBufferDescriptor(layout: layout, planeIndex: plane)
    }

    static func copyTightlyPacked(_ buffer: CVPixelBuffer, region: QrcodeRegion?,
                                  accessor: any PixelBufferAccessor) throws -> (Data, PixelLayout, Int, Int) {
        let descriptor = try validate(buffer, region: region, accessor: accessor)
        let source = descriptor.layout
        if let region {
            let (data, packed) = try withLockedPixels(buffer, descriptor: descriptor, accessor: accessor) { pixels, layout in
                try layout.copyTightlyPacked(from: pixels, region: region)
            }
            return (data, packed, region.x, region.y)
        }
        let packed = try PixelLayout(format: source.format, width: source.width, height: source.height)
        let data = try withLockedPixels(buffer, descriptor: descriptor, accessor: accessor) { pixels, layout in
            layout.copyTightlyPacked(from: pixels)
        }
        return (data, packed, 0, 0)
    }

    static func copyTightlyPacked(_ buffer: CVPixelBuffer, accessor: any PixelBufferAccessor) throws -> (Data, PixelLayout) {
        let (data, layout, _, _) = try copyTightlyPacked(buffer, region: nil, accessor: accessor)
        return (data, layout)
    }

    static func withLockedPixels<T>(_ buffer: CVPixelBuffer, descriptor: PixelBufferDescriptor,
                                    accessor: any PixelBufferAccessor,
                                    _ body: (UnsafePointer<UInt8>, PixelLayout) throws -> T) throws -> T {
        guard accessor.lock(buffer, .readOnly) == kCVReturnSuccess else { throw QrcodeError.internalError }
        defer { accessor.unlock(buffer, .readOnly) }
        guard let address = accessor.address(buffer, plane: descriptor.planeIndex) else {
            throw QrcodeError.invalidArgument
        }
        return try body(address.assumingMemoryBound(to: UInt8.self), descriptor.layout)
    }
}

extension QrcodeDetector {
    /// Reads the buffer on the detector queue. Coordinates are raw buffer pixels.
    /// Region coordinates are in the full image and use the top-left origin.
    public func detectSync(pixelBuffer: CVPixelBuffer, region: QrcodeRegion? = nil) throws -> [QrcodeResult] {
        try detectSync(pixelBuffer: pixelBuffer, region: region, accessor: DefaultPixelBufferAccessor.shared)
    }

    func detectSync(pixelBuffer: CVPixelBuffer, region: QrcodeRegion? = nil,
                    accessor: any PixelBufferAccessor) throws -> [QrcodeResult] {
        let op = "QrcodeDetector.detectSync(pixelBuffer:)"
        try ensureOpen(operation: op)
        let descriptor = try validatedBuffer(pixelBuffer, region: region, accessor: accessor, operation: op)
        return try executor.runSync {
            try detectLockedPixelBuffer(pixelBuffer, descriptor: descriptor, accessor: accessor,
                                        operation: op, region: region)
        }
    }

    /// Borrowed frames must remain unchanged until return. For a synchronous handoff
    /// from a camera callback, use QrcodePixelSnapshot(copying:) before creating a Task.
    public func detect(pixelBuffer: CVPixelBuffer, region: QrcodeRegion? = nil,
                       ownership: QrcodePixelBufferOwnership = .borrow) async throws -> [QrcodeResult] {
        try await detect(pixelBuffer: pixelBuffer, region: region, ownership: ownership,
                         accessor: DefaultPixelBufferAccessor.shared)
    }

    func detect(pixelBuffer: CVPixelBuffer, region: QrcodeRegion? = nil,
                ownership: QrcodePixelBufferOwnership = .borrow,
                accessor: any PixelBufferAccessor) async throws -> [QrcodeResult] {
        try Task.checkCancellation()
        let op = "QrcodeDetector.detect(pixelBuffer:)"
        try ensureOpen(operation: op)
        switch ownership {
        case .copy:
            let (data, layout, originX, originY) = try logRoute.adapting(
                op, "cannot copy pixel buffer (format=\(CVPixelBufferGetPixelFormatType(pixelBuffer)))"
            ) {
                try PixelBufferAdapter.copyTightlyPacked(pixelBuffer, region: region, accessor: accessor)
            }
            try Task.checkCancellation()
            try ensureOpen(operation: op)
            return try await runAsync { cancelled in
                try self.decodePixelData(data, layout: layout, operation: op, isCancelled: cancelled,
                                         originX: originX, originY: originY)
            }
        case .borrow:
            let descriptor = try validatedBuffer(pixelBuffer, region: region, accessor: accessor, operation: op)
            let frame = UncheckedSendableBox(pixelBuffer)
            return try await runAsync { cancelled in
                try self.detectLockedPixelBuffer(frame.value, descriptor: descriptor, accessor: accessor,
                                                 operation: op, region: region, isCancelled: cancelled)
            }
        }
    }

    private func validatedBuffer(_ buffer: CVPixelBuffer, region: QrcodeRegion? = nil,
                                 accessor: any PixelBufferAccessor,
                                 operation: String) throws -> PixelBufferDescriptor {
        try logRoute.adapting(operation, "invalid pixel buffer (format=\(CVPixelBufferGetPixelFormatType(buffer)))") {
            try PixelBufferAdapter.validate(buffer, region: region, accessor: accessor)
        }
    }

    // Acquire the detector lease before locking; unlock before parsing or reporting failures.
    private func detectLockedPixelBuffer(_ buffer: CVPixelBuffer, descriptor: PixelBufferDescriptor,
                                         accessor: any PixelBufferAccessor, operation: String,
                                         region: QrcodeRegion? = nil,
                                         isCancelled: () -> Bool = { false }) throws -> [QrcodeResult] {
        try execute(operation: operation, isCancelled: isCancelled) { handle in
            try logRoute.adapting(operation, "cannot read pixel buffer (format=\(CVPixelBufferGetPixelFormatType(buffer)))") {
                try PixelBufferAdapter.withLockedPixels(buffer, descriptor: descriptor, accessor: accessor) { pixels, layout in
                    if isCancelled() { throw CancellationError() }
                    return detectPixels(pixels, layout: layout, region: region, using: handle)
                }
            }
        }
    }
}
#endif
