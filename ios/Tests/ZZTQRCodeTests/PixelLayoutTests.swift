import Foundation
@testable import ZZTQRCode
import XCTest

final class PixelLayoutTests: XCTestCase {
    func testPackedAndPaddedLayoutsAllFormats() throws {
        let width = 5
        let height = 3
        let extraStride = 5

        for format in QrcodePixelFormat.allCases {
            let rowBytes = width * format.bytesPerPixel
            let packedDefault = try PixelLayout(format: format, width: width, height: height)
            XCTAssertEqual(packedDefault.format, format)
            XCTAssertEqual(packedDefault.width, width)
            XCTAssertEqual(packedDefault.height, height)
            XCTAssertEqual(packedDefault.nativeStride, 0)
            XCTAssertEqual(packedDefault.rowBytes, rowBytes)
            XCTAssertEqual(packedDefault.effectiveStride, rowBytes)
            XCTAssertEqual(packedDefault.requiredByteCount, height * rowBytes)
            XCTAssertEqual(packedDefault.tightlyPackedByteCount, height * rowBytes)

            let packedExplicit = try PixelLayout(format: format, width: width, height: height, stride: rowBytes)
            XCTAssertEqual(packedExplicit.nativeStride, rowBytes)
            XCTAssertEqual(packedExplicit.effectiveStride, rowBytes)
            XCTAssertEqual(packedExplicit.requiredByteCount, height * rowBytes)
            XCTAssertEqual(packedExplicit.tightlyPackedByteCount, height * rowBytes)
            XCTAssertNotEqual(packedDefault, packedExplicit)

            let stride = rowBytes + extraStride
            let padded = try PixelLayout(format: format, width: width, height: height, stride: stride)
            XCTAssertEqual(padded.nativeStride, stride)
            XCTAssertEqual(padded.rowBytes, rowBytes)
            XCTAssertEqual(padded.effectiveStride, stride)
            XCTAssertEqual(padded.requiredByteCount, (height - 1) * stride + rowBytes)
            XCTAssertEqual(padded.tightlyPackedByteCount, height * rowBytes)
            XCTAssertEqual(padded, try PixelLayout(format: format, width: width, height: height, stride: stride))

            let singleRow = try PixelLayout(format: format, width: width, height: 1, stride: stride)
            XCTAssertEqual(singleRow.effectiveStride, stride)
            XCTAssertEqual(singleRow.requiredByteCount, rowBytes)
            XCTAssertEqual(singleRow.tightlyPackedByteCount, rowBytes)
        }
    }

    func testOmitLastRowPaddingBoundaryAllFormats() throws {
        let width = 4
        let height = 3
        let extraStride = 5

        for format in QrcodePixelFormat.allCases {
            let rowBytes = width * format.bytesPerPixel
            let packedRequired = height * rowBytes
            let packed = try PixelLayout(format: format, width: width, height: height, byteCount: packedRequired)
            XCTAssertEqual(packed.requiredByteCount, packedRequired)
            assertInvalidArgument {
                _ = try PixelLayout(format: format, width: width, height: height, byteCount: packedRequired - 1)
            }

            let stride = rowBytes + extraStride
            let paddedRequired = (height - 1) * stride + rowBytes
            let padded = try PixelLayout(
                format: format,
                width: width,
                height: height,
                stride: stride,
                byteCount: paddedRequired
            )
            XCTAssertEqual(padded, try PixelLayout(format: format, width: width, height: height, stride: stride))
            XCTAssertNoThrow(
                try PixelLayout(
                    format: format,
                    width: width,
                    height: height,
                    stride: stride,
                    byteCount: paddedRequired + extraStride
                )
            )
            assertInvalidArgument {
                _ = try PixelLayout(
                    format: format,
                    width: width,
                    height: height,
                    stride: stride,
                    byteCount: paddedRequired - 1
                )
            }
        }
    }

    func testInvalidDimensionsStridesAndOverflow() {
        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: 0, height: 2) }
        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: -1, height: 2) }
        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: Int(Int32.max) + 1, height: 1) }

        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: 2, height: 0) }
        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: 2, height: -1) }
        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: 1, height: Int(Int32.max) + 1) }

        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: 2, height: 2, stride: -1) }
        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: 2, height: 2, stride: Int(Int32.max) + 1) }

        assertInvalidArgument { _ = try PixelLayout(format: .gray, width: 4, height: 2, stride: 3) }
        assertInvalidArgument { _ = try PixelLayout(format: .rgb, width: 2, height: 2, stride: 5) }
        assertInvalidArgument { _ = try PixelLayout(format: .rgba, width: 2, height: 2, stride: 7) }

        // Multiplication overflow on prefix (effectiveStride * (height - 1)) and packed byte count.
        assertInvalidArgument { _ = try PixelLayout(format: .rgba, width: Int(Int32.max), height: Int(Int32.max)) }
        assertInvalidArgument {
            _ = try PixelLayout(format: .rgba, width: Int(Int32.max), height: Int(Int32.max), byteCount: Int.max)
        }
        // A large legal stride still fits Int64, but a packed buffer is too short.
        let max = Int(Int32.max)
        assertInvalidArgument {
            _ = try PixelLayout(format: .rgba, width: 1, height: max, stride: max, byteCount: 4 * max)
        }

        // Addition overflow on prefix + rowBytes (1_073_741_824 * (4 * Int32.max) fits Int64; + rowBytes overflows).
        assertInvalidArgument {
            _ = try PixelLayout(format: .rgba, width: Int(Int32.max), height: 1_073_741_825)
        }
    }

    func testCopyTightlyPackedPackedPaddedAndOmittedLastRowPadding() throws {
        let width = 5
        let extraStride = 5

        for height in [1, 4] {
            for format in QrcodePixelFormat.allCases {
                let rowBytes = width * format.bytesPerPixel
                var expectedBytes = [UInt8](repeating: 0, count: height * rowBytes)
                for row in 0..<height {
                    for col in 0..<rowBytes {
                        expectedBytes[row * rowBytes + col] = UInt8(truncatingIfNeeded: (row * 37 + col * 13 + Int(format.rawValue)) & 0xFF)
                    }
                }
                let expected = Data(expectedBytes)

                let packedLayout = try PixelLayout(format: format, width: width, height: height, byteCount: expected.count)
                let packedCopy = expected.withUnsafeBytes { raw in
                    packedLayout.copyTightlyPacked(from: raw.baseAddress!)
                }
                XCTAssertEqual(packedCopy, expected)

                let stride = rowBytes + extraStride
                let requiredBytes = (height - 1) * stride + rowBytes
                var omittedFinalPadding = [UInt8](repeating: 0xEE, count: requiredBytes)
                for row in 0..<height {
                    let srcStart = row * rowBytes
                    let dstStart = row * stride
                    omittedFinalPadding.replaceSubrange(
                        dstStart..<(dstStart + rowBytes),
                        with: expectedBytes[srcStart..<(srcStart + rowBytes)]
                    )
                }

                let omittedPaddingLayout = try PixelLayout(
                    format: format,
                    width: width,
                    height: height,
                    stride: stride,
                    byteCount: omittedFinalPadding.count
                )
                let omittedPaddingCopy = omittedFinalPadding.withUnsafeBytes { raw in
                    omittedPaddingLayout.copyTightlyPacked(from: raw.baseAddress!)
                }
                XCTAssertEqual(omittedPaddingCopy.count, omittedPaddingLayout.tightlyPackedByteCount)
                XCTAssertEqual(omittedPaddingCopy, expected)

                let fullPadded = omittedFinalPadding + [UInt8](repeating: 0xDD, count: extraStride)
                let fullPaddedLayout = try PixelLayout(
                    format: format,
                    width: width,
                    height: height,
                    stride: stride,
                    byteCount: fullPadded.count
                )
                let fullPaddedCopy = fullPadded.withUnsafeBytes { raw in
                    fullPaddedLayout.copyTightlyPacked(from: raw.baseAddress!)
                }
                XCTAssertEqual(fullPaddedCopy, expected)
            }
        }
    }

    private func assertInvalidArgument(
        file: StaticString = #filePath,
        line: UInt = #line,
        _ operation: () throws -> Void
    ) {
        XCTAssertThrowsError(try operation(), file: file, line: line) { error in
            XCTAssertEqual(error as? QrcodeError, .invalidArgument, file: file, line: line)
        }
    }
}
