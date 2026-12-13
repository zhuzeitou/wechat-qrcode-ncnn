import Dispatch
import Foundation
import XCTest
@testable import ZZTQRCode

final class RealNativeLogTests: XCTestCase {
    private static let helloPgm = TestFixtures.renderPgmData(matrix: TestFixtures.qrV1Hello)
    private static let v2Pgm = TestFixtures.renderPgmData(matrix: TestFixtures.qrV2Test)
    private static let blankPgm = TestFixtures.createBlankPgmData(width: 24, height: 24)
    private static let corruptData = Data([0x01, 0x02, 0x03])

    override func tearDown() {
        try? QrcodeLog.setMinimumLevel(.warn)
        super.tearDown()
    }

    func testRuntimeLevelsAndPrivacy() throws {
        let events = LogBox<[QrcodeLogEvent]>([])
        let token = try QrcodeLog.subscribe { event in events.withValue { $0.append(event) } }
        defer { token.cancel() }

        try QrcodeLog.setMinimumLevel(.warn)
        do {
            let detector = try QrcodeDetector()
            defer { detector.close() }
            XCTAssertEqual(try detector.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
            XCTAssertThrowsError(try detector.detectSync(data: Self.corruptData)) { XCTAssertEqual($0 as? QrcodeError, .decodeFailed) }
        }
        XCTAssertTrue(events.value.allSatisfy { $0.level >= .warn })
        XCTAssertTrue(events.value.contains {
            $0.level == .warn && $0.error == .decodeFailed && $0.operation == "zzt_qrcode_detect_and_decode_data" &&
            $0.message.contains("encoded image decode failed") && $0.detectorID != 0 && $0.resultID == 0
        })

        events.value = []
        try QrcodeLog.setMinimumLevel(.info)
        do {
            let detector = try QrcodeDetector()
            XCTAssertEqual(try detector.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
            detector.close()
        }
        let infoEvents = events.value.filter { $0.level == .info }
        let created = try XCTUnwrap(infoEvents.first { $0.operation == "zzt_qrcode_create_detector_with_options" })
        let released = try XCTUnwrap(infoEvents.first { $0.operation == "zzt_qrcode_release_detector" })
        XCTAssertNil(created.error)
        XCTAssertTrue(created.message.contains("detector created"))
        XCTAssertNotEqual(created.detectorID, 0)
        XCTAssertEqual(created.detectorID, released.detectorID)
        XCTAssertEqual(released.resultID, 0)
        XCTAssertTrue(events.value.allSatisfy { $0.level >= .info })

        events.value = []
        try QrcodeLog.setMinimumLevel(.debug)
        do {
            let detector = try QrcodeDetector()
            defer { detector.close() }
            XCTAssertEqual(try detector.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
            XCTAssertTrue(try detector.detectSync(data: Self.blankPgm).isEmpty)
        }
        let debugEvents = events.value.filter { $0.level == .debug }
        XCTAssertEqual(debugEvents.count, 2)
        XCTAssertTrue(debugEvents.contains {
            $0.operation == "zzt_qrcode_detect_and_decode_data" && $0.message.contains("completed") && $0.message.contains("result_count=1")
        })
        XCTAssertTrue(debugEvents.contains {
            $0.operation == "zzt_qrcode_detect_and_decode_data" && $0.message.contains("completed") && $0.message.contains("result_count=0")
        })
        XCTAssertTrue(events.value.allSatisfy { $0.level >= .debug })

        events.value = []
        try QrcodeLog.setMinimumLevel(.verbose)
        do {
            let detector = try QrcodeDetector()
            defer { detector.close() }
            XCTAssertEqual(try detector.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
            XCTAssertEqual(try detector.detectSync(data: Self.v2Pgm).map(\.text), ["ZZT-QRCODE-V2-TEST-001"])
        }
        XCTAssertTrue(events.value.contains {
            $0.level == .verbose && $0.operation == "zzt_qrcode_detect_and_decode_data" && $0.message.contains("duration")
        })
        XCTAssertFalse(events.value.contains {
            $0.operation.contains("HELLO") || $0.message.contains("HELLO") ||
            $0.operation.contains("ZZT-QRCODE-V2-TEST-001") || $0.message.contains("ZZT-QRCODE-V2-TEST-001")
        })
    }

    func testRoutingPropagationAndSharedLogger() throws {
        try QrcodeLog.setMinimumLevel(.warn)
        let custom = try QrcodeLogger(minimumLevel: .debug)
        defer { custom.close() }
        let order = LogBox<[String]>([]), customEvents = LogBox<[QrcodeLogEvent]>([]), runtimeEvents = LogBox<[QrcodeLogEvent]>([])
        let customToken = try custom.subscribe { e in order.withValue { $0.append("c") }; customEvents.withValue { $0.append(e) } }
        let runtimeToken = try QrcodeLog.subscribe { e in order.withValue { $0.append("r") }; runtimeEvents.withValue { $0.append(e) } }
        defer { customToken.cancel(); runtimeToken.cancel() }

        let propDetector = try QrcodeDetector(options: QrcodeDetectorOptions(logger: custom, propagateToRuntime: true))
        defer { propDetector.close() }
        XCTAssertEqual(try propDetector.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
        XCTAssertTrue(customEvents.value.contains { $0.level == .debug && $0.message.contains("result_count=1") })
        XCTAssertTrue(runtimeEvents.value.isEmpty)

        order.value = []; customEvents.value = []; runtimeEvents.value = []
        XCTAssertThrowsError(try propDetector.detectSync(data: Self.corruptData)) { XCTAssertEqual($0 as? QrcodeError, .decodeFailed) }
        XCTAssertTrue(customEvents.value.contains { $0.level == .warn && $0.error == .decodeFailed })
        XCTAssertTrue(runtimeEvents.value.contains { $0.level == .warn && $0.error == .decodeFailed })
        XCTAssertEqual(order.value.first, "c")

        runtimeEvents.value = []; customEvents.value = []
        let runtimeOnlyProp = try QrcodeDetector(options: QrcodeDetectorOptions(logger: nil, propagateToRuntime: true))
        defer { runtimeOnlyProp.close() }
        XCTAssertThrowsError(try runtimeOnlyProp.detectSync(data: Self.corruptData)) { XCTAssertEqual($0 as? QrcodeError, .decodeFailed) }
        XCTAssertTrue(customEvents.value.isEmpty)
        XCTAssertTrue(runtimeEvents.value.contains { $0.level == .warn && $0.error == .decodeFailed })

        let shared = try QrcodeLogger(minimumLevel: .info)
        let sharedEvents = LogBox<[QrcodeLogEvent]>([])
        let sharedToken = try shared.subscribe { e in sharedEvents.withValue { $0.append(e) } }
        defer { sharedToken.cancel() }

        let first = try QrcodeDetector(options: QrcodeDetectorOptions(logger: shared))
        let second = try QrcodeDetector(options: QrcodeDetectorOptions(logger: shared))
        defer { second.close() }
        _ = try? first.detectSync(data: Self.corruptData)
        _ = try? second.detectSync(data: Self.corruptData)
        let detectorIDs = Set(sharedEvents.value.filter { $0.level == .warn }.map(\.detectorID))
        XCTAssertEqual(detectorIDs.count, 2)
        XCTAssertFalse(detectorIDs.contains(0))

        first.close()
        XCTAssertTrue(sharedEvents.value.contains { $0.operation == "zzt_qrcode_release_detector" })

        sharedEvents.value = []
        XCTAssertEqual(try second.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
        _ = try? second.detectSync(data: Self.corruptData)
        XCTAssertTrue(sharedEvents.value.contains { $0.level == .warn && $0.error == .decodeFailed })

        shared.close()
        sharedEvents.value = []; runtimeEvents.value = []
        XCTAssertEqual(try second.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
        _ = try? second.detectSync(data: Self.corruptData)
        XCTAssertTrue(sharedEvents.value.isEmpty)
        XCTAssertTrue(runtimeEvents.value.isEmpty)
        XCTAssertThrowsError(try QrcodeDetector(options: QrcodeDetectorOptions(logger: shared))) {
            XCTAssertEqual($0 as? QrcodeError, .invalidHandle)
        }
    }

    func testLiveNativeReentrantCancelSetLevelCloseAndDetect() throws {
        try QrcodeLog.setMinimumLevel(.warn)

        do {
            let detector = try QrcodeDetector()
            defer { detector.close() }
            let entered = DispatchSemaphore(value: 0), allowReentrant = DispatchSemaphore(value: 0), reentrantDone = DispatchSemaphore(value: 0)
            let subBox = LogBox<QrcodeLogSubscription?>(nil), captured = LogBox<[QrcodeLogEvent]>([])
            let subscription = try QrcodeLog.subscribe { event in
                let isFirst = captured.withValue { list -> Bool in let first = list.isEmpty; list.append(event); return first }
                guard isFirst else { return }
                entered.signal()
                XCTAssertEqual(allowReentrant.wait(timeout: .now() + .seconds(5)), .success)
                let token = subBox.withValue { current -> QrcodeLogSubscription? in defer { current = nil }; return current }
                token?.cancel()
                reentrantDone.signal()
            }
            subBox.value = subscription
            defer {
                let token = subBox.withValue { current -> QrcodeLogSubscription? in defer { current = nil }; return current }
                token?.cancel()
                subscription.cancel()
            }

            let group = DispatchGroup()
            DispatchQueue.global().async(group: group) { _ = try? detector.detectSync(data: Self.corruptData) }
            XCTAssertEqual(entered.wait(timeout: .now() + .seconds(5)), .success)
            DispatchQueue.global().async(group: group) { subscription.cancel() }
            allowReentrant.signal()
            XCTAssertEqual(reentrantDone.wait(timeout: .now() + .seconds(5)), .success)
            XCTAssertEqual(group.wait(timeout: .now() + .seconds(5)), .success)
            XCTAssertTrue(subscription.isCancelled)
            XCTAssertEqual(captured.value.count, 1)
            _ = try? detector.detectSync(data: Self.corruptData)
            XCTAssertEqual(captured.value.count, 1)
        }

        do {
            let logger = try QrcodeLogger(minimumLevel: .debug)
            defer { logger.close() }
            let events = LogBox<[QrcodeLogEvent]>([]), levelError = LogBox<Error?>(nil)
            let subscription = try logger.subscribe { [weak logger] event in
                let isFirst = events.withValue { list -> Bool in let first = list.isEmpty; list.append(event); return first }
                if isFirst, let logger { do { try logger.setMinimumLevel(.error) } catch { levelError.value = error } }
            }
            defer { subscription.cancel() }
            let detector = try QrcodeDetector(options: QrcodeDetectorOptions(logger: logger))
            defer { detector.close() }
            XCTAssertNil(levelError.value)
            XCTAssertEqual(events.value.count, 1)
            XCTAssertEqual(try detector.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
            _ = try? detector.detectSync(data: Self.corruptData)
            XCTAssertEqual(events.value.count, 1)
        }

        do {
            let logger = try QrcodeLogger(minimumLevel: .info)
            let events = LogBox<[QrcodeLogEvent]>([])
            let subscription = try logger.subscribe { [weak logger] event in events.withValue { $0.append(event) }; logger?.close() }
            defer { subscription.cancel() }
            let detector = try QrcodeDetector(options: QrcodeDetectorOptions(logger: logger))
            defer { detector.close() }
            XCTAssertTrue(logger.isClosed)
            XCTAssertTrue(subscription.isCancelled)
            XCTAssertEqual(events.value.count, 1)
            XCTAssertEqual(events.value.first?.operation, "zzt_qrcode_create_detector_with_options")
            XCTAssertEqual(try detector.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
        }

        do {
            let detector = try QrcodeDetector()
            defer { detector.close() }
            let events = LogBox<[QrcodeLogEvent]>([])
            let subscription = try QrcodeLog.subscribe { [weak detector] event in
                let isFirst = events.withValue { list -> Bool in let first = list.isEmpty; list.append(event); return first }
                if isFirst, let detector { detector.close(); _ = try? detector.detectSync(data: Data()) }
            }
            defer { subscription.cancel() }
            XCTAssertThrowsError(try detector.detectSync(data: Self.corruptData)) { XCTAssertEqual($0 as? QrcodeError, .decodeFailed) }
            XCTAssertTrue(detector.isClosed)
            XCTAssertFalse(events.value.isEmpty)
            XCTAssertFalse(events.value.contains { $0.operation.hasPrefix("QrcodeDetector.") })
        }
    }

    func testConcurrentLoggerCloseVsDetectorCreationAndDetection() throws {
        let workers = 4
        for _ in 0..<4 {
            let logger = try QrcodeLogger(minimumLevel: .warn)
            let options = QrcodeDetectorOptions(logger: logger)
            let ready = DispatchGroup(), start = DispatchSemaphore(value: 0), done = DispatchGroup()
            let created = LogBox(0), rejected = LogBox(0), unexpected = LogBox<[String]>([])

            for _ in 0..<workers {
                ready.enter()
                DispatchQueue.global().async(group: done) {
                    ready.leave()
                    guard start.wait(timeout: .now() + .seconds(5)) == .success else {
                        unexpected.withValue { $0.append("Worker start timeout") }; return
                    }
                    do {
                        let detector = try QrcodeDetector(options: options)
                        defer { detector.close() }
                        if try detector.detectSync(data: Self.helloPgm).map(\.text) != ["HELLO"] {
                            unexpected.withValue { $0.append("Unexpected decode output") }
                        }
                        created.withValue { $0 += 1 }
                    } catch QrcodeError.invalidHandle {
                        rejected.withValue { $0 += 1 }
                    } catch { unexpected.withValue { $0.append("Unexpected error: \(error)") } }
                }
            }
            ready.enter()
            DispatchQueue.global().async(group: done) {
                ready.leave()
                guard start.wait(timeout: .now() + .seconds(5)) == .success else {
                    unexpected.withValue { $0.append("Closer start timeout") }; return
                }
                logger.close()
            }
            XCTAssertEqual(ready.wait(timeout: .now() + .seconds(5)), .success)
            for _ in 0..<(workers + 1) { start.signal() }
            XCTAssertEqual(done.wait(timeout: .now() + .seconds(5)), .success)
            XCTAssertTrue(unexpected.value.isEmpty, unexpected.value.joined(separator: "; "))
            XCTAssertTrue(logger.isClosed)
            XCTAssertEqual(created.value + rejected.value, workers)
        }
    }

    func testLiveMainActorSubscriptions() async throws {
        try QrcodeLog.setMinimumLevel(.warn)
        let custom = try QrcodeLogger(minimumLevel: .debug)
        defer { custom.close() }
        let customEvents = LogBox<[QrcodeLogEvent]>([]), runtimeEvents = LogBox<[QrcodeLogEvent]>([])
        let customDebugGate = DispatchSemaphore(value: 0), customWarnGate = DispatchSemaphore(value: 0), runtimeWarnGate = DispatchSemaphore(value: 0)

        let customToken = try custom.subscribeOnMainActor { event in
            MainActor.assertIsolated()
            customEvents.withValue { $0.append(event) }
            if event.level == .debug && event.operation == "zzt_qrcode_detect_and_decode_data" { customDebugGate.signal() }
            else if event.level == .warn && event.error == .decodeFailed { customWarnGate.signal() }
        }
        let runtimeToken = try QrcodeLog.subscribeOnMainActor { event in
            MainActor.assertIsolated()
            runtimeEvents.withValue { $0.append(event) }
            if event.level == .warn && event.error == .decodeFailed { runtimeWarnGate.signal() }
        }
        defer { customToken.cancel(); runtimeToken.cancel() }

        let detector = try QrcodeDetector(options: QrcodeDetectorOptions(logger: custom, propagateToRuntime: true))
        defer { detector.close() }
        XCTAssertEqual(try detector.detectSync(data: Self.helloPgm).map(\.text), ["HELLO"])
        XCTAssertThrowsError(try detector.detectSync(data: Self.corruptData)) { XCTAssertEqual($0 as? QrcodeError, .decodeFailed) }

        guard await awaitGate(customDebugGate, "custom MainActor debug"),
              await awaitGate(customWarnGate, "custom MainActor warn"),
              await awaitGate(runtimeWarnGate, "runtime MainActor warn") else { return }
        XCTAssertTrue(customEvents.value.contains { $0.level == .debug && $0.message.contains("result_count=1") })
        XCTAssertTrue(customEvents.value.contains { $0.level == .warn && $0.error == .decodeFailed })
        XCTAssertTrue(runtimeEvents.value.contains { $0.level == .warn && $0.error == .decodeFailed })
        XCTAssertTrue(runtimeEvents.value.allSatisfy { $0.level >= .warn })
    }
}
