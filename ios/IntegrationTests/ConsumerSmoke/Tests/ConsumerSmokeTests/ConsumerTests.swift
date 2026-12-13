import ConsumerSmoke
import CoreVideo
import UIKit
import XCTest
import ZZTQRCode

final class ConsumerTests: XCTestCase {
    func testLogging() async throws {
        let summary = expectation(description: "custom decode summary")
        let warning = expectation(description: "propagated native warning")
        let displayed = expectation(description: "main actor summary")
        let (detector, logger, tokens) = try startLogging(runtime: { event in
            XCTAssertGreaterThanOrEqual(event.level, .warn)
            if event.error == .decodeFailed && event.detectorID != 0 { warning.fulfill() }
        }, direct: { event in
            if event.level == .debug && event.message.contains("result_count=1") { summary.fulfill() }
        }, display: { event in
            MainActor.assertIsolated()
            if event.level == .debug && event.message.contains("result_count=1") { displayed.fulfill() }
        })
        defer {
            detector.close()
            logger.close()
            tokens.forEach { $0.cancel() }
            XCTAssertTrue(tokens.allSatisfy(\.isCancelled))
        }
        let results = try await detector.detect(data: TestFixtures.renderPgmData(matrix: TestFixtures.qrV1Hello))
        XCTAssertEqual(results.map(\.text), ["HELLO"])
        XCTAssertThrowsError(try detector.detectSync(data: Data([1, 2, 3]))) {
            XCTAssertEqual($0 as? QrcodeError, .decodeFailed)
        }
        await fulfillment(of: [summary, warning, displayed], timeout: 5)
    }

    func testDecode() async throws {
        let blank = try await decodeData(TestFixtures.createBlankPgmData(width: 256, height: 256))
        let hello = try await decodeData(TestFixtures.renderPgmData(matrix: TestFixtures.qrV1Hello))
        XCTAssertEqual(blank, [])
        XCTAssertEqual(hello, ["HELLO"])
    }

    @MainActor
    func testPhoto() async throws {
        let image = try ImageTestFixtures.makeOrientedUIImage(orientation: .right, scale: 3)
        let cgImage = try ImageTestFixtures.makeGray8CGImage()
        let (photo, bitmap) = try await decodeOnMainActor(image: image, cgImage: cgImage)
        XCTAssertEqual(photo, ["HELLO"])
        XCTAssertEqual(bitmap, ["HELLO"])
    }

    func testCameraInputs() async throws {
        let gray = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(try decodePixelBufferSync(gray), ["HELLO"])
        let task = try decodeSnapshotFromSyncCallback(pixelBuffer: gray)
        let snapshot = try await task.value
        let borrowed = try await decodePixelBufferAsync(makeBuffer: {
            try ImageTestFixtures.makeNV12PixelBuffer(videoRange: true)
        }, ownership: .borrow)
        let copied = try await decodePixelBufferAsync(makeBuffer: {
            try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_32BGRA)
        }, ownership: .copy)
        XCTAssertEqual(snapshot, ["HELLO"])
        XCTAssertEqual(borrowed, ["HELLO"])
        XCTAssertEqual(copied, ["HELLO"])
    }
}
