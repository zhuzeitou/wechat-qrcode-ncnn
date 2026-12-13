import XCTest
@testable import ZZTQRCode

final class LogEventTests: XCTestCase {
    func testSeverityOrderAndBounds() {
        let levels: [QrcodeLogLevel] = [.verbose, .debug, .info, .warn, .error]
        XCTAssertEqual(levels.map(\.rawValue), [0, 1, 2, 3, 4])
        XCTAssertEqual(QrcodeLogLevel.allCases.sorted(), levels)
        for (a, b) in zip(levels, levels.dropFirst()) { XCTAssertLessThan(a, b) }
        for value: Int32 in [-1, 5, .min, .max] { XCTAssertNil(QrcodeLogLevel(rawValue: value)) }
    }

    func testStatusIndependentOfSeverityAndUnsignedIDs() {
        let cases: [(Int32, QrcodeError?)] = [
            (0, nil), (-1, .invalidHandle), (-2, .invalidIndex), (-3, .bufferTooSmall),
            (-4, .decodeFailed), (-5, .invalidArgument), (-6, .outOfMemory), (-7, .internalError),
            (-99, .unknown(-99)), (42, .unknown(42))
        ]
        for (code, expected) in cases {
            let event = QrcodeLogEvent(level: .warn, errorCode: code, operation: "init", message: "fallback",
                                       detectorID: UInt64(Int64.max) + 1, resultID: .max)
            XCTAssertEqual(event.error, expected)
            XCTAssertEqual(event.error?.rawCode ?? 0, code)
            XCTAssertEqual(event.detectorID, 1 << 63)
            XCTAssertEqual(event.resultID, UInt64.max)
        }
    }

    func testExplicitUTF8LengthAndOwnership() {
        XCTAssertEqual(QrcodeLogEvent.decodeUTF8(nil, count: 3), "")
        let text = "二维码-\u{1F600}-二维码"
        var bytes = Array(text.utf8) + [0x41, 0, 0x42, 0xff]
        let copy = bytes.withUnsafeBufferPointer { buffer in
            let start = buffer.baseAddress!
            XCTAssertEqual(QrcodeLogEvent.decodeUTF8(start, count: 0), "")
            XCTAssertEqual(QrcodeLogEvent.decodeUTF8(start + text.utf8.count, count: 3), "A\0B")
            XCTAssertEqual(QrcodeLogEvent.decodeUTF8(start + buffer.count - 1, count: 1), "\u{FFFD}")
            return QrcodeLogEvent.decodeUTF8(start, count: text.utf8.count)
        }
        bytes[0] = 0
        bytes.removeAll()
        XCTAssertEqual(copy, text)
    }
}
