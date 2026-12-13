import Foundation
#if canImport(CoreGraphics)
import CoreGraphics
#endif
import XCTest
import ZZTQRCode
import zzt_qrcode

final class RealNativeIntegrationTests: XCTestCase {
    func testDirectCModuleSmoke() {
        let bareDetector = zzt_qrcode_create_detector()
        XCTAssertNotNil(bareDetector)
        if let bareDetector {
            XCTAssertEqual(zzt_qrcode_release_detector(bareDetector), ZZT_QRCODE_OK)
        }

        var detector: zzt_qrcode_detector_h?
        XCTAssertEqual(zzt_qrcode_create_detector_with_options(nil, &detector), ZZT_QRCODE_OK)
        guard let detector else {
            XCTFail("Expected non-nil detector from zzt_qrcode_create_detector_with_options")
            return
        }
        var detectorReleased = false
        defer {
            if !detectorReleased {
                _ = zzt_qrcode_release_detector(detector)
            }
        }

        let rendered = TestFixtures.renderPixels(matrix: TestFixtures.qrV1Hello, format: .gray)
        var result: zzt_qrcode_result_h?
        let detectStatus = rendered.data.withUnsafeBytes { rawBuffer -> zzt_qrcode_error_t in
            guard let pixels = rawBuffer.bindMemory(to: UInt8.self).baseAddress else {
                return ZZT_QRCODE_ERROR_INVALID_ARGUMENT
            }
            return zzt_qrcode_detect_and_decode_pixels(
                detector,
                pixels,
                ZZT_QRCODE_PIXEL_GRAY,
                Int32(rendered.width),
                Int32(rendered.height),
                Int32(rendered.stride),
                &result
            )
        }
        XCTAssertEqual(detectStatus, ZZT_QRCODE_OK)
        guard let result else {
            XCTFail("Expected non-nil result handle from zzt_qrcode_detect_and_decode_pixels")
            return
        }
        var resultReleased = false
        defer {
            if !resultReleased {
                _ = zzt_qrcode_release_result(result)
            }
        }

        var count: Int32 = 0
        XCTAssertEqual(zzt_qrcode_get_result_size(result, &count), ZZT_QRCODE_OK)
        XCTAssertEqual(count, 1)

        var textBufferSize: Int32 = 0
        XCTAssertEqual(zzt_qrcode_get_result_text(result, 0, nil, &textBufferSize), ZZT_QRCODE_OK)
        XCTAssertEqual(textBufferSize, 6)

        var textBytes = [UInt8](repeating: 0, count: Int(textBufferSize))
        var writtenBytes = textBufferSize
        let readTextStatus = textBytes.withUnsafeMutableBufferPointer { buffer -> zzt_qrcode_error_t in
            guard let baseAddress = buffer.baseAddress else {
                return ZZT_QRCODE_ERROR_INTERNAL
            }
            return baseAddress.withMemoryRebound(to: CChar.self, capacity: Int(textBufferSize)) { cBuffer in
                zzt_qrcode_get_result_text(result, 0, cBuffer, &writtenBytes)
            }
        }
        XCTAssertEqual(readTextStatus, ZZT_QRCODE_OK)
        XCTAssertEqual(writtenBytes, 6)
        XCTAssertEqual(String(decoding: textBytes.prefix(Int(writtenBytes - 1)), as: UTF8.self), "HELLO")

        resultReleased = true
        XCTAssertEqual(zzt_qrcode_release_result(result), ZZT_QRCODE_OK)

        detectorReleased = true
        XCTAssertEqual(zzt_qrcode_release_detector(detector), ZZT_QRCODE_OK)
    }

    func testSyncDetectPixelsAllFormatsPaddedStrideAndRawBuffer() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }

        for format in QrcodePixelFormat.allCases {
            let rendered = TestFixtures.renderPixels(matrix: TestFixtures.qrV1Hello, format: format)
            let results = try detector.detectSync(
                pixels: rendered.data,
                format: format,
                width: rendered.width,
                height: rendered.height,
                stride: 0
            )
            assertVersion1Hello(results, context: "format=\(format)")
        }

        let padded = TestFixtures.renderPixels(
            matrix: TestFixtures.qrV1Hello,
            format: .rgb,
            moduleSize: 8,
            quietZone: 4,
            extraStride: 5,
            omitLastRowPadding: true
        )
        let dataResults = try detector.detectSync(
            pixels: padded.data,
            format: .rgb,
            width: padded.width,
            height: padded.height,
            stride: padded.stride
        )
        assertVersion1Hello(dataResults, context: "padded RGB Data")

        let rawResults = try padded.data.withUnsafeBytes { rawBuffer in
            try detector.detectSync(
                pixels: rawBuffer,
                format: .rgb,
                width: padded.width,
                height: padded.height,
                stride: padded.stride
            )
        }
        assertVersion1Hello(rawResults, context: "padded RGB UnsafeRawBufferPointer")
    }

    func testSyncDetectVersion2AlignmentPatternAndMultiQrCanvas() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }

        let v2 = TestFixtures.renderPixels(matrix: TestFixtures.qrV2Test, format: .gray)
        let v2Results = try detector.detectSync(
            pixels: v2.data,
            format: .gray,
            width: v2.width,
            height: v2.height,
            stride: v2.stride
        )
        assertVersion2Test(v2Results, context: "V2 gray pixels")

        let canvas = TestFixtures.renderMultiQrCanvas()
        let multiResults = try detector.detectSync(
            pixels: canvas.data,
            format: .gray,
            width: canvas.width,
            height: canvas.height,
            stride: canvas.stride
        )
        assertMultiQrCanvasResults(multiResults, context: "multi-QR sync")
    }

    func testSyncDetectEncodedPgmBlankAndCorruptData() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }

        let v1Pgm = TestFixtures.renderPgmData(matrix: TestFixtures.qrV1Hello)
        assertVersion1Hello(try detector.detectSync(data: v1Pgm), context: "V1 PGM Data")

        let v2Pgm = TestFixtures.renderPgmData(matrix: TestFixtures.qrV2Test)
        assertVersion2Test(try detector.detectSync(data: v2Pgm), context: "V2 PGM Data")

        let blankPgm = TestFixtures.createBlankPgmData(width: 24, height: 24)
        XCTAssertTrue(try detector.detectSync(data: blankPgm).isEmpty)

        assertThrowsQrcodeError(.decodeFailed, "corrupt image bytes") {
            _ = try detector.detectSync(data: Data([0x01, 0x02, 0x03]))
        }
    }

    func testSyncDetectFileURLWithUnicodeNameAndMissingFile() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }

        let v1Pgm = TestFixtures.renderPgmData(matrix: TestFixtures.qrV1Hello)
        let results = try TestFixtures.withTemporaryFile(data: v1Pgm, fileName: "测试-qrcode.pgm") { url in
            try detector.detectSync(fileURL: url)
        }
        assertVersion1Hello(results, context: "Unicode fileURL")

        let missingURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("zzt-missing-\(UUID().uuidString).pgm")
        assertThrowsQrcodeError(.decodeFailed, "missing fileURL") {
            _ = try detector.detectSync(fileURL: missingURL)
        }
    }

    func testAsyncDetectDataFileURLAndPixels() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }

        let v1Pgm = TestFixtures.renderPgmData(matrix: TestFixtures.qrV1Hello)
        let dataResults = try await detector.detect(data: v1Pgm)
        assertVersion1Hello(dataResults, context: "async V1 PGM Data")

        let blankPgm = TestFixtures.createBlankPgmData(width: 24, height: 24)
        let blankResults = try await detector.detect(data: blankPgm)
        XCTAssertTrue(blankResults.isEmpty)

        await assertThrowsQrcodeErrorAsync(.decodeFailed, "async corrupt image bytes") {
            _ = try await detector.detect(data: Data([0x01, 0x02, 0x03]))
        }

        let v2Pgm = TestFixtures.renderPgmData(matrix: TestFixtures.qrV2Test)
        let fileResults = try await TestFixtures.withTemporaryFile(data: v2Pgm, fileName: "异步-测试-qrcode.pgm") { url in
            try await detector.detect(fileURL: url)
        }
        assertVersion2Test(fileResults, context: "async Unicode V2 fileURL")

        let missingURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("zzt-async-missing-\(UUID().uuidString).pgm")
        await assertThrowsQrcodeErrorAsync(.decodeFailed, "async missing fileURL") {
            _ = try await detector.detect(fileURL: missingURL)
        }

        let padded = TestFixtures.renderPixels(
            matrix: TestFixtures.qrV1Hello,
            format: .bgra,
            moduleSize: 8,
            quietZone: 4,
            extraStride: 4,
            omitLastRowPadding: true
        )
        let pixelResults = try await detector.detect(
            pixels: padded.data,
            format: .bgra,
            width: padded.width,
            height: padded.height,
            stride: padded.stride
        )
        assertVersion1Hello(pixelResults, context: "async padded BGRA pixels")
    }

    func testAsyncConcurrentMultiDetectorDecoding() async throws {
        let detectorV1 = try QrcodeDetector()
        let detectorV2 = try QrcodeDetector()
        let detectorMulti = try QrcodeDetector()
        defer {
            detectorV1.close()
            detectorV2.close()
            detectorMulti.close()
        }

        let v1Pgm = TestFixtures.renderPgmData(matrix: TestFixtures.qrV1Hello)
        let v2Pixels = TestFixtures.renderPixels(matrix: TestFixtures.qrV2Test, format: .rgba)
        let multiCanvas = TestFixtures.renderMultiQrCanvas()

        let collected = try await withThrowingTaskGroup(of: (Int, [QrcodeResult]).self) { group in
            group.addTask {
                (0, try await detectorV1.detect(data: v1Pgm))
            }
            group.addTask {
                (1, try await detectorV2.detect(
                    pixels: v2Pixels.data,
                    format: .rgba,
                    width: v2Pixels.width,
                    height: v2Pixels.height,
                    stride: v2Pixels.stride
                ))
            }
            group.addTask {
                (2, try await detectorMulti.detect(
                    pixels: multiCanvas.data,
                    format: .gray,
                    width: multiCanvas.width,
                    height: multiCanvas.height,
                    stride: multiCanvas.stride
                ))
            }

            var byTag: [Int: [QrcodeResult]] = [:]
            for try await (tag, results) in group {
                byTag[tag] = results
            }
            return byTag
        }

        assertVersion1Hello(collected[0] ?? [], context: "concurrent detectorV1")
        assertVersion2Test(collected[1] ?? [], context: "concurrent detectorV2")
        assertMultiQrCanvasResults(collected[2] ?? [], context: "concurrent detectorMulti")
    }

    private func assertVersion1Hello(
        _ results: [QrcodeResult],
        context: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        XCTAssertEqual(results.count, 1, context, file: file, line: line)
        guard let result = results.first else { return }
        XCTAssertEqual(result.text, "HELLO", context, file: file, line: line)
        XCTAssertEqual(result.resultPoints.count, 3, context, file: file, line: line)
        XCTAssertNil(result.alignmentPattern, context, file: file, line: line)

        // moduleSize = 8, quietZone = 4 -> finder centers at (4 + 3.5)*8 = 60 and (4 + 17.5)*8 = 172
        let near: CGFloat = 60
        let far: CGFloat = 172
        let tolerance: CGFloat = 12
        assertPointNear(result.bottomLeft, expectedX: near, expectedY: far, tolerance: tolerance, "\(context) bottomLeft", file: file, line: line)
        assertPointNear(result.topLeft, expectedX: near, expectedY: near, tolerance: tolerance, "\(context) topLeft", file: file, line: line)
        assertPointNear(result.topRight, expectedX: far, expectedY: near, tolerance: tolerance, "\(context) topRight", file: file, line: line)
    }

    private func assertVersion2Test(
        _ results: [QrcodeResult],
        context: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        XCTAssertEqual(results.count, 1, context, file: file, line: line)
        guard let result = results.first else { return }
        XCTAssertEqual(result.text, "ZZT-QRCODE-V2-TEST-001", context, file: file, line: line)
        XCTAssertEqual(result.resultPoints.count, 4, context, file: file, line: line)

        // moduleSize = 8, quietZone = 4 -> centers at 60, 204, alignment at (4 + 18.5)*8 = 180
        let near: CGFloat = 60
        let far: CGFloat = 204
        let align: CGFloat = 180
        let tolerance: CGFloat = 12
        assertPointNear(result.bottomLeft, expectedX: near, expectedY: far, tolerance: tolerance, "\(context) bottomLeft", file: file, line: line)
        assertPointNear(result.topLeft, expectedX: near, expectedY: near, tolerance: tolerance, "\(context) topLeft", file: file, line: line)
        assertPointNear(result.topRight, expectedX: far, expectedY: near, tolerance: tolerance, "\(context) topRight", file: file, line: line)
        assertPointNear(result.alignmentPattern, expectedX: align, expectedY: align, tolerance: tolerance, "\(context) alignmentPattern", file: file, line: line)
    }

    private func assertMultiQrCanvasResults(
        _ results: [QrcodeResult],
        context: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        XCTAssertEqual(results.count, 2, context, file: file, line: line)
        var v1Result: QrcodeResult?
        var v2Result: QrcodeResult?
        for result in results {
            switch result.text {
            case "HELLO":
                XCTAssertNil(v1Result, "\(context) duplicate V1", file: file, line: line)
                v1Result = result
            case "ZZT-QRCODE-V2-TEST-001":
                XCTAssertNil(v2Result, "\(context) duplicate V2", file: file, line: line)
                v2Result = result
            default:
                XCTFail("\(context) unexpected text \(result.text)", file: file, line: line)
            }
        }

        let tolerance: CGFloat = 16
        if let v1Result {
            XCTAssertEqual(v1Result.resultPoints.count, 3, context, file: file, line: line)
            XCTAssertNil(v1Result.alignmentPattern, context, file: file, line: line)
            assertPointNear(v1Result.topLeft, expectedX: 80 + 60, expectedY: 200 + 60, tolerance: tolerance, "\(context) V1 topLeft", file: file, line: line)
        } else {
            XCTFail("\(context) missing V1 result", file: file, line: line)
        }

        if let v2Result {
            XCTAssertEqual(v2Result.resultPoints.count, 4, context, file: file, line: line)
            assertPointNear(v2Result.topLeft, expectedX: 650 + 60, expectedY: 180 + 60, tolerance: tolerance, "\(context) V2 topLeft", file: file, line: line)
            assertPointNear(v2Result.alignmentPattern, expectedX: 650 + 180, expectedY: 180 + 180, tolerance: tolerance, "\(context) V2 alignmentPattern", file: file, line: line)
        } else {
            XCTFail("\(context) missing V2 result", file: file, line: line)
        }
    }

    private func assertPointNear(
        _ actual: CGPoint?,
        expectedX: CGFloat,
        expectedY: CGFloat,
        tolerance: CGFloat,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) {
        guard let actual else {
            XCTFail("Missing point for \(message)", file: file, line: line)
            return
        }
        XCTAssertLessThanOrEqual(abs(actual.x - expectedX), tolerance, "\(message) x=\(actual.x) expected=\(expectedX)", file: file, line: line)
        XCTAssertLessThanOrEqual(abs(actual.y - expectedY), tolerance, "\(message) y=\(actual.y) expected=\(expectedY)", file: file, line: line)
    }

    private func assertThrowsQrcodeError(
        _ expected: QrcodeError,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ operation: () throws -> Void
    ) {
        do {
            try operation()
            XCTFail("Expected \(expected) for \(message)", file: file, line: line)
        } catch let error as QrcodeError {
            XCTAssertEqual(error, expected, message, file: file, line: line)
        } catch {
            XCTFail("Unexpected error \(error) for \(message)", file: file, line: line)
        }
    }

    private func assertThrowsQrcodeErrorAsync(
        _ expected: QrcodeError,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ operation: () async throws -> Void
    ) async {
        do {
            try await operation()
            XCTFail("Expected \(expected) for \(message)", file: file, line: line)
        } catch let error as QrcodeError {
            XCTAssertEqual(error, expected, message, file: file, line: line)
        } catch {
            XCTFail("Unexpected error \(error) for \(message)", file: file, line: line)
        }
    }
}
