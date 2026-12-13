import Foundation
import XCTest
@testable import ZZTQRCode

final class LoggerRoutingTests: XCTestCase {
    func testDetectorOptions() throws {
        let logs = FakeNativeLogBridge()
        let logger = try QrcodeLogger(bridge: logs)
        defer { logger.close() }
        let handle = try XCTUnwrap(logs.activeLoggerHandles.first)
        for destination in [nil, logger] {
            for propagate in [false, true] {
                let bridge = FakeNativeBridge()
                let options = QrcodeDetectorOptions(logger: destination, propagateToRuntime: propagate)
                let detector = try QrcodeDetector(options: options, bridge: bridge)
                defer { detector.close() }
                let actual = try XCTUnwrap(bridge.recordedCreateOptions.first)
                XCTAssertEqual(actual.logger, destination == nil ? nil : handle)
                XCTAssertEqual(actual.propagateToRuntime, propagate)
            }
        }
    }

    func testDetectorsAndSharedLoggerCloseIndependently() async throws {
        let logs = FakeNativeLogBridge()
        let logger = try QrcodeLogger(bridge: logs)
        let options = QrcodeDetectorOptions(logger: logger)
        let bridge = FakeNativeBridge(rows: [.init(text: "SHARED-OK")])
        let first = try QrcodeDetector(options: options, bridge: bridge)
        let second = try QrcodeDetector(options: options, bridge: bridge)
        defer { second.close() }
        let subscription = try logger.subscribe { _ in XCTFail("Unexpected diagnostic") }
        defer { subscription.cancel() }
        first.close()
        XCTAssertFalse(logger.isClosed)
        XCTAssertFalse(subscription.isCancelled)
        XCTAssertEqual(try second.detectSync(data: Data([1])).map(\.text), ["SHARED-OK"])
        logger.close()
        XCTAssertTrue(subscription.isCancelled)
        XCTAssertEqual(logs.releaseLoggerCalls, 1)
        XCTAssertEqual(logs.prematureLoggerReleases, 0)
        XCTAssertEqual(try second.detectSync(pixels: Data([1]), format: .gray, width: 1, height: 1).map(\.text), ["SHARED-OK"])
        let results = try await second.detect(data: Data([2]))
        XCTAssertEqual(results.map(\.text), ["SHARED-OK"])
        XCTAssertEqual(bridge.invalidDetectorUses, 0)
    }
}
