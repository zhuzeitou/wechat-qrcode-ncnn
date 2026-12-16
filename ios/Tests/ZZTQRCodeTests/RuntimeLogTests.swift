import Dispatch
import Foundation
import XCTest
@testable import ZZTQRCode

func waitLogGate(_ gate: XCTestExpectation, file: StaticString = #filePath, line: UInt = #line) -> Bool {
    let result = XCTWaiter.wait(for: [gate], timeout: 5)
    if result != .completed { XCTFail("\(gate.expectationDescription): \(result)", file: file, line: line) }
    return result == .completed
}

internal final class LogBox<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var storage: Value

    init(_ value: Value) {
        self.storage = value
    }

    var value: Value {
        get { lock.synchronized { storage } }
        set { lock.synchronized { storage = newValue } }
    }

    func withValue<T>(_ body: (inout Value) throws -> T) rethrows -> T {
        try lock.synchronized { try body(&storage) }
    }
}

private final class WeakBox<Object: AnyObject>: @unchecked Sendable {
    private let lock = NSLock()
    private weak var object: Object?

    var value: Object? {
        get { lock.synchronized { object } }
        set { lock.synchronized { object = newValue } }
    }
}

private final class DeinitHook: @unchecked Sendable {
    private let onDeinit: @Sendable () -> Void
    init(_ onDeinit: @escaping @Sendable () -> Void) { self.onDeinit = onDeinit }
    deinit { onDeinit() }
}

private func makeEvent(_ level: QrcodeLogLevel, op: String = "op", msg: String = "msg") -> QrcodeLogEvent {
    QrcodeLogEvent(level: level, errorCode: 0, operation: op, message: msg)
}

final class RuntimeLogTests: XCTestCase {
    func testDefaultLevelLazyRegistrationAndIndependentTokens() throws {
        let fake = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake))
        XCTAssertEqual(sink.minimumLevel, .warn)

        try sink.setMinimumLevel(.info)
        XCTAssertEqual(sink.minimumLevel, .info)
        XCTAssertEqual(fake.addRuntimeCalls, 0)
        XCTAssertEqual(fake.setRuntimeLevelCalls, 0)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)

        let count = LogBox(0)
        let handler: @Sendable (QrcodeLogEvent) -> Void = { _ in count.withValue { $0 += 1 } }
        let token1 = try sink.subscribe(handler)
        let token2 = try sink.subscribe(handler)
        XCTAssertEqual(fake.addRuntimeCalls, 1)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 1)
        XCTAssertEqual(fake.currentRuntimeLevel, .info)

        fake.emitRuntime(makeEvent(.info))
        XCTAssertEqual(count.value, 2)

        token1.cancel()
        token1.cancel()
        XCTAssertTrue(token1.isCancelled)
        XCTAssertFalse(token2.isCancelled)
        XCTAssertEqual(fake.removeRuntimeCalls, 0)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 1)

        fake.emitRuntime(makeEvent(.info))
        XCTAssertEqual(count.value, 3)

        token2.cancel()
        token2.cancel()
        XCTAssertTrue(token2.isCancelled)
        XCTAssertEqual(fake.removeRuntimeCalls, 1)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)
        XCTAssertEqual(fake.invalidSinkRemovals, 0)
    }

    func testSubscriptionDeinitAutoCancelsAndRemovesNativeSink() throws {
        let fake = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake), minimumLevel: .warn)
        let ops = LogBox<[String]>([])

        try runScopedSubscription(sink: sink, fake: fake, ops: ops)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)
        XCTAssertEqual(fake.removeRuntimeCalls, 1)

        fake.emitRuntime(makeEvent(.error, op: "after"))
        XCTAssertEqual(ops.value, ["before"])
    }

    func testAddFailureRollbackAndSetLevelFailureRetry() throws {
        let fake = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake), minimumLevel: .warn)
        let ops = LogBox<[String]>([])

        fake.enqueueAddStatus(-6)
        XCTAssertThrowsError(try sink.subscribe { event in ops.withValue { $0.append("failed-\(event.operation)") } }) {
            XCTAssertEqual($0 as? QrcodeError, .outOfMemory)
        }
        XCTAssertEqual(fake.addRuntimeCalls, 1)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)
        XCTAssertEqual(fake.removeRuntimeCalls, 0)

        let token = try sink.subscribe { event in ops.withValue { $0.append("ok-\(event.operation)") } }
        defer { token.cancel() }
        XCTAssertEqual(fake.addRuntimeCalls, 2)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 1)

        fake.enqueueSetLevelStatus(-5)
        XCTAssertThrowsError(try sink.setMinimumLevel(.verbose)) {
            XCTAssertEqual($0 as? QrcodeError, .invalidArgument)
        }
        XCTAssertEqual(fake.setRuntimeLevelCalls, 1)
        XCTAssertEqual(fake.currentRuntimeLevel, .warn)

        try sink.setMinimumLevel(.verbose)
        XCTAssertEqual(fake.setRuntimeLevelCalls, 2)
        XCTAssertEqual(fake.currentRuntimeLevel, .verbose)

        fake.emitRuntime(makeEvent(.verbose, op: "v"))
        XCTAssertEqual(ops.value, ["ok-v"])
    }

    func testMinimumLevelFilteringAcrossAllLevels() throws {
        let fake = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake), minimumLevel: .warn)
        let received = LogBox<[QrcodeLogLevel]>([])
        let token = try sink.subscribe { event in received.withValue { $0.append(event.level) } }
        defer { token.cancel() }

        for minLevel in QrcodeLogLevel.allCases {
            try sink.setMinimumLevel(minLevel)
            let expected = QrcodeLogLevel.allCases.filter { $0 >= minLevel }

            received.value = []
            for level in QrcodeLogLevel.allCases { fake.emitRuntime(makeEvent(level)) }
            XCTAssertEqual(received.value, expected, "native min=\(minLevel)")

            received.value = []
            for level in QrcodeLogLevel.allCases { sink.dispatchManaged(makeEvent(level)) }
            XCTAssertEqual(received.value, expected, "managed min=\(minLevel)")
        }
    }

    func testPeerCancellationAndClosureReleaseOutsideLock() throws {
        let fake = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake), minimumLevel: .warn)
        let log = LogBox<[String]>([])
        let peerToken = LogBox<QrcodeLogSubscription?>(nil)

        let firstToken = try sink.subscribe { _ in
            log.withValue { $0.append("first") }
            peerToken.value?.cancel()
        }
        let secondToken = try sink.subscribe { _ in log.withValue { $0.append("peer") } }
        peerToken.value = secondToken

        fake.emitRuntime(makeEvent(.error))
        XCTAssertEqual(log.value, ["first"])
        XCTAssertTrue(secondToken.isCancelled)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 1)

        let deinitRan = LogBox(false)
        let weakHook = WeakBox<DeinitHook>()
        let hookedToken = try subscribeCapturingHook(sink: sink, weakHook: weakHook) {
            firstToken.cancel()
            deinitRan.value = true
        }
        XCTAssertNotNil(weakHook.value)
        XCTAssertFalse(firstToken.isCancelled)

        hookedToken.cancel()
        XCTAssertTrue(deinitRan.value)
        XCTAssertTrue(firstToken.isCancelled)
        XCTAssertNil(weakHook.value)
        XCTAssertEqual(fake.activeRuntimeSinkCount, 0)
    }

    func testReentrancySuppressionCrossSinkAndCrossThread() throws {
        let fakeA = FakeNativeLogBridge()
        let fakeB = FakeNativeLogBridge()
        let sinkA = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fakeA), minimumLevel: .warn)
        let sinkB = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fakeB), minimumLevel: .warn)
        let eventsA = LogBox<[String]>([])
        let eventsB = LogBox<[String]>([])
        let spawned = LogBox(false)
        let sem = DispatchSemaphore(value: 0)

        let tokenB = try sinkB.subscribe { event in eventsB.withValue { $0.append(event.operation) } }
        let tokenA = try sinkA.subscribe { event in
            eventsA.withValue { $0.append(event.operation) }
            if event.operation == "outer", !spawned.withValue({ let was = $0; $0 = true; return was }) {
                sinkA.dispatchManaged(makeEvent(.error, op: "self-managed"))
                fakeA.emitRuntime(makeEvent(.error, op: "self-native"))
                sinkB.dispatchManaged(makeEvent(.error, op: "cross-managed"))
                fakeB.emitRuntime(makeEvent(.error, op: "cross-native"))
                DispatchQueue.global().async {
                    sinkA.dispatchManaged(makeEvent(.error, op: "other-thread"))
                    sem.signal()
                }
            } else if event.operation == "managed-outer" {
                sinkA.dispatchManaged(makeEvent(.error, op: "nested-managed"))
                fakeA.emitRuntime(makeEvent(.error, op: "nested-native"))
            }
        }
        defer {
            tokenA.cancel()
            tokenB.cancel()
        }

        fakeA.emitRuntime(makeEvent(.error, op: "outer"))
        XCTAssertEqual(sem.wait(timeout: .now() + 5), .success)
        sinkA.dispatchManaged(makeEvent(.error, op: "managed-outer"))

        XCTAssertEqual(eventsA.value, ["outer", "other-thread", "managed-outer"])
        XCTAssertEqual(eventsB.value, ["cross-managed", "cross-native"])
    }

    func testStaleLifetimeTokenIgnoredAndQrcodeLogFacade() throws {
        let fake = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: fake), minimumLevel: .warn)
        let ops = LogBox<[String]>([])

        let token1 = try sink.subscribe { event in ops.withValue { $0.append(event.operation) } }
        let staleToken = try XCTUnwrap(fake.currentRuntimeLifetimeToken)
        token1.cancel()

        let token2 = try sink.subscribe { event in ops.withValue { $0.append(event.operation) } }
        defer { token2.cancel() }
        let liveToken = try XCTUnwrap(fake.currentRuntimeLifetimeToken)
        XCTAssertNotEqual(staleToken, liveToken)

        fake.emitStale(target: sink, event: makeEvent(.error, op: "stale"), lifetimeToken: staleToken)
        fake.emitStale(target: sink, event: makeEvent(.error, op: "live"), lifetimeToken: liveToken)
        XCTAssertEqual(ops.value, ["live"])

        XCTAssertEqual(QrcodeLog.minimumLevel, .warn)
        try QrcodeLog.setMinimumLevel(.debug)
        defer { try? QrcodeLog.setMinimumLevel(.warn) }
        XCTAssertEqual(QrcodeLog.minimumLevel, .debug)
        let runtimeToken = try QrcodeLog.subscribe { _ in }
        XCTAssertFalse(runtimeToken.isCancelled)
        runtimeToken.cancel()
        XCTAssertTrue(runtimeToken.isCancelled)
    }

    @inline(never)
    private func runScopedSubscription(
        sink: ManagedLogSink,
        fake: FakeNativeLogBridge,
        ops: LogBox<[String]>
    ) throws {
        let token = try sink.subscribe { event in ops.withValue { $0.append(event.operation) } }
        withExtendedLifetime(token) {
            XCTAssertEqual(fake.activeRuntimeSinkCount, 1)
            fake.emitRuntime(makeEvent(.error, op: "before"))
        }
    }

    @inline(never)
    private func subscribeCapturingHook(
        sink: ManagedLogSink,
        weakHook: WeakBox<DeinitHook>,
        onDeinit: @escaping @Sendable () -> Void
    ) throws -> QrcodeLogSubscription {
        let hook = DeinitHook(onDeinit)
        weakHook.value = hook
        return try sink.subscribe { _ in _ = hook }
    }
}
