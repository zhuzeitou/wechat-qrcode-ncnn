@testable import ZZTQRCode
import XCTest

final class PixelFormatTests: XCTestCase {
    func testRawValuesMatchCABI() {
        XCTAssertEqual(QrcodePixelFormat.allCases.count, 7)
        XCTAssertEqual(QrcodePixelFormat.gray.rawValue, 0)
        XCTAssertEqual(QrcodePixelFormat.rgb.rawValue, 1)
        XCTAssertEqual(QrcodePixelFormat.bgr.rawValue, 2)
        XCTAssertEqual(QrcodePixelFormat.rgba.rawValue, 3)
        XCTAssertEqual(QrcodePixelFormat.bgra.rawValue, 4)
        XCTAssertEqual(QrcodePixelFormat.argb.rawValue, 5)
        XCTAssertEqual(QrcodePixelFormat.abgr.rawValue, 6)

        for format in QrcodePixelFormat.allCases {
            XCTAssertEqual(QrcodePixelFormat(rawValue: format.rawValue), format)
        }
        XCTAssertNil(QrcodePixelFormat(rawValue: -1))
        XCTAssertNil(QrcodePixelFormat(rawValue: 7))
    }

    func testBytesPerPixel() {
        XCTAssertEqual(QrcodePixelFormat.gray.bytesPerPixel, 1)
        XCTAssertEqual(QrcodePixelFormat.rgb.bytesPerPixel, 3)
        XCTAssertEqual(QrcodePixelFormat.bgr.bytesPerPixel, 3)
        XCTAssertEqual(QrcodePixelFormat.rgba.bytesPerPixel, 4)
        XCTAssertEqual(QrcodePixelFormat.bgra.bytesPerPixel, 4)
        XCTAssertEqual(QrcodePixelFormat.argb.bytesPerPixel, 4)
        XCTAssertEqual(QrcodePixelFormat.abgr.bytesPerPixel, 4)
    }
}
