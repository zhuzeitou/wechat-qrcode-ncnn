import Foundation

struct PixelLayout: Sendable, Equatable {
    let format: QrcodePixelFormat
    let width: Int
    let height: Int
    let nativeStride: Int
    let effectiveStride: Int
    let rowBytes: Int
    let requiredByteCount: Int
    let tightlyPackedByteCount: Int

    init(format: QrcodePixelFormat, width: Int, height: Int, stride: Int = 0) throws {
        guard width > 0, width <= Int32.max, height > 0, height <= Int32.max,
              stride >= 0, stride <= Int32.max else { throw QrcodeError.invalidArgument }
        let (row, rowOverflow) = width.multipliedReportingOverflow(by: format.bytesPerPixel)
        guard !rowOverflow, stride == 0 || stride >= row else { throw QrcodeError.invalidArgument }
        let step = stride == 0 ? row : stride
        // Native reads only active pixels on the last row.
        let (prefix, prefixOverflow) = step.multipliedReportingOverflow(by: height - 1)
        let (required, overflow) = prefix.addingReportingOverflow(row)
        guard !prefixOverflow, !overflow else { throw QrcodeError.invalidArgument }
        self.format = format
        self.width = width
        self.height = height
        nativeStride = stride
        effectiveStride = step
        rowBytes = row
        requiredByteCount = required
        // step >= row, so the packed size cannot exceed the checked span.
        tightlyPackedByteCount = row * height
    }

    init(format: QrcodePixelFormat, width: Int, height: Int, stride: Int = 0, byteCount: Int) throws {
        try self.init(format: format, width: width, height: height, stride: stride)
        guard byteCount >= requiredByteCount else { throw QrcodeError.invalidArgument }
    }

    func copyTightlyPacked(from source: UnsafeRawPointer) -> Data {
        if effectiveStride == rowBytes { return Data(bytes: source, count: tightlyPackedByteCount) }
        var data = Data(count: tightlyPackedByteCount)
        data.withUnsafeMutableBytes { (bytes: UnsafeMutableRawBufferPointer) in
            for y in 0..<height {
                bytes.baseAddress!.advanced(by: y * rowBytes).copyMemory(
                    from: source.advanced(by: y * effectiveStride), byteCount: rowBytes)
            }
        }
        return data
    }

    func copyTightlyPacked(from source: UnsafeRawPointer, region: QrcodeRegion) throws -> (Data, PixelLayout) {
        guard region.fits(imageWidth: width, imageHeight: height) else { throw QrcodeError.invalidArgument }
        let packed = try PixelLayout(format: format, width: region.width, height: region.height)
        let firstRow = source.advanced(by: region.y * effectiveStride)
        if effectiveStride == rowBytes && region.x == 0 && region.width == width {
            return (Data(bytes: firstRow, count: packed.tightlyPackedByteCount), packed)
        }
        let slot = firstRow.advanced(by: region.x * format.bytesPerPixel)
        var data = Data(count: packed.tightlyPackedByteCount)
        data.withUnsafeMutableBytes { (bytes: UnsafeMutableRawBufferPointer) in
            for y in 0..<packed.height {
                bytes.baseAddress!.advanced(by: y * packed.rowBytes).copyMemory(
                    from: slot.advanced(by: y * effectiveStride), byteCount: packed.rowBytes)
            }
        }
        return (data, packed)
    }
}
