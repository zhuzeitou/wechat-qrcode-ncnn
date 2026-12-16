import Dispatch
import Foundation
import XCTest
@testable import ZZTQRCode

private func logEvent(_ level: QrcodeLogLevel, op: String = "op") -> QrcodeLogEvent {
    QrcodeLogEvent(level: level, errorCode: 0, operation: op, message: "msg")
}

final class LogReentrancyTests: XCTestCase {
    func testReentrantCancelAndLevelChangeWhilePeerRemainsActive() throws {
        let fake = FakeNativeLogBridge()
        let logger = try QrcodeLogger(minimumLevel: .info, bridge: fake)
        let handle = try XCTUnwrap(fake.activeLoggerHandles.first)
        let token1Box = LogBox<QrcodeLogSubscription?>(nil)
        let inside = LogBox<(setCalls: Int, removeCalls: Int, cancelled: Bool, desired: QrcodeLogLevel)?>(nil)
        let peerLevels = LogBox<[QrcodeLogLevel]>([])

        let token1 = try logger.subscribe { _ in
            token1Box.value?.cancel()
            try? logger.setMinimumLevel(.error)
            inside.value = (
                fake.setLoggerSinkLevelCalls,
                fake.removeLoggerSinkCalls,
                token1Box.value?.isCancelled == true,
                logger.minimumLevel
            )
        }
        token1Box.value = token1
        let token2 = try logger.subscribe { event in peerLevels.withValue { $0.append(event.level) } }
        defer { token2.cancel(); logger.close() }

        fake.emitLogger(handle, event: logEvent(.info, op: "first"))
        let observed = try XCTUnwrap(inside.value)
        XCTAssertEqual(observed.setCalls, 0)
        XCTAssertEqual(observed.removeCalls, 0)
        XCTAssertTrue(observed.cancelled)
        XCTAssertEqual(observed.desired, .error)
        XCTAssertTrue(token1.isCancelled)
        XCTAssertFalse(token2.isCancelled)
        XCTAssertEqual(fake.setLoggerSinkLevelCalls, 1)
        XCTAssertEqual(fake.removeLoggerSinkCalls, 0)
        XCTAssertEqual(fake.currentSink(for: handle)?.minLevel, .error)

        fake.emitLogger(handle, event: logEvent(.info, op: "filtered"))
        fake.emitLogger(handle, event: logEvent(.error, op: "delivered"))
        XCTAssertEqual(peerLevels.value, [.info, .error])
    }

    func testReentrantLastCancelAndLoggerCloseUnderBothDestroyModes() throws {
        for mode in [FakeNativeLogBridge.DestroyMode.immediate, .deferred] {
            let runtimeFake = FakeNativeLogBridge(destroyMode: mode)
            let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: runtimeFake), minimumLevel: .info)
            let tokenBox = LogBox<QrcodeLogSubscription?>(nil)
            let removeInside = LogBox(-1)
            defer { runtimeFake.destroyMode = .immediate; runtimeFake.completeAllDeferredDestroys() }
            let token = try sink.subscribe { _ in
                tokenBox.value?.cancel()
                removeInside.value = runtimeFake.removeRuntimeCalls
            }
            tokenBox.value = token
            let runtimeSinkID = try XCTUnwrap(runtimeFake.currentRuntimeSinkID)

            runtimeFake.emitRuntime(logEvent(.info))
            XCTAssertEqual(removeInside.value, 0)
            XCTAssertTrue(token.isCancelled)
            XCTAssertEqual(runtimeFake.removeRuntimeCalls, 1)
            XCTAssertEqual(runtimeFake.activeRuntimeSinkCount, 0)
            if mode == .immediate {
                XCTAssertTrue(sink.isQuiesced)
                XCTAssertEqual(runtimeFake.pendingDeferredDestroyCount, 0)
            } else {
                XCTAssertFalse(sink.isQuiesced)
                XCTAssertEqual(runtimeFake.pendingDeferredDestroyCount, 1)
                XCTAssertTrue(runtimeFake.completeDeferredDestroy(sinkID: runtimeSinkID))
                XCTAssertTrue(sink.isQuiesced)
            }

            let loggerFake = FakeNativeLogBridge(destroyMode: mode)
            let logger = try QrcodeLogger(minimumLevel: .info, bridge: loggerFake)
            let handle = try XCTUnwrap(loggerFake.activeLoggerHandles.first)
            defer { loggerFake.destroyMode = .immediate; loggerFake.completeAllDeferredDestroys(); logger.close() }
            let inside = LogBox<(removes: Int, releases: Int, closed: Bool)?>(nil)
            let loggerToken = try logger.subscribe { _ in
                logger.close()
                inside.value = (loggerFake.removeLoggerSinkCalls, loggerFake.releaseLoggerCalls, logger.isClosed)
            }
            let loggerSinkID = try XCTUnwrap(loggerFake.currentSink(for: handle)?.sinkID)

            loggerFake.emitLogger(handle, event: logEvent(.info))
            XCTAssertEqual(inside.value?.removes, 0)
            XCTAssertEqual(inside.value?.releases, 0)
            XCTAssertEqual(inside.value?.closed, true)
            XCTAssertTrue(loggerToken.isCancelled)
            XCTAssertEqual(loggerFake.removeLoggerSinkCalls, 1)
            XCTAssertEqual(loggerFake.activeSinkCount(for: handle), 0)
            if mode == .immediate {
                XCTAssertTrue(logger.isQuiescedForTesting)
                XCTAssertEqual(loggerFake.releaseLoggerCalls, 1)
                XCTAssertEqual(loggerFake.activeLoggerCount, 0)
            } else {
                XCTAssertFalse(logger.isQuiescedForTesting)
                XCTAssertEqual(loggerFake.pendingDeferredDestroyCount, 1)
                XCTAssertEqual(loggerFake.releaseLoggerCalls, 0)
                XCTAssertEqual(loggerFake.activeLoggerCount, 1)
                XCTAssertTrue(loggerFake.completeDeferredDestroy(sinkID: loggerSinkID))
                XCTAssertTrue(logger.isQuiescedForTesting)
                XCTAssertEqual(loggerFake.releaseLoggerCalls, 1)
                XCTAssertEqual(loggerFake.activeLoggerCount, 0)
                XCTAssertEqual(loggerFake.prematureLoggerReleases, 0)
            }
        }
    }

    func testConcurrentExternalCancelAndCloseDuringInFlightNativeCallback() throws {
        try externalRemoval(closeLogger: false)
        try externalRemoval(closeLogger: true)
    }

    private func externalRemoval(closeLogger: Bool) throws {
        let deferredFake = FakeNativeLogBridge(destroyMode: .deferred)
        let deferredLogger = try QrcodeLogger(minimumLevel: .info, bridge: deferredFake)
        let deferredHandle = try XCTUnwrap(deferredFake.activeLoggerHandles.first)
        let enteredCallback = XCTestExpectation(description: "deferred callback entry")
        let callbackExited = XCTestExpectation(description: "callback exit while removal awaits destroy")
        let enteredRemove = DispatchSemaphore(value: 0)
        let closeExited = LogBox(false)
        // The callback waits for removal, which in turn waits for XCTest to drive destruction.
        // Do not inherit a higher QoS from the submitting test thread.
        let workers = DispatchQueue.global(qos: .default)
        deferredFake.onRemoveSink = { enteredRemove.signal() }
        defer {
            deferredFake.destroyMode = .immediate
            deferredFake.completeAllDeferredDestroys()
            enteredRemove.signal()
        }

        let deferredToken = try deferredLogger.subscribe { _ in
            enteredCallback.fulfill()
            // The fake signals only after publishing the pending destroy.
            XCTAssertEqual(enteredRemove.wait(timeout: .now() + .seconds(5)), .success)
            // An external remove already owns the transition. Do not wait for it here.
            try? deferredLogger.setMinimumLevel(.error)
        }
        let sinkID = try XCTUnwrap(deferredFake.currentSink(for: deferredHandle)?.sinkID)

        workers.async(qos: .default, flags: .enforceQoS) {
            deferredFake.emitLogger(deferredHandle, event: logEvent(.info))
            callbackExited.fulfill()
        }
        guard waitGate(enteredCallback) else { return }

        let removalFinished = XCTestExpectation(description: "external removal after destroy")
        workers.async(qos: .default, flags: .enforceQoS) {
            if closeLogger { deferredLogger.close() } else { deferredToken.cancel() }
            closeExited.value = true
            removalFinished.fulfill()
        }
        guard waitGate(callbackExited) else { return }
        XCTAssertTrue(deferredToken.isCancelled)
        XCTAssertEqual(deferredFake.releaseLoggerCalls, 0)
        XCTAssertEqual(deferredFake.prematureLoggerReleases, 0)

        XCTAssertFalse(closeExited.value)
        XCTAssertTrue(deferredFake.completeDeferredDestroy(sinkID: sinkID))
        guard waitGate(removalFinished) else { return }
        XCTAssertTrue(deferredLogger.isQuiescedForTesting)
        if !closeLogger { deferredLogger.close() }
        XCTAssertEqual(deferredFake.releaseLoggerCalls, 1)
        XCTAssertEqual(deferredFake.activeLoggerCount, 0)
        XCTAssertEqual(deferredFake.prematureLoggerReleases, 0)
    }

    private func waitGate(_ gate: XCTestExpectation, file: StaticString = #filePath, line: UInt = #line) -> Bool {
        let result = XCTWaiter.wait(for: [gate], timeout: 5)
        if result != .completed { XCTFail("\(gate.expectationDescription): \(result)", file: file, line: line) }
        return result == .completed
    }

    func testLockFreedomAcrossListenerDispatchAndBackendAddSink() throws {
        let dispatchFake = FakeNativeLogBridge()
        let dispatchSink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: dispatchFake), minimumLevel: .info)
        let enteredListener = DispatchSemaphore(value: 0)
        let allowListenerExit = DispatchSemaphore(value: 0)
        let dispatchGroup = DispatchGroup()
        defer { allowListenerExit.signal(); _ = dispatchGroup.wait(timeout: .now() + .seconds(5)) }

        let token1 = try dispatchSink.subscribe { _ in
            enteredListener.signal()
            XCTAssertEqual(allowListenerExit.wait(timeout: .now() + .seconds(5)), .success)
        }
        defer { token1.cancel() }

        DispatchQueue.global(qos: .userInitiated).async(group: dispatchGroup) {
            dispatchSink.dispatchManaged(logEvent(.info))
        }
        guard waitGate(enteredListener, "Thread A entering listener") else { return }

        let token2 = try dispatchSink.subscribe { _ in }
        token2.cancel()
        XCTAssertTrue(token2.isCancelled)
        XCTAssertEqual(dispatchFake.addRuntimeCalls, 1)
        XCTAssertEqual(dispatchFake.activeRuntimeSinkCount, 1)
        allowListenerExit.signal()
        guard waitGate(dispatchGroup, "Thread A leaving listener") else { return }

        let enteredAdd = DispatchSemaphore(value: 0)
        let allowAddExit = DispatchSemaphore(value: 0)
        let addFake = FakeNativeLogBridge(onAddSink: {
            enteredAdd.signal()
            XCTAssertEqual(allowAddExit.wait(timeout: .now() + .seconds(5)), .success)
        })
        let addSink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: addFake), minimumLevel: .info)
        let addGroup = DispatchGroup()
        let received = LogBox<[String]>([])
        let subscribedToken = LogBox<QrcodeLogSubscription?>(nil)
        defer { allowAddExit.signal(); _ = addGroup.wait(timeout: .now() + .seconds(5)); subscribedToken.value?.cancel() }

        DispatchQueue.global(qos: .userInitiated).async(group: addGroup) {
            subscribedToken.value = try? addSink.subscribe { event in received.withValue { $0.append(event.operation) } }
        }
        guard waitGate(enteredAdd, "Thread A entering backend.addSink") else { return }

        addSink.dispatchManaged(logEvent(.error, op: "while-adding"))
        XCTAssertEqual(received.value, ["while-adding"])
        allowAddExit.signal()
        guard waitGate(addGroup, "Thread A completing subscribe") else { return }
        XCTAssertNotNil(subscribedToken.value)
        XCTAssertEqual(addFake.addRuntimeCalls, 1)
        XCTAssertEqual(addFake.activeRuntimeSinkCount, 1)
    }

    func testNestedCrossSinkCallbacksAndOutermostExitDeferredRemoval() throws {
        let fake = FakeNativeLogBridge()
        let sinkA = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake), minimumLevel: .info)
        let loggerB = try QrcodeLogger(minimumLevel: .info, bridge: fake)
        let handleB = try XCTUnwrap(fake.activeLoggerHandles.first)
        let tokenABox = LogBox<QrcodeLogSubscription?>(nil)
        let trace = LogBox<[String]>([])
        let removesAfterNestedCancel = LogBox(-1)
        let removesAfterBExit = LogBox(-1)

        let tokenB = try loggerB.subscribe { event in
            trace.withValue { $0.append("B:\(event.operation)") }
            fake.emitRuntime(logEvent(.error, op: "reenter-native"))
            sinkA.dispatchManaged(logEvent(.error, op: "reenter-managed"))
            tokenABox.value?.cancel()
            removesAfterNestedCancel.value = fake.removeRuntimeCalls
        }
        let tokenA = try sinkA.subscribe { event in
            trace.withValue { $0.append("A:\(event.operation)") }
            fake.emitLogger(handleB, event: logEvent(.info, op: "from-A"))
            removesAfterBExit.value = fake.removeRuntimeCalls
        }
        tokenABox.value = tokenA
        defer { tokenB.cancel(); tokenA.cancel(); loggerB.close() }

        fake.emitRuntime(logEvent(.info, op: "outer"))
        XCTAssertEqual(trace.value, ["A:outer", "B:from-A"])
        XCTAssertEqual(removesAfterNestedCancel.value, 0)
        XCTAssertEqual(removesAfterBExit.value, 0)
        XCTAssertTrue(tokenA.isCancelled)
        XCTAssertEqual(fake.removeRuntimeCalls, 1)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)
    }

    func testRapidUnsubscribeAndResubscribeUnderDeferredDestroyRejectsStaleCallbacks() throws {
        let fake = FakeNativeLogBridge(destroyMode: .deferred)
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake), minimumLevel: .info)
        let enteredRemove = DispatchSemaphore(value: 0)
        let startedSubscribe = DispatchSemaphore(value: 0)
        let destroyCompleted = LogBox(false)
        let addObservedAfterDestroy = LogBox(false)
        let newEvents = LogBox<[String]>([])
        let token2Box = LogBox<QrcodeLogSubscription?>(nil)
        let group = DispatchGroup()
        defer {
            fake.destroyMode = .immediate
            fake.completeAllDeferredDestroys()
            _ = group.wait(timeout: .now() + .seconds(5))
            token2Box.value?.cancel()
        }

        let token1 = try sink.subscribe { _ in }
        let oldSinkID = try XCTUnwrap(fake.currentRuntimeSinkID)
        let oldLifetime = try XCTUnwrap(fake.currentRuntimeLifetimeToken)
        fake.onRemoveSink = { enteredRemove.signal() }
        fake.onAddSink = { addObservedAfterDestroy.value = destroyCompleted.value }

        DispatchQueue.global(qos: .userInitiated).async(group: group) { token1.cancel() }
        guard waitGate(enteredRemove, "unsubscribe entering deferred removeSink") else { return }

        DispatchQueue.global(qos: .userInitiated).async(group: group) {
            startedSubscribe.signal()
            token2Box.value = try? sink.subscribe { event in newEvents.withValue { $0.append(event.operation) } }
        }
        guard waitGate(startedSubscribe, "re-subscribe starting while destroy pending") else { return }
        XCTAssertEqual(fake.addRuntimeCalls, 1)

        destroyCompleted.value = true
        XCTAssertTrue(fake.completeDeferredDestroy(sinkID: oldSinkID))
        guard waitGate(group, "rapid unsubscribe and re-subscribe completion") else { return }

        let token2 = try XCTUnwrap(token2Box.value)
        XCTAssertTrue(addObservedAfterDestroy.value)
        XCTAssertEqual(fake.removeRuntimeCalls, 1)
        XCTAssertEqual(fake.addRuntimeCalls, 2)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 1)
        let newLifetime = try XCTUnwrap(fake.currentRuntimeLifetimeToken)
        XCTAssertNotEqual(newLifetime, oldLifetime)

        fake.emitStale(target: sink, event: logEvent(.error, op: "stale"), lifetimeToken: oldLifetime)
        fake.emitRuntime(logEvent(.info, op: "fresh"))
        XCTAssertEqual(newEvents.value, ["fresh"])

        fake.destroyMode = .immediate
        token2.cancel()
        XCTAssertTrue(sink.isQuiesced)
    }

    func testConcurrentSetMinimumLevelAndSubscribeStressConverges() throws {
        let fake = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake), minimumLevel: .warn)
        let levels = QrcodeLogLevel.allCases

        let anchor = try sink.subscribe { _ in }
        try runStressBatch(sink: sink, fake: fake, levels: levels)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 1)
        XCTAssertEqual(fake.currentRuntimeLevel, sink.minimumLevel)
        anchor.cancel()
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)
        XCTAssertTrue(sink.isQuiesced)

        try runStressBatch(sink: sink, fake: fake, levels: levels)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)
        XCTAssertTrue(sink.isQuiesced)
        XCTAssertEqual(fake.invalidSinkRemovals, 0)
        XCTAssertEqual(fake.invalidSinkLevelUpdates, 0)

        let probe = try sink.subscribe { _ in }
        XCTAssertEqual(fake.currentRuntimeLevel, sink.minimumLevel)
        probe.cancel()
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)
        XCTAssertTrue(sink.isQuiesced)
    }

    private func runStressBatch(sink: ManagedLogSink, fake: FakeNativeLogBridge, levels: [QrcodeLogLevel]) throws {
        let startGate = DispatchSemaphore(value: 0)
        let group = DispatchGroup()
        let unexpectedErrors = LogBox<[String]>([])
        let workerCount = 6

        for worker in 0..<workerCount {
            DispatchQueue.global(qos: .userInitiated).async(group: group) {
                _ = startGate.wait(timeout: .now() + .seconds(5))
                for iteration in 0..<30 {
                    do {
                        try sink.setMinimumLevel(levels[(worker + iteration) % levels.count])
                        let token = try sink.subscribe { _ in }
                        fake.emitRuntime(logEvent(.error, op: "stress"))
                        token.cancel()
                    } catch {
                        unexpectedErrors.withValue { $0.append(String(describing: error)) }
                    }
                }
            }
        }
        for _ in 0..<workerCount { startGate.signal() }
        guard waitGate(group, "concurrent setMinimumLevel and subscribe stress") else { return }
        XCTAssertEqual(unexpectedErrors.value, [])
    }

    @discardableResult
    private func waitGate(
        _ semaphore: DispatchSemaphore, timeoutSeconds: Int = 5, _ description: String,
        file: StaticString = #filePath, line: UInt = #line
    ) -> Bool {
        let ok = semaphore.wait(timeout: .now() + .seconds(timeoutSeconds)) == .success
        if !ok { XCTFail("Timed out waiting for \(description)", file: file, line: line) }
        return ok
    }

    @discardableResult
    private func waitGate(
        _ group: DispatchGroup, timeoutSeconds: Int = 5, _ description: String,
        file: StaticString = #filePath, line: UInt = #line
    ) -> Bool {
        let ok = group.wait(timeout: .now() + .seconds(timeoutSeconds)) == .success
        if !ok { XCTFail("Timed out waiting for \(description)", file: file, line: line) }
        return ok
    }
}
