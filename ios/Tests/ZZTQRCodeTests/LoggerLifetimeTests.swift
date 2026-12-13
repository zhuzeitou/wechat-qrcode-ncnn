import Dispatch
import Foundation
import XCTest
@testable import ZZTQRCode

private final class WeakBox<Object: AnyObject>: @unchecked Sendable {
    private let lock = NSLock()
    private weak var object: Object?

    init(_ object: Object? = nil) {
        self.object = object
    }

    var value: Object? {
        get { lock.synchronized { object } }
        set { lock.synchronized { object = newValue } }
    }
}

final class LoggerLifetimeTests: XCTestCase {
    func testInitFailuresAndStrayHandleCleanup() {
        let cases: [(
            name: String,
            createStatus: Int32,
            nilLogger: Bool?,
            expectedError: QrcodeError,
            expectedReleases: Int
        )] = [
            ("outOfMemoryNilHandle", -6, nil, .outOfMemory, 0),
            ("internalErrorNilHandle", -7, nil, .internalError, 0),
            ("zeroStatusNilHandle", 0, true, .internalError, 0),
            ("outOfMemoryStrayHandle", -6, false, .outOfMemory, 1),
            ("invalidArgumentStrayHandle", -5, false, .invalidArgument, 1),
        ]

        for entry in cases {
            let logBridge = FakeNativeLogBridge(createStatus: entry.createStatus, nilLogger: entry.nilLogger)
            assertThrowsQrcodeError(entry.expectedError, entry.name) {
                _ = try QrcodeLogger(bridge: logBridge)
            }
            XCTAssertEqual(logBridge.createLoggerCalls, 1, entry.name)
            XCTAssertEqual(logBridge.releaseLoggerCalls, entry.expectedReleases, entry.name)
            XCTAssertEqual(logBridge.activeLoggerCount, 0, entry.name)
            XCTAssertEqual(logBridge.invalidLoggerReleases, 0, entry.name)
        }
    }

    func testZeroSubscriberCloseIsIdempotentAndPostCloseOperationsReject() throws {
        let logBridge = FakeNativeLogBridge()
        let detectorBridge = FakeNativeBridge()
        let logger = try QrcodeLogger(minimumLevel: .debug, bridge: logBridge)

        XCTAssertFalse(logger.isClosed)
        XCTAssertEqual(logger.minimumLevel, .debug)
        XCTAssertEqual(logBridge.createLoggerCalls, 1)
        XCTAssertEqual(logBridge.activeLoggerCount, 1)
        XCTAssertEqual(logBridge.addLoggerSinkCalls, 0)

        logger.close()
        logger.close()

        XCTAssertTrue(logger.isClosed)
        XCTAssertTrue(logger.isQuiescedForTesting)
        XCTAssertEqual(logBridge.addLoggerSinkCalls, 0)
        XCTAssertEqual(logBridge.removeLoggerSinkCalls, 0)
        XCTAssertEqual(logBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(logBridge.activeLoggerCount, 0)
        XCTAssertEqual(logBridge.invalidLoggerReleases, 0)

        assertThrowsQrcodeError(.invalidHandle, "setMinimumLevel") {
            try logger.setMinimumLevel(.error)
        }
        assertThrowsQrcodeError(.invalidHandle, "subscribe") {
            _ = try logger.subscribe { _ in }
        }
        assertThrowsQrcodeError(.invalidHandle, "subscribeOnMainActor") {
            _ = try logger.subscribeOnMainActor { _ in }
        }
        assertThrowsQrcodeError(.invalidHandle, "detectorInit") {
            _ = try QrcodeDetector(options: QrcodeDetectorOptions(logger: logger), bridge: detectorBridge)
        }

        XCTAssertEqual(detectorBridge.createDetectorCalls, 0)
        XCTAssertEqual(logBridge.addLoggerSinkCalls, 0)
        XCTAssertEqual(logBridge.invalidLoggerUses, 0)
    }

    func testDeferredDestroyDelaysReleaseUntilSinkQuiesces() throws {
        let logBridge = FakeNativeLogBridge(destroyMode: .deferred)
        let logger = try QrcodeLogger(bridge: logBridge)
        let token = try logger.subscribe { _ in logger.close() }
        let event = QrcodeLogEvent(level: .warn, errorCode: 0, operation: "create", message: "fallback")
        let handle = try XCTUnwrap(logBridge.activeLoggerHandles.first)
        // Only callback-origin removal may return ahead of destroy_user_data.
        logBridge.emitLogger(handle, event: event)
        XCTAssertTrue(logger.isClosed)
        XCTAssertTrue(token.isCancelled)
        XCTAssertFalse(logger.isQuiescedForTesting)
        XCTAssertEqual(logBridge.removeLoggerSinkCalls, 1)
        XCTAssertEqual(logBridge.pendingDeferredDestroyCount, 1)
        XCTAssertEqual(logBridge.releaseLoggerCalls, 0)
        XCTAssertEqual(logBridge.activeLoggerCount, 1)

        XCTAssertEqual(logBridge.completeAllDeferredDestroys(), 1)
        XCTAssertTrue(logger.isQuiescedForTesting)
        XCTAssertEqual(logBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(logBridge.activeLoggerCount, 0)
        XCTAssertEqual(logBridge.prematureLoggerReleases, 0)

        // End borrow before sink quiescence still delays release until deferred destroy completes.
        let combinedBridge = FakeNativeLogBridge(destroyMode: .deferred)
        let combinedLogger = try QrcodeLogger(bridge: combinedBridge)
        let combinedToken = try combinedLogger.subscribe { _ in combinedLogger.close() }
        let detectorBridge = FakeNativeBridge(onCreateDetector: { handle, _ in
            guard let handle else { return XCTFail("Missing borrowed logger") }
            combinedBridge.emitLogger(handle, event: event)
        })
        let detector = try QrcodeDetector(
            options: QrcodeDetectorOptions(logger: combinedLogger),
            bridge: detectorBridge
        )
        defer { detector.close() }

        XCTAssertTrue(combinedLogger.isClosed)
        XCTAssertTrue(combinedToken.isCancelled)
        XCTAssertFalse(combinedLogger.isQuiescedForTesting)
        XCTAssertEqual(combinedBridge.releaseLoggerCalls, 0)
        XCTAssertEqual(combinedBridge.completeAllDeferredDestroys(), 1)
        XCTAssertTrue(combinedLogger.isQuiescedForTesting)
        XCTAssertEqual(combinedBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(combinedBridge.prematureLoggerReleases, 0)
    }

    func testZeroARCRetainCyclesOnDeinitAndClosureCapture() throws {
        let bareBridge = FakeNativeLogBridge()
        let weakBare = WeakBox<QrcodeLogger>()
        try createAndDropBareLogger(bridge: bareBridge, weakLogger: weakBare)
        XCTAssertNil(weakBare.value)
        XCTAssertEqual(bareBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(bareBridge.activeLoggerCount, 0)
        XCTAssertEqual(bareBridge.invalidLoggerReleases, 0)

        let unclosedBridge = FakeNativeLogBridge()
        let weakUnclosed = WeakBox<QrcodeLogger>()
        let retainedToken = try createAndDropLoggerWithSubscription(
            bridge: unclosedBridge,
            weakLogger: weakUnclosed
        )
        XCTAssertNil(weakUnclosed.value)
        XCTAssertTrue(retainedToken.isCancelled)
        XCTAssertEqual(unclosedBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(unclosedBridge.activeLoggerCount, 0)
        XCTAssertEqual(unclosedBridge.invalidLoggerReleases, 0)

        let cancelBridge = FakeNativeLogBridge()
        let weakCapturedCancel = WeakBox<QrcodeLogger>()
        let capturedToken = try createLoggerWithSelfCapturingSubscription(
            bridge: cancelBridge,
            weakLogger: weakCapturedCancel,
            closeBeforeReturn: false
        )
        XCTAssertNotNil(weakCapturedCancel.value)
        XCTAssertEqual(cancelBridge.releaseLoggerCalls, 0)
        capturedToken.cancel()
        XCTAssertNil(weakCapturedCancel.value)
        XCTAssertEqual(cancelBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(cancelBridge.activeLoggerCount, 0)

        let closeBridge = FakeNativeLogBridge()
        let weakCapturedClose = WeakBox<QrcodeLogger>()
        let heldToken = try createLoggerWithSelfCapturingSubscription(
            bridge: closeBridge,
            weakLogger: weakCapturedClose,
            closeBeforeReturn: true
        )
        XCTAssertTrue(heldToken.isCancelled)
        XCTAssertNil(weakCapturedClose.value)
        XCTAssertEqual(closeBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(closeBridge.activeLoggerCount, 0)
    }

    func testReentrantCloseDuringDetectorInitDefersReleaseUntilBorrowEnds() throws {
        let logBridge = FakeNativeLogBridge()
        let logger = try QrcodeLogger(minimumLevel: .info, bridge: logBridge)
        let expectedHandle = try XCTUnwrap(logBridge.activeLoggerHandles.first)
        let observations = LogBox<(
            receivedHandle: NativeLoggerHandle?,
            receivedPropagate: Bool,
            releasesBeforeClose: Int,
            releasesAfterClose: Int,
            activeAfterClose: Int,
            closedDuringCallback: Bool
        )?>(nil)

        let detectorBridge = FakeNativeBridge(onCreateDetector: { handle, propagate in
            let releasesBefore = logBridge.releaseLoggerCalls
            logger.close()
            observations.value = (
                receivedHandle: handle,
                receivedPropagate: propagate,
                releasesBeforeClose: releasesBefore,
                releasesAfterClose: logBridge.releaseLoggerCalls,
                activeAfterClose: logBridge.activeLoggerCount,
                closedDuringCallback: logger.isClosed
            )
        })

        let detector = try QrcodeDetector(
            options: QrcodeDetectorOptions(logger: logger, propagateToRuntime: true),
            bridge: detectorBridge
        )
        defer { detector.close() }

        let observed = try XCTUnwrap(observations.value)
        XCTAssertEqual(observed.receivedHandle, expectedHandle)
        XCTAssertTrue(observed.receivedPropagate)
        XCTAssertEqual(observed.releasesBeforeClose, 0)
        XCTAssertEqual(observed.releasesAfterClose, 0)
        XCTAssertEqual(observed.activeAfterClose, 1)
        XCTAssertTrue(observed.closedDuringCallback)

        XCTAssertFalse(detector.isClosed)
        XCTAssertTrue(logger.isClosed)
        XCTAssertTrue(logger.isQuiescedForTesting)
        XCTAssertEqual(detectorBridge.activeDetectorCount, 1)
        XCTAssertEqual(detectorBridge.recordedCreateOptions.count, 1)
        XCTAssertEqual(logBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(logBridge.activeLoggerCount, 0)
        XCTAssertEqual(logBridge.prematureLoggerReleases, 0)
        XCTAssertEqual(logBridge.invalidLoggerUses, 0)

        assertThrowsQrcodeError(.invalidHandle, "subsequentDetectorInit") {
            _ = try QrcodeDetector(options: QrcodeDetectorOptions(logger: logger), bridge: detectorBridge)
        }
        XCTAssertEqual(detectorBridge.createDetectorCalls, 1)
    }

    func testConcurrentCloseDuringInFlightDetectorInitAndCreationRace() throws {
        let logBridge = FakeNativeLogBridge()
        let logger = try QrcodeLogger(bridge: logBridge)
        let enteredCreate = DispatchSemaphore(value: 0)
        let allowCreateExit = DispatchSemaphore(value: 0)
        let detectorBridge = FakeNativeBridge(onCreateDetector: { _, _ in
            enteredCreate.signal()
            _ = allowCreateExit.wait(timeout: .now() + .seconds(5))
        })

        let workerResult = LogBox<Result<QrcodeDetector, Error>?>(nil)
        let group = DispatchGroup()
        DispatchQueue.global(qos: .userInitiated).async(group: group) {
            let outcome = Result {
                try QrcodeDetector(options: QrcodeDetectorOptions(logger: logger), bridge: detectorBridge)
            }
            workerResult.value = outcome
        }

        defer {
            allowCreateExit.signal()
            _ = group.wait(timeout: .now() + .seconds(5))
        }

        guard waitSemaphore(enteredCreate, "worker entering createDetector") else { return }

        logger.close()
        XCTAssertTrue(logger.isClosed)
        XCTAssertEqual(logBridge.releaseLoggerCalls, 0)
        XCTAssertEqual(logBridge.activeLoggerCount, 1)
        XCTAssertEqual(logBridge.prematureLoggerReleases, 0)

        assertThrowsQrcodeError(.invalidHandle, "concurrentDetectorInitAfterClose") {
            _ = try QrcodeDetector(options: QrcodeDetectorOptions(logger: logger), bridge: detectorBridge)
        }
        XCTAssertEqual(detectorBridge.createDetectorCalls, 1)

        allowCreateExit.signal()
        guard waitGroup(group, "in-flight detector creation") else { return }

        let detector = try XCTUnwrap(workerResult.value).get()
        detector.close()
        XCTAssertEqual(logBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(logBridge.activeLoggerCount, 0)
        XCTAssertEqual(logBridge.prematureLoggerReleases, 0)
        XCTAssertEqual(logBridge.invalidLoggerUses, 0)
        XCTAssertEqual(logBridge.invalidLoggerReleases, 0)

        try runConcurrentBorrowVsCloseRace()
    }

    private func runConcurrentBorrowVsCloseRace() throws {
        let logBridge = FakeNativeLogBridge()
        let logger = try QrcodeLogger(bridge: logBridge)
        let invalidHandleInCallback = LogBox(false)
        let detectorBridge = FakeNativeBridge(onCreateDetector: { handle, _ in
            guard let handle, logBridge.activeLoggerHandles.contains(handle) else {
                invalidHandleInCallback.value = true
                return
            }
        })

        let startGate = DispatchSemaphore(value: 0)
        let group = DispatchGroup()
        let unexpectedErrors = LogBox<[String]>([])

        for _ in 0..<8 {
            DispatchQueue.global(qos: .userInitiated).async(group: group) {
                _ = startGate.wait(timeout: .now() + .seconds(5))
                for _ in 0..<25 {
                    do {
                        let detector = try QrcodeDetector(
                            options: QrcodeDetectorOptions(logger: logger),
                            bridge: detectorBridge
                        )
                        detector.close()
                    } catch QrcodeError.invalidHandle {
                        break
                    } catch {
                        unexpectedErrors.withValue { $0.append(String(describing: error)) }
                    }
                }
            }
        }

        DispatchQueue.global(qos: .userInitiated).async(group: group) {
            _ = startGate.wait(timeout: .now() + .seconds(5))
            logger.close()
        }

        for _ in 0..<9 { startGate.signal() }
        guard waitGroup(group, "concurrent borrow vs close race") else { return }

        XCTAssertFalse(invalidHandleInCallback.value)
        XCTAssertEqual(unexpectedErrors.value, [])
        XCTAssertTrue(logger.isClosed)
        XCTAssertTrue(logger.isQuiescedForTesting)
        XCTAssertEqual(detectorBridge.activeDetectorCount, 0)
        XCTAssertEqual(logBridge.releaseLoggerCalls, 1)
        XCTAssertEqual(logBridge.activeLoggerCount, 0)
        XCTAssertEqual(logBridge.prematureLoggerReleases, 0)
        XCTAssertEqual(logBridge.invalidLoggerUses, 0)
        XCTAssertEqual(logBridge.invalidLoggerReleases, 0)
    }

    @inline(never)
    private func createAndDropBareLogger(
        bridge: FakeNativeLogBridge,
        weakLogger: WeakBox<QrcodeLogger>
    ) throws {
        let logger = try QrcodeLogger(bridge: bridge)
        weakLogger.value = logger
    }

    @inline(never)
    private func createAndDropLoggerWithSubscription(
        bridge: FakeNativeLogBridge,
        weakLogger: WeakBox<QrcodeLogger>
    ) throws -> QrcodeLogSubscription {
        let logger = try QrcodeLogger(bridge: bridge)
        weakLogger.value = logger
        return try logger.subscribe { _ in }
    }

    @inline(never)
    private func createLoggerWithSelfCapturingSubscription(
        bridge: FakeNativeLogBridge,
        weakLogger: WeakBox<QrcodeLogger>,
        closeBeforeReturn: Bool
    ) throws -> QrcodeLogSubscription {
        let logger = try QrcodeLogger(bridge: bridge)
        weakLogger.value = logger
        let token = try logger.subscribe { _ in _ = logger.isClosed }
        if closeBeforeReturn {
            logger.close()
        }
        return token
    }

    private func assertThrowsQrcodeError(
        _ expected: QrcodeError,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ body: () throws -> Void
    ) {
        XCTAssertThrowsError(try body(), message, file: file, line: line) { error in
            XCTAssertEqual(error as? QrcodeError, expected, message, file: file, line: line)
        }
    }

    @discardableResult
    private func waitSemaphore(
        _ semaphore: DispatchSemaphore,
        timeoutSeconds: Int = 5,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) -> Bool {
        let result = semaphore.wait(timeout: .now() + .seconds(timeoutSeconds))
        XCTAssertEqual(result, .success, "Timed out waiting for \(message)", file: file, line: line)
        return result == .success
    }

    @discardableResult
    private func waitGroup(
        _ group: DispatchGroup,
        timeoutSeconds: Int = 5,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) -> Bool {
        let result = group.wait(timeout: .now() + .seconds(timeoutSeconds))
        XCTAssertEqual(result, .success, "Timed out waiting for \(message)", file: file, line: line)
        return result == .success
    }
}
