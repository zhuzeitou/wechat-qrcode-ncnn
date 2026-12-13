#if canImport(CoreGraphics) && canImport(Darwin)
import CoreGraphics
#endif
#if canImport(CoreVideo)
import CoreVideo
#endif
import Foundation
#if canImport(UIKit)
import UIKit
#endif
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

    func testWrapperRoutingLevelsAndClosedLoggerIsolation() throws {
        let logBridge = FakeNativeLogBridge()
        for useCustom in [false, true] {
            for propagate in [false, true] {
                let runtime = makeRuntimeSink(.verbose)
                let custom = try QrcodeLogger(minimumLevel: .verbose, bridge: logBridge)
                defer { custom.close() }
                let order = LogBox<[String]>([]), rtEvents = LogBox<[QrcodeLogEvent]>([]), customEvents = LogBox<[QrcodeLogEvent]>([])
                let rtTok = try runtime.subscribe { e in order.withValue { $0.append("r") }; rtEvents.withValue { $0.append(e) } }
                let cTok = try custom.subscribe { e in order.withValue { $0.append("c") }; customEvents.withValue { $0.append(e) } }
                defer { rtTok.cancel(); cTok.cancel() }
                let detector = try QrcodeDetector(options: QrcodeDetectorOptions(logger: useCustom ? custom : nil, propagateToRuntime: propagate),
                                                  bridge: FakeNativeBridge(), runtimeSink: runtime)
                defer { detector.close() }
                assertThrowsQrcode(.invalidArgument, "empty data") { _ = try detector.detectSync(data: Data()) }
                let expected: [(QrcodeLogLevel, QrcodeError, String)] = [(.warn, .invalidArgument, "QrcodeDetector.detectSync(data:)")]
                assertEvents(customEvents.value, useCustom ? expected : [])
                assertEvents(rtEvents.value, (!useCustom || propagate) ? expected : [])
                if useCustom && propagate { XCTAssertEqual(order.value, ["c", "r"]) }
            }
        }
        for (cLevel, rLevel, expectCustom, expectRuntime) in [(QrcodeLogLevel.error, QrcodeLogLevel.warn, false, true), (.warn, .error, true, false)] {
            let runtime = makeRuntimeSink(rLevel), custom = try QrcodeLogger(minimumLevel: cLevel, bridge: logBridge)
            defer { custom.close() }
            let rtEvents = LogBox<[QrcodeLogEvent]>([]), customEvents = LogBox<[QrcodeLogEvent]>([])
            let rtTok = try runtime.subscribe { e in rtEvents.withValue { $0.append(e) } }
            let cTok = try custom.subscribe { e in customEvents.withValue { $0.append(e) } }
            defer { rtTok.cancel(); cTok.cancel() }
            let detector = try QrcodeDetector(options: QrcodeDetectorOptions(logger: custom, propagateToRuntime: true),
                                              bridge: FakeNativeBridge(), runtimeSink: runtime)
            defer { detector.close() }
            assertThrowsQrcode(.invalidArgument, "filter") { _ = try detector.detectSync(data: Data()) }
            XCTAssertEqual(customEvents.value.count, expectCustom ? 1 : 0)
            XCTAssertEqual(rtEvents.value.count, expectRuntime ? 1 : 0)
        }
        for propagate in [false, true] {
            let runtime = makeRuntimeSink(.verbose), rtEvents = LogBox<[QrcodeLogEvent]>([])
            let rtTok = try runtime.subscribe { e in rtEvents.withValue { $0.append(e) } }
            defer { rtTok.cancel() }
            let custom = try QrcodeLogger(minimumLevel: .verbose, bridge: logBridge)
            let detector = try QrcodeDetector(options: QrcodeDetectorOptions(logger: custom, propagateToRuntime: propagate),
                                              bridge: FakeNativeBridge(), runtimeSink: runtime)
            defer { detector.close() }
            custom.close()
            assertThrowsQrcode(.invalidArgument, "open detector") { _ = try detector.detectSync(data: Data()) }
            assertThrowsQrcode(.invalidHandle, "closed init") {
                _ = try QrcodeDetector(options: QrcodeDetectorOptions(logger: custom, propagateToRuntime: propagate),
                                       bridge: FakeNativeBridge(), runtimeSink: runtime)
            }
            assertEvents(rtEvents.value, propagate ? [
                (.warn, .invalidArgument, "QrcodeDetector.detectSync(data:)"), (.warn, .invalidHandle, "QrcodeDetector.init")
            ] : [])
        }
    }

    func testNativeSilenceContractViolationsAndInvalidPixels() async throws {
        let runtime = makeRuntimeSink(.verbose), events = LogBox<[QrcodeLogEvent]>([])
        let token = try runtime.subscribe { e in events.withValue { $0.append(e) } }
        defer { token.cancel() }
        assertThrowsQrcode(.outOfMemory, "create") { _ = try QrcodeDetector(bridge: FakeNativeBridge(createStatus: -6), runtimeSink: runtime) }
        for (bridge, expected) in [
            (FakeNativeBridge(detectStatus: -4), QrcodeError.decodeFailed),
            (FakeNativeBridge(rows: [.init(text: "A")], sizeStatus: -1), .invalidHandle),
            (FakeNativeBridge(rows: [.init(text: "A")], textProbeStatus: -2), .invalidIndex),
            (FakeNativeBridge(rows: [.init(text: "A", points: [1, 2])], pointsFillStatus: -3), .bufferTooSmall),
        ] {
            let detector = try QrcodeDetector(bridge: bridge, runtimeSink: runtime)
            defer { detector.close() }
            assertThrowsQrcode(expected, "native error") { _ = try detector.detectSync(data: Data([1])) }
        }
        XCTAssertTrue(events.value.isEmpty)
        assertThrowsQrcode(.internalError, "nil detector") {
            _ = try QrcodeDetector(bridge: FakeNativeBridge(createStatus: 0, nilDetector: true), runtimeSink: runtime)
        }
        for bridge in [
            FakeNativeBridge(nilResult: true),
            FakeNativeBridge(rows: [.init(text: "A")], sizeOverride: -1),
            FakeNativeBridge(rows: [.init(text: "A")], textProbeSizeOverride: 0),
            FakeNativeBridge(rows: [.init(text: "A", points: [1, 2])], pointsProbeSizeOverride: 3),
        ] {
            let detector = try QrcodeDetector(bridge: bridge, runtimeSink: runtime)
            defer { detector.close() }
            assertThrowsQrcode(.internalError, "contract") { _ = try detector.detectSync(data: Data([1])) }
        }
        let detector = try QrcodeDetector(bridge: FakeNativeBridge(), runtimeSink: runtime)
        assertThrowsQrcode(.invalidArgument, "empty pixels") { _ = try detector.detectSync(pixels: Data(), format: .gray, width: 1, height: 1) }
        assertThrowsQrcode(.invalidArgument, "nil base") {
            _ = try detector.detectSync(pixels: UnsafeRawBufferPointer(start: nil, count: 0), format: .gray, width: 1, height: 1)
        }
        await expectAsyncError(expected: .invalidArgument, "async pixels") { try await detector.detect(pixels: Data([1]), format: .gray, width: 0, height: 1) }
        detector.close()
        assertThrowsQrcode(.invalidHandle, "closed") { _ = try detector.detectSync(data: Data([1])) }
        assertEvents(events.value, [
            (.error, .internalError, "QrcodeDetector.init"),
            (.error, .internalError, "ResultParser.parseAndRelease"), (.error, .internalError, "ResultParser.parseAndRelease"),
            (.error, .internalError, "ResultParser.parseAndRelease"), (.error, .internalError, "ResultParser.parseAndRelease"),
            (.warn, .invalidArgument, "QrcodeDetector.detectSync(pixels:)"), (.warn, .invalidArgument, "QrcodeDetector.detectSync(pixels:)"),
            (.warn, .invalidArgument, "QrcodeDetector.detect(pixels:)"), (.warn, .invalidHandle, "QrcodeDetector.detectSync(data:)"),
        ])
    }

    func testCancellationPrivacyAndSelfCrossRecursion() async throws {
        let runtime = makeRuntimeSink(.verbose), events = LogBox<[QrcodeLogEvent]>([])
        let rtTok = try runtime.subscribe { e in events.withValue { $0.append(e) } }
        defer { rtTok.cancel() }
        let enqueued = DispatchSemaphore(value: 0)
        let (blocked, entered, allowExit) = makeBlockedBridge(text: "OK")
        let detector = try QrcodeDetector(bridge: blocked, runtimeSink: runtime) { enqueued.signal() }
        defer { allowExit.signal(); detector.close() }
        let pre = Task { withUnsafeCurrentTask { $0?.cancel() }; return try await detector.detect(data: Data([1])) }
        await expectAsyncError("pre-cancelled") { try await pre.value }
        let first = Task { try await detector.detect(data: Data([1])) }
        guard await awaitGate(entered, "blocked detect") else { return }
        let queued = Task { try await detector.detect(data: Data([2])) }
        guard await awaitGate(enqueued, "enqueue 1"), await awaitGate(enqueued, "enqueue 2") else { return }
        queued.cancel()
        await expectAsyncError("queued cancel") { try await queued.value }
        allowExit.signal(); _ = try await first.value
        XCTAssertTrue(events.value.isEmpty)

        assertThrowsQrcode(.invalidArgument, "http") { _ = try detector.detectSync(fileURL: try XCTUnwrap(URL(string: "https://example.com/secret-token"))) }
        await expectAsyncError(expected: .invalidArgument, "nul") { try await detector.detect(fileURL: try XCTUnwrap(URL(string: "file:///private/secret%00file"))) }
        assertEvents(events.value, [(.warn, .invalidArgument, "QrcodeDetector.detectSync(fileURL:)"), (.warn, .invalidArgument, "QrcodeDetector.detect(fileURL:)")])
        for lowered in events.value.map({ $0.message.lowercased() }) {
            XCTAssertFalse(lowered.contains("secret") || lowered.contains("private") || lowered.contains("example.com"))
        }

        events.withValue { $0.removeAll() }
        let logBridge = FakeNativeLogBridge()
        let loggerA = try QrcodeLogger(minimumLevel: .verbose, bridge: logBridge), loggerB = try QrcodeLogger(minimumLevel: .verbose, bridge: logBridge)
        defer { loggerA.close(); loggerB.close() }
        let detA = try QrcodeDetector(options: QrcodeDetectorOptions(logger: loggerA), bridge: FakeNativeBridge(), runtimeSink: runtime)
        let detB = try QrcodeDetector(options: QrcodeDetectorOptions(logger: loggerB), bridge: FakeNativeBridge(), runtimeSink: runtime)
        let detR = try QrcodeDetector(bridge: FakeNativeBridge(), runtimeSink: runtime)
        defer { detA.close(); detB.close(); detR.close() }
        let eventsA = LogBox<[QrcodeLogEvent]>([]), eventsB = LogBox<[QrcodeLogEvent]>([])
        let tokB = try loggerB.subscribe { e in eventsB.withValue { $0.append(e) } }
        let tokA = try loggerA.subscribe { e in
            eventsA.withValue { $0.append(e) }
            _ = try? detA.detectSync(data: Data()); _ = try? detB.detectSync(data: Data()); _ = try? detR.detectSync(data: Data())
        }
        defer { tokA.cancel(); tokB.cancel() }
        assertThrowsQrcode(.invalidArgument, "outer") { _ = try detA.detectSync(pixels: Data(), format: .gray, width: 1, height: 1) }
        XCTAssertEqual(eventsA.value.map(\.operation), ["QrcodeDetector.detectSync(pixels:)"])
        XCTAssertEqual(eventsB.value.map(\.operation), ["QrcodeDetector.detectSync(data:)"])
        XCTAssertEqual(events.value.map(\.operation), ["QrcodeDetector.detectSync(data:)"])
    }

    #if canImport(CoreVideo)
    func testCoreVideoWrapperDiagnostics() async throws {
        let runtime = makeRuntimeSink(.verbose), logger = try QrcodeLogger(minimumLevel: .verbose, bridge: FakeNativeLogBridge())
        defer { logger.close() }
        let events = LogBox<[QrcodeLogEvent]>([]), rtEvents = LogBox<[QrcodeLogEvent]>([])
        let tok = try logger.subscribe { e in events.withValue { $0.append(e) } }, rtTok = try runtime.subscribe { e in rtEvents.withValue { $0.append(e) } }
        defer { tok.cancel(); rtTok.cancel() }
        let detector = try QrcodeDetector(options: QrcodeDetectorOptions(logger: logger), bridge: FakeNativeBridge(), runtimeSink: runtime)
        defer { detector.close() }
        let unsupported = try ImageTestFixtures.makeUnsupportedCVPixelBuffer()
        assertThrowsQrcode(.invalidArgument, "snapshot") { _ = try QrcodePixelSnapshot(copying: unsupported) }
        XCTAssertTrue(events.value.isEmpty && rtEvents.value.isEmpty)
        assertThrowsQrcode(.invalidArgument, "sync unsupported") { _ = try detector.detectSync(pixelBuffer: unsupported) }
        await expectAsyncError(expected: .invalidArgument, "copy unsupported") {
            try await detector.detect(pixelBuffer: try ImageTestFixtures.makeUnsupportedCVPixelBuffer(), ownership: .copy)
        }
        let valid = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        assertThrowsQrcode(.internalError, "sync lock") { _ = try detector.detectSync(pixelBuffer: valid, accessor: TrackingPixelBufferAccessor(.lock)) }
        await expectAsyncError(expected: .internalError, "copy lock") {
            try await detector.detect(pixelBuffer: try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8),
                                      ownership: .copy, accessor: TrackingPixelBufferAccessor(.lock))
        }
        XCTAssertTrue(rtEvents.value.isEmpty)
        assertEvents(events.value, [
            (.warn, .invalidArgument, "QrcodeDetector.detectSync(pixelBuffer:)"), (.warn, .invalidArgument, "QrcodeDetector.detect(pixelBuffer:)"),
            (.error, .internalError, "QrcodeDetector.detectSync(pixelBuffer:)"), (.error, .internalError, "QrcodeDetector.detect(pixelBuffer:)"),
        ])
    }
    #endif

    #if canImport(UIKit)
    func testUIKitWrapperDiagnostics() async throws {
        let runtime = makeRuntimeSink(.verbose), events = LogBox<[QrcodeLogEvent]>([])
        let token = try runtime.subscribe { e in events.withValue { $0.append(e) } }
        defer { token.cancel() }
        let detector = try QrcodeDetector(bridge: FakeNativeBridge(), runtimeSink: runtime)
        defer { detector.close() }
        assertThrowsQrcode(.invalidArgument, "sync empty") { _ = try detector.detectSync(image: UIImage()) }
        await expectAsyncError(expected: .invalidArgument, "async empty") { try await detector.detect(image: UIImage()) }
        assertEvents(events.value, [(.warn, .invalidArgument, "QrcodeDetector.detectSync(image:)"), (.warn, .invalidArgument, "QrcodeDetector.detect(image:)")])
    }
    #endif

    #if canImport(CoreGraphics) && canImport(Darwin)
    func testCoreGraphicsWrapperDiagnostics() async throws {
        let runtime = makeRuntimeSink(.verbose), events = LogBox<[QrcodeLogEvent]>([])
        let token = try runtime.subscribe { e in events.withValue { $0.append(e) } }
        defer { token.cancel() }
        let detector = try QrcodeDetector(bridge: FakeNativeBridge(), runtimeSink: runtime)
        defer { detector.close() }
        let mask = try ImageTestFixtures.makeImageMask(width: 32, height: 32)
        assertThrowsQrcode(.invalidArgument, "sync mask") { _ = try detector.detectSync(cgImage: mask) }
        await expectAsyncError(expected: .invalidArgument, "async mask") {
            try await detector.detect(cgImage: try ImageTestFixtures.makeImageMask(width: 32, height: 32))
        }
        assertEvents(events.value, [(.warn, .invalidArgument, "QrcodeDetector.detectSync(cgImage:)"), (.warn, .invalidArgument, "QrcodeDetector.detect(cgImage:)")])
    }
    #endif

    private func makeRuntimeSink(_ level: QrcodeLogLevel) -> ManagedLogSink {
        ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: FakeNativeLogBridge()), minimumLevel: level)
    }

    private func assertEvents(_ actual: [QrcodeLogEvent], _ expected: [(QrcodeLogLevel, QrcodeError, String)],
                              file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(actual.count, expected.count, file: file, line: line)
        for (event, (level, error, op)) in zip(actual, expected) {
            XCTAssertEqual(event.level, level, op, file: file, line: line)
            XCTAssertEqual(event.error, error, op, file: file, line: line)
            XCTAssertEqual(event.errorCode, error.rawCode, op, file: file, line: line)
            XCTAssertEqual(event.operation, op, file: file, line: line)
            XCTAssertEqual(event.detectorID, 0, op, file: file, line: line)
            XCTAssertEqual(event.resultID, 0, op, file: file, line: line)
            XCTAssertFalse(event.message.isEmpty, op, file: file, line: line)
        }
    }

    private func assertThrowsQrcode(_ expected: QrcodeError, _ message: String, file: StaticString = #filePath, line: UInt = #line, _ body: () throws -> Void) {
        XCTAssertThrowsError(try body(), message, file: file, line: line) { XCTAssertEqual($0 as? QrcodeError, expected, message, file: file, line: line) }
    }
}
