import Foundation
import XCTest
@testable import ZZTQRCode

final class RegionTests: XCTestCase {
    private let v1Box = QrcodeRegion(x: 80, y: 200, width: 232, height: 232)
    private let v2Box = QrcodeRegion(x: 650, y: 180, width: 264, height: 264)

    func testRegionFitsValidation() {
        XCTAssertTrue(QrcodeRegion(x: 10, y: 20, width: 30, height: 40)
            .fits(imageWidth: 40, imageHeight: 60))
        XCTAssertFalse(QrcodeRegion(x: -1, y: 0, width: 1, height: 1)
            .fits(imageWidth: 10, imageHeight: 10))
        XCTAssertFalse(QrcodeRegion(x: 0, y: -1, width: 1, height: 1)
            .fits(imageWidth: 10, imageHeight: 10))
        XCTAssertFalse(QrcodeRegion(x: 0, y: 0, width: 0, height: 1)
            .fits(imageWidth: 10, imageHeight: 10))
        XCTAssertFalse(QrcodeRegion(x: 0, y: 0, width: 1, height: 0)
            .fits(imageWidth: 10, imageHeight: 10))
        XCTAssertFalse(QrcodeRegion(x: 5, y: 0, width: 6, height: 1)
            .fits(imageWidth: 10, imageHeight: 10))
        XCTAssertFalse(QrcodeRegion(x: 0, y: 5, width: 1, height: 6)
            .fits(imageWidth: 10, imageHeight: 10))
        XCTAssertTrue(QrcodeRegion(x: 10, y: 10, width: 1, height: 1)
            .fits(imageWidth: 11, imageHeight: 11))
        XCTAssertFalse(QrcodeRegion(x: 11, y: 0, width: 1, height: 1)
            .fits(imageWidth: 11, imageHeight: 11))
        XCTAssertTrue(QrcodeRegion(x: 0, y: 0, width: Int(Int32.max), height: 1)
            .fits(imageWidth: Int(Int32.max), imageHeight: 1))
        XCTAssertFalse(QrcodeRegion(x: Int(Int32.max) + 1, y: 0, width: 1, height: 1)
            .fits(imageWidth: Int(Int32.max) + 1, imageHeight: 1))
        XCTAssertFalse(QrcodeRegion(x: 0, y: 0, width: Int(Int32.max) + 1, height: 1)
            .fits(imageWidth: Int(Int32.max) + 1, imageHeight: 1))
        XCTAssertFalse(QrcodeRegion(x: 0, y: 0, width: 1, height: Int(Int32.max) + 1)
            .fits(imageWidth: 1, imageHeight: Int(Int32.max) + 1))
        XCTAssertEqual(
            QrcodeRegion(x: 1, y: 2, width: 3, height: 4),
            QrcodeRegion(x: 1, y: 2, width: 3, height: 4)
        )
    }

    func testRealNativeMultiQrRegionIsolationInFullImageCoordinates() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let canvas = TestFixtures.renderMultiQrCanvas()

        let full = try detector.detectSync(pixels: canvas.data, format: .gray,
                                           width: canvas.width, height: canvas.height,
                                           stride: canvas.stride)
        XCTAssertEqual(full.count, 2)
        let fullV1 = try XCTUnwrap(full.first { $0.text == "HELLO" })
        let fullV2 = try XCTUnwrap(full.first { $0.text == "ZZT-QRCODE-V2-TEST-001" })

        let v1 = try detector.detectSync(pixels: canvas.data, format: .gray,
                                         width: canvas.width, height: canvas.height,
                                         stride: canvas.stride, region: v1Box)
        XCTAssertEqual(v1.map(\.text), ["HELLO"])
        let v1Result = try XCTUnwrap(v1.first)
        XCTAssertEqual(v1Result.resultPoints.count, 3)
        XCTAssertNil(v1Result.alignmentPattern)
        assertPointsMatch(v1Result, fullV1, tolerance: 8, context: "V1 ROI")
        let v1TopLeft = try XCTUnwrap(v1Result.topLeft)
        XCTAssertEqual(v1TopLeft.x, 140, accuracy: 16)
        XCTAssertEqual(v1TopLeft.y, 260, accuracy: 16)

        let v2 = try detector.detectSync(pixels: canvas.data, format: .gray,
                                         width: canvas.width, height: canvas.height,
                                         stride: canvas.stride, region: v2Box)
        XCTAssertEqual(v2.map(\.text), ["ZZT-QRCODE-V2-TEST-001"])
        let v2Result = try XCTUnwrap(v2.first)
        XCTAssertEqual(v2Result.resultPoints.count, 4)
        assertPointsMatch(v2Result, fullV2, tolerance: 8, context: "V2 ROI")
        let v2TopLeft = try XCTUnwrap(v2Result.topLeft)
        XCTAssertEqual(v2TopLeft.x, 710, accuracy: 16)
        XCTAssertEqual(v2TopLeft.y, 240, accuracy: 16)
        let alignment = try XCTUnwrap(v2Result.alignmentPattern)
        XCTAssertEqual(alignment.x, 830, accuracy: 16)
        XCTAssertEqual(alignment.y, 360, accuracy: 16)
    }

    func testPaddedStrideAndLastRowWithoutPadding() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }

        let v1 = TestFixtures.renderPixels(matrix: TestFixtures.qrV1Hello, format: .gray)
        let paddedV1 = padGray(v1.data, width: v1.width, height: v1.height,
                               extraStride: 64, omitLastRowPadding: true)
        let fullRegion = QrcodeRegion(x: 0, y: 0, width: v1.width, height: v1.height)
        let dataResults = try detector.detectSync(
            pixels: paddedV1.data, format: .gray, width: v1.width, height: v1.height,
            stride: paddedV1.stride, region: fullRegion
        )
        XCTAssertEqual(dataResults.map(\.text), ["HELLO"])
        let rawResults = try paddedV1.data.withUnsafeBytes { raw in
            try detector.detectSync(pixels: raw, format: .gray, width: v1.width, height: v1.height,
                                    stride: paddedV1.stride, region: fullRegion)
        }
        XCTAssertEqual(rawResults.map(\.text), ["HELLO"])

        let canvas = TestFixtures.renderMultiQrCanvas()
        let paddedCanvas = padGray(canvas.data, width: canvas.width, height: canvas.height,
                                   extraStride: 32, omitLastRowPadding: true)
        let roi = try detector.detectSync(
            pixels: paddedCanvas.data, format: .gray, width: canvas.width, height: canvas.height,
            stride: paddedCanvas.stride, region: v2Box
        )
        XCTAssertEqual(roi.map(\.text), ["ZZT-QRCODE-V2-TEST-001"])
        let topLeft = try XCTUnwrap(roi.first?.topLeft)
        XCTAssertEqual(topLeft.x, 710, accuracy: 16)
        XCTAssertEqual(topLeft.y, 240, accuracy: 16)
    }

    func testNilRegionMatchesFullFrameDecode() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let canvas = TestFixtures.renderMultiQrCanvas()

        let full = try detector.detectSync(pixels: canvas.data, format: .gray,
                                           width: canvas.width, height: canvas.height,
                                           stride: canvas.stride)
        let explicitNil = try detector.detectSync(pixels: canvas.data, format: .gray,
                                                  width: canvas.width, height: canvas.height,
                                                  stride: canvas.stride, region: nil)
        XCTAssertEqual(full, explicitNil)

        let rawFull = try canvas.data.withUnsafeBytes {
            try detector.detectSync(pixels: $0, format: .gray, width: canvas.width,
                                    height: canvas.height, stride: canvas.stride)
        }
        let rawNil = try canvas.data.withUnsafeBytes {
            try detector.detectSync(pixels: $0, format: .gray, width: canvas.width,
                                    height: canvas.height, stride: canvas.stride, region: nil)
        }
        XCTAssertEqual(rawFull, rawNil)
        XCTAssertEqual(full, rawFull)
    }

    func testAsyncRoiAndNilRegionParity() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let canvas = TestFixtures.renderMultiQrCanvas()

        let full = try await detector.detect(pixels: canvas.data, format: .gray,
                                             width: canvas.width, height: canvas.height,
                                             stride: canvas.stride)
        XCTAssertEqual(full.count, 2)
        let explicitNil = try await detector.detect(pixels: canvas.data, format: .gray,
                                                    width: canvas.width, height: canvas.height,
                                                    stride: canvas.stride, region: nil)
        XCTAssertEqual(full, explicitNil)

        let roi = try await detector.detect(pixels: canvas.data, format: .gray,
                                            width: canvas.width, height: canvas.height,
                                            stride: canvas.stride, region: v2Box)
        XCTAssertEqual(roi.map(\.text), ["ZZT-QRCODE-V2-TEST-001"])
        let reference = try XCTUnwrap(full.first { $0.text == "ZZT-QRCODE-V2-TEST-001" })
        assertPointsMatch(try XCTUnwrap(roi.first), reference, tolerance: 8, context: "async V2 ROI")
    }

    func testSnapshotRegionOriginTranslationWithoutDoubleOffset() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let canvas = TestFixtures.renderMultiQrCanvas()
        let full = try detector.detectSync(pixels: canvas.data, format: .gray,
                                           width: canvas.width, height: canvas.height,
                                           stride: canvas.stride)
        let fullV2 = try XCTUnwrap(full.first { $0.text == "ZZT-QRCODE-V2-TEST-001" })
        let layout = try PixelLayout(format: .gray, width: canvas.width, height: canvas.height,
                                     stride: canvas.stride)
        let (cropped, croppedLayout) = try canvas.data.withUnsafeBytes { raw in
            try layout.copyTightlyPacked(from: raw.baseAddress!, region: v2Box)
        }
        let snapshot = QrcodePixelSnapshot(data: cropped, layout: croppedLayout,
                                           originX: v2Box.x, originY: v2Box.y)
        XCTAssertEqual(snapshot.width, v2Box.width)
        XCTAssertEqual(snapshot.height, v2Box.height)
        XCTAssertEqual(snapshot.originX, v2Box.x)
        XCTAssertEqual(snapshot.originY, v2Box.y)

        let sync = try detector.detectSync(snapshot: snapshot)
        XCTAssertEqual(sync.map(\.text), ["ZZT-QRCODE-V2-TEST-001"])
        assertPointsMatch(try XCTUnwrap(sync.first), fullV2, tolerance: 8, context: "sync snapshot ROI")
        let async = try await detector.detect(snapshot: snapshot)
        XCTAssertEqual(async, sync)
        let topLeft = try XCTUnwrap(sync.first?.topLeft)
        XCTAssertEqual(topLeft.x, 710, accuracy: 16)
        XCTAssertEqual(topLeft.y, 240, accuracy: 16)

        let fullSnapshot = QrcodePixelSnapshot(data: canvas.data, layout: layout)
        XCTAssertEqual(fullSnapshot.originX, 0)
        XCTAssertEqual(fullSnapshot.originY, 0)
        let fullSnapshotResults = try detector.detectSync(snapshot: fullSnapshot)
        XCTAssertEqual(Set(fullSnapshotResults.map(\.text)), Set(full.map(\.text)))
    }

    func testInvalidRegionRejectedBeforeNativeCall() throws {
        let bridge = FakeNativeBridge(rows: [.init(text: "UNUSED")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let pixels = Data(repeating: 0, count: 16)
        let invalid = [
            QrcodeRegion(x: -1, y: 0, width: 1, height: 1),
            QrcodeRegion(x: 0, y: -1, width: 1, height: 1),
            QrcodeRegion(x: 0, y: 0, width: 0, height: 1),
            QrcodeRegion(x: 0, y: 0, width: 1, height: 0),
            QrcodeRegion(x: 3, y: 0, width: 2, height: 1),
            QrcodeRegion(x: 0, y: 3, width: 1, height: 2),
            QrcodeRegion(x: Int(Int32.max) + 1, y: 0, width: 1, height: 1)
        ]
        for region in invalid {
            XCTAssertThrowsError(try detector.detectSync(
                pixels: pixels, format: .gray, width: 4, height: 4, region: region
            )) {
                XCTAssertEqual($0 as? QrcodeError, .invalidArgument)
            }
            XCTAssertThrowsError(try pixels.withUnsafeBytes { raw in
                try detector.detectSync(pixels: raw, format: .gray, width: 4, height: 4, region: region)
            }) {
                XCTAssertEqual($0 as? QrcodeError, .invalidArgument)
            }
        }
        XCTAssertEqual(bridge.detectCalls, 0)
        XCTAssertNil(bridge.lastRegion)

        let valid = QrcodeRegion(x: 1, y: 1, width: 2, height: 2)
        _ = try detector.detectSync(pixels: pixels, format: .gray, width: 4, height: 4, region: valid)
        XCTAssertEqual(bridge.lastRegion, valid)

        detector.close()
        XCTAssertThrowsError(try detector.detectSync(
            pixels: pixels, format: .gray, width: 4, height: 4, region: valid
        )) {
            XCTAssertEqual($0 as? QrcodeError, .invalidHandle)
        }
    }

    func testAsyncRoiCancellationReleasesInFlightResult() async throws {
        let setup = makeBlockedBridge(text: "LATE")
        let bridge = setup.bridge
        let detector = try QrcodeDetector(bridge: bridge)
        defer { setup.allowExit.signal(); detector.close() }
        let region = QrcodeRegion(x: 0, y: 0, width: 2, height: 2)
        let pixels = Data(repeating: 0, count: 16)
        let task = Task {
            try await detector.detect(pixels: pixels, format: .gray, width: 4, height: 4, region: region)
        }
        guard await awaitGate(setup.entered, "in-flight ROI native entry") else { return }
        XCTAssertEqual(bridge.lastRegion, region)
        task.cancel()
        setup.allowExit.signal()
        await expectAsyncError("cancelled ROI decode") { try await task.value }
        XCTAssertEqual(bridge.detectPixelsCalls, 1)
        XCTAssertEqual(bridge.releaseResultCalls, 1)
        XCTAssertEqual(bridge.activeResultCount, 0)
    }

    private func padGray(_ source: Data, width: Int, height: Int, extraStride: Int,
                         omitLastRowPadding: Bool) -> (data: Data, stride: Int) {
        let stride = width + extraStride
        let count = omitLastRowPadding ? (height - 1) * stride + width : height * stride
        var data = Data(repeating: 0xAA, count: count)
        data.withUnsafeMutableBytes { destination in
            source.withUnsafeBytes { sourceBytes in
                guard let dst = destination.bindMemory(to: UInt8.self).baseAddress,
                      let src = sourceBytes.bindMemory(to: UInt8.self).baseAddress else { return }
                for y in 0..<height {
                    dst.advanced(by: y * stride).update(from: src.advanced(by: y * width), count: width)
                }
            }
        }
        return (data, stride)
    }

    private func assertPointsMatch(_ actual: QrcodeResult, _ expected: QrcodeResult,
                                   tolerance: CGFloat, context: String,
                                   file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(actual.resultPoints.count, expected.resultPoints.count,
                       context, file: file, line: line)
        for (index, pair) in zip(actual.resultPoints, expected.resultPoints).enumerated() {
            XCTAssertEqual(pair.0.x, pair.1.x, accuracy: tolerance,
                           "\(context) point \(index) x", file: file, line: line)
            XCTAssertEqual(pair.0.y, pair.1.y, accuracy: tolerance,
                           "\(context) point \(index) y", file: file, line: line)
        }
    }
}
