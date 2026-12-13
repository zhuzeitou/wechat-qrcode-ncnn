#if canImport(CoreGraphics) && canImport(Darwin)
import CoreGraphics
import XCTest
@testable import ZZTQRCode

func assertFinderCenters(_ results: [QrcodeResult], x: CGFloat = 0, y: CGFloat = 0,
                         version2: Bool = false, file: StaticString = #filePath, line: UInt = #line) {
    XCTAssertEqual(results.map(\.text), [version2 ? "ZZT-QRCODE-V2-TEST-001" : "HELLO"], file: file, line: line)
    let far: CGFloat = version2 ? 204 : 172
    var expected = [CGPoint(x: 60, y: far), CGPoint(x: 60, y: 60), CGPoint(x: far, y: 60)]
    if version2 { expected.append(CGPoint(x: 180, y: 180)) }
    let points = results.first?.resultPoints ?? []
    XCTAssertEqual(points.count, expected.count, file: file, line: line)
    for (point, target) in zip(points, expected) {
        XCTAssertEqual(point.x, x + target.x, accuracy: 10, file: file, line: line)
        XCTAssertEqual(point.y, y + target.y, accuracy: 10, file: file, line: line)
    }
}

final class CGImageTests: XCTestCase {
    private typealias Images = ImageTestFixtures

    func testGrayColorAlphaAndPaddedRows() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let p3 = try XCTUnwrap(CGColorSpace(name: CGColorSpace.displayP3))
        let images = try [Images.makeGray8CGImage(extraStride: 13), Images.makeRGBCGImage(),
                          Images.makeRGBACGImage(), Images.makeRGBACGImage(transparentBackground: true),
                          Images.makeRGBACGImage(colorSpace: p3, extraStride: 13), Images.makeCMYKCGImage()]
        for image in images { assertFinderCenters(try detector.detectSync(cgImage: image)) }
        let blank = try Images.makeBlankCGImage(width: 256, height: 256)
        XCTAssertEqual(try detector.detectSync(cgImage: blank), [])
        let v2 = try Images.makeGray8CGImage(matrix: TestFixtures.qrV2Test)
        assertFinderCenters(try detector.detectSync(cgImage: v2), version2: true)
    }

    func testTopLeftOriginAndAsyncParity() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let image = try Images.makeAsymmetricCGImage(canvasWidth: 420, canvasHeight: 320, offsetX: 40, offsetY: 20)
        let sync = try detector.detectSync(cgImage: image)
        assertFinderCenters(sync, x: 40, y: 20)
        let asyncResults = try await detector.detect(cgImage: image)
        XCTAssertEqual(asyncResults, sync)
    }

    func testMasksAndClosedDetectorNeverReachNative() async throws {
        let bridge = FakeNativeBridge()
        let detector = try QrcodeDetector(bridge: bridge)
        let mask = try Images.makeImageMask(width: 32, height: 32)
        XCTAssertThrowsError(try detector.detectSync(cgImage: mask)) {
            XCTAssertEqual($0 as? QrcodeError, .invalidArgument)
        }
        detector.close()
        let image = try Images.makeGray8CGImage()
        XCTAssertThrowsError(try detector.detectSync(cgImage: image)) {
            XCTAssertEqual($0 as? QrcodeError, .invalidHandle)
        }
        await expectAsyncError(expected: .invalidHandle, "closed") { try await detector.detect(cgImage: image) }
        XCTAssertEqual(bridge.detectCalls, 0)
    }

    func testCancellationSkipsImageDetection() async throws {
        let setup = makeBlockedBridge(text: "BUSY")
        let detector = try QrcodeDetector(bridge: setup.bridge)
        defer { setup.allowExit.signal(); detector.close() }
        let image = try Images.makeGray8CGImage()
        let cancelled = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await detector.detect(cgImage: image)
        }
        await expectAsyncError("pre-cancelled") { try await cancelled.value }
        let first = Task { try await detector.detect(data: Data([1])) }
        guard await awaitGate(setup.entered, "first call") else { return }
        let started = DispatchSemaphore(value: 0)
        let queued = Task { started.signal(); return try await detector.detect(cgImage: image) }
        guard await awaitGate(started, "image task") else { return }
        queued.cancel()
        await expectAsyncError("queued image") { try await queued.value }
        setup.allowExit.signal()
        _ = try await first.value
        XCTAssertEqual(setup.bridge.detectPixelsCalls, 0)
    }
}
#endif
