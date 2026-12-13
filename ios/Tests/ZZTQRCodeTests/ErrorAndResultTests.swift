import Foundation
#if canImport(CoreGraphics)
import CoreGraphics
#endif
@testable import ZZTQRCode
import XCTest

final class ErrorAndResultTests: XCTestCase {
    func testErrorMappingAndDescriptions() {
        let cases: [(status: Int32, expected: QrcodeError?)] = [
            (0, nil),
            (-1, .invalidHandle),
            (-2, .invalidIndex),
            (-3, .bufferTooSmall),
            (-4, .decodeFailed),
            (-5, .invalidArgument),
            (-6, .outOfMemory),
            (-7, .internalError),
            (-8, .unknown(-8)),
            (-99, .unknown(-99)),
            (1, .unknown(1)),
            (42, .unknown(42)),
        ]

        for entry in cases {
            let mapped = QrcodeError(nativeStatus: entry.status)
            XCTAssertEqual(mapped, entry.expected, "status=\(entry.status)")
            if let mapped {
                XCTAssertEqual(mapped.rawCode, entry.status, "status=\(entry.status)")
                let description = mapped.errorDescription
                XCTAssertNotNil(description, "status=\(entry.status)")
                XCTAssertFalse(description?.isEmpty ?? true, "status=\(entry.status)")
            }
        }

        XCTAssertNotEqual(QrcodeError.unknown(-99), .unknown(1))
        XCTAssertNotEqual(QrcodeError.invalidHandle, .internalError)
    }

    func testDetectStatusAndNilResultReleaseSemantics() {
        let cases: [(name: String, detectStatus: Int32, nilResult: Bool?, expectedError: QrcodeError, expectedReleases: Int)] = [
            ("nonZeroNilResult", -4, nil, .decodeFailed, 0),
            ("nonZeroOutOfMemoryNilResult", -6, nil, .outOfMemory, 0),
            ("nonZeroStrayResultReleased", -4, false, .decodeFailed, 1),
            ("nonZeroInternalStrayResultReleased", -7, false, .internalError, 1),
            ("zeroStatusNilResult", 0, true, .internalError, 0),
        ]

        for entry in cases {
            let bridge = FakeNativeBridge(detectStatus: entry.detectStatus, nilResult: entry.nilResult)
            XCTAssertThrowsError(try parseViaFakeDetect(bridge), entry.name) { error in
                XCTAssertEqual(error as? QrcodeError, entry.expectedError, entry.name)
            }
            XCTAssertEqual(bridge.releaseResultCalls, entry.expectedReleases, entry.name)
            XCTAssertEqual(bridge.activeResultCount, 0, entry.name)
            XCTAssertEqual(bridge.invalidResultReleases, 0, entry.name)
            XCTAssertEqual(bridge.getResultSizeCalls, 0, entry.name)
        }
    }

    func testZeroResultsReturnsEmptyAndReleasesHandle() throws {
        let bridge = FakeNativeBridge(rows: [])
        let results = try parseViaFakeDetect(bridge)

        XCTAssertEqual(results, [])
        XCTAssertEqual(bridge.getResultSizeCalls, 1)
        XCTAssertEqual(bridge.getResultTextCalls, 0)
        XCTAssertEqual(bridge.getResultPointsCalls, 0)
        XCTAssertEqual(bridge.releaseResultCalls, 1)
        XCTAssertEqual(bridge.activeResultCount, 0)
        XCTAssertEqual(bridge.invalidResultReleases, 0)
    }

    func testResultPointAccessorsAndMultiRowParsing() throws {
        let cases: [(
            name: String,
            points: [Float],
            bottomLeft: CGPoint?,
            topLeft: CGPoint?,
            topRight: CGPoint?,
            alignmentPattern: CGPoint?
        )] = [
            ("zeroPoints", [], nil, nil, nil, nil),
            ("onePoint", [10, 20], nil, nil, nil, nil),
            ("twoPoints", [10, 20, 30, 40], nil, nil, nil, nil),
            (
                "version1ThreePoints",
                [10, 20, 30, 40, 50, 60],
                CGPoint(x: 10, y: 20),
                CGPoint(x: 30, y: 40),
                CGPoint(x: 50, y: 60),
                nil
            ),
            (
                "version2FourPoints",
                [10, 20, 30, 40, 50, 60, 70, 80],
                CGPoint(x: 10, y: 20),
                CGPoint(x: 30, y: 40),
                CGPoint(x: 50, y: 60),
                CGPoint(x: 70, y: 80)
            ),
        ]

        for entry in cases {
            let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "QR", points: entry.points)])
            let results = try parseViaFakeDetect(bridge)
            XCTAssertEqual(results.count, 1, entry.name)

            let expectedPoints = stride(from: 0, to: entry.points.count, by: 2).map { index in
                CGPoint(x: CGFloat(entry.points[index]), y: CGFloat(entry.points[index + 1]))
            }
            let result = results[0]
            XCTAssertEqual(result.resultPoints, expectedPoints, entry.name)
            XCTAssertEqual(result.bottomLeft, entry.bottomLeft, entry.name)
            XCTAssertEqual(result.topLeft, entry.topLeft, entry.name)
            XCTAssertEqual(result.topRight, entry.topRight, entry.name)
            XCTAssertEqual(result.alignmentPattern, entry.alignmentPattern, entry.name)
            XCTAssertEqual(bridge.releaseResultCalls, 1, entry.name)
            XCTAssertEqual(bridge.activeResultCount, 0, entry.name)
            XCTAssertEqual(bridge.invalidResultReleases, 0, entry.name)
        }

        let multiBridge = FakeNativeBridge(rows: [
            FakeNativeBridge.Row(text: "V1", points: [1, 2, 3, 4, 5, 6]),
            FakeNativeBridge.Row(text: "V2", points: [11, 12, 13, 14, 15, 16, 17, 18]),
        ])
        let multiResults = try parseViaFakeDetect(multiBridge)
        XCTAssertEqual(multiResults.map(\.text), ["V1", "V2"])
        XCTAssertNil(multiResults[0].alignmentPattern)
        XCTAssertEqual(multiResults[1].alignmentPattern, CGPoint(x: 17, y: 18))
        XCTAssertEqual(multiBridge.releaseResultCalls, 1)
        XCTAssertEqual(multiBridge.activeResultCount, 0)
        XCTAssertEqual(multiBridge.invalidResultReleases, 0)
    }

    func testTextDecodingPreservesEmbeddedNulUnicodeAndInvalidUtf8() throws {
        let cases: [(name: String, bytes: [UInt8], expectedText: String, expectedUtf8: [UInt8])] = [
            ("empty", [], "", []),
            ("embeddedNul", [0x41, 0x00, 0x42], "A\0B", [0x41, 0x00, 0x42]),
            ("cjkAndEmoji", Array("中文🚀QR".utf8), "中文🚀QR", Array("中文🚀QR".utf8)),
            ("invalidUtf8", [0xFF, 0xFE, 0x41], "\u{FFFD}\u{FFFD}A", Array("\u{FFFD}\u{FFFD}A".utf8)),
        ]

        for entry in cases {
            let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(textBytes: entry.bytes)])
            let results = try parseViaFakeDetect(bridge)
            XCTAssertEqual(results.count, 1, entry.name)
            XCTAssertEqual(results[0].text, entry.expectedText, entry.name)
            XCTAssertEqual(Array(results[0].text.utf8), entry.expectedUtf8, entry.name)
            XCTAssertEqual(bridge.releaseResultCalls, 1, entry.name)
            XCTAssertEqual(bridge.activeResultCount, 0, entry.name)
            XCTAssertEqual(bridge.invalidResultReleases, 0, entry.name)
        }
    }

    func testParseFailuresAndMalformedLengthsReleaseHandleOnce() {
        let defaultRows = [FakeNativeBridge.Row(text: "AB", points: [1, 2])]
        let cases: [(name: String, expectedError: QrcodeError, bridge: FakeNativeBridge)] = [
            ("sizeInvalidHandle", .invalidHandle, FakeNativeBridge(rows: defaultRows, sizeStatus: -1)),
            ("sizeInternalError", .internalError, FakeNativeBridge(rows: defaultRows, sizeStatus: -7)),
            ("sizeNegative", .internalError, FakeNativeBridge(rows: defaultRows, sizeOverride: -1)),
            ("midLoopOutOfBounds", .invalidIndex, FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "OK")], sizeOverride: 2)),
            ("textProbeInvalidIndex", .invalidIndex, FakeNativeBridge(rows: defaultRows, textProbeStatus: -2)),
            ("textProbeOutOfMemory", .outOfMemory, FakeNativeBridge(rows: defaultRows, textProbeStatus: -6)),
            ("textProbeZeroSize", .internalError, FakeNativeBridge(rows: defaultRows, textProbeSizeOverride: 0)),
            ("textProbeNegativeSize", .internalError, FakeNativeBridge(rows: defaultRows, textProbeSizeOverride: -1)),
            ("textFillBufferTooSmall", .bufferTooSmall, FakeNativeBridge(rows: defaultRows, textFillStatus: -3)),
            ("textFillInvalidHandle", .invalidHandle, FakeNativeBridge(rows: defaultRows, textFillStatus: -1)),
            ("textFillZeroWritten", .internalError, FakeNativeBridge(rows: defaultRows, textFillSizeOverride: 0)),
            ("textFillNegativeWritten", .internalError, FakeNativeBridge(rows: defaultRows, textFillSizeOverride: -1)),
            ("textFillOverrunWritten", .internalError, FakeNativeBridge(rows: defaultRows, textFillSizeOverride: 100)),
            ("pointsProbeInvalidIndex", .invalidIndex, FakeNativeBridge(rows: defaultRows, pointsProbeStatus: -2)),
            ("pointsProbeInternalError", .internalError, FakeNativeBridge(rows: defaultRows, pointsProbeStatus: -7)),
            ("pointsProbeNegativeSize", .internalError, FakeNativeBridge(rows: defaultRows, pointsProbeSizeOverride: -2)),
            ("pointsProbeOddSize", .internalError, FakeNativeBridge(rows: defaultRows, pointsProbeSizeOverride: 3)),
            ("pointsFillBufferTooSmall", .bufferTooSmall, FakeNativeBridge(rows: defaultRows, pointsFillStatus: -3)),
            ("pointsFillInvalidHandle", .invalidHandle, FakeNativeBridge(rows: defaultRows, pointsFillStatus: -1)),
            ("pointsFillNegativeWritten", .internalError, FakeNativeBridge(rows: defaultRows, pointsFillSizeOverride: -2)),
            ("pointsFillOddWritten", .internalError, FakeNativeBridge(rows: defaultRows, pointsFillSizeOverride: 1)),
            ("pointsFillOverrunWritten", .internalError, FakeNativeBridge(rows: defaultRows, pointsFillSizeOverride: 6)),
        ]

        for entry in cases {
            XCTAssertThrowsError(try parseViaFakeDetect(entry.bridge), entry.name) { error in
                XCTAssertEqual(error as? QrcodeError, entry.expectedError, entry.name)
            }
            XCTAssertEqual(entry.bridge.releaseResultCalls, 1, entry.name)
            XCTAssertEqual(entry.bridge.activeResultCount, 0, entry.name)
            XCTAssertEqual(entry.bridge.invalidResultReleases, 0, entry.name)
        }
    }

    private func parseViaFakeDetect(
        _ bridge: FakeNativeBridge,
        file: StaticString = #filePath,
        line: UInt = #line
    ) throws -> [QrcodeResult] {
        let created = bridge.createDetector()
        XCTAssertEqual(created.status, 0, file: file, line: line)
        let detector = try XCTUnwrap(created.handle, file: file, line: line)
        defer {
            XCTAssertEqual(bridge.releaseDetector(detector), 0, file: file, line: line)
            XCTAssertEqual(bridge.activeDetectorCount, 0, file: file, line: line)
            XCTAssertEqual(bridge.invalidDetectorReleases, 0, file: file, line: line)
            XCTAssertEqual(bridge.invalidDetectorUses, 0, file: file, line: line)
        }

        let payload: [UInt8] = [0x01]
        let detection = payload.withUnsafeBufferPointer { buffer in
            bridge.detectAndDecodeData(detector, data: buffer.baseAddress!, length: Int32(buffer.count))
        }
        return try ResultParser.parseAndRelease(
            status: detection.status,
            result: detection.result,
            bridge: bridge
        )
    }
}
