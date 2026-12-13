import Foundation
import XCTest
@testable import ZZTQRCode

private final class ManualMainActorDispatcher: MainActorDispatcher, Sendable {
    private let queue = LogBox<[@MainActor @Sendable () -> Void]>([])
    var count: Int { queue.value.count }

    func enqueue(_ work: @escaping @MainActor @Sendable () -> Void) {
        queue.withValue { $0.append(work) }
    }

    @MainActor func drain() {
        let batch = queue.withValue { work in
            defer { work = [] }
            return work
        }
        for work in batch { work() }
    }
}

private func warning(_ message: String) -> QrcodeLogEvent {
    QrcodeLogEvent(level: .warn, errorCode: -4, operation: "decode", message: message)
}

final class MainActorLogTests: XCTestCase {
    func testLiveFIFOAfterDirectDelivery() async throws {
        let bridge = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: bridge))
        let order = LogBox<[String]>([])
        let delivered = DispatchSemaphore(value: 0)
        let main = try sink.subscribeOnMainActor { event in
            MainActor.assertIsolated()
            order.withValue { $0.append("main " + event.message) }
            delivered.signal()
        }
        defer { main.cancel() }
        XCTAssertEqual(bridge.activeRuntimeSinkCount, 1)
        let direct = try sink.subscribe { event in order.withValue { $0.append(event.message) } }
        defer { direct.cancel() }
        await MainActor.run {
            bridge.emitRuntime(warning("one"))
            bridge.emitRuntime(warning("two"))
            XCTAssertEqual(order.value, ["one", "two"])
        }
        direct.cancel()
        guard await awaitGate(delivered, "first event"), await awaitGate(delivered, "second event") else { return }
        XCTAssertEqual(order.value, ["one", "two", "main one", "main two"])
        main.cancel()
        XCTAssertEqual(bridge.removeRuntimeCalls, 1)
    }

    func testIdenticalHandlerDoesNotInheritOldQueue() async throws {
        let queue = ManualMainActorDispatcher()
        let bridge = FakeNativeLogBridge()
        let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: bridge), dispatcher: queue)
        let messages = LogBox<[String]>([])
        let handler: @MainActor @Sendable (QrcodeLogEvent) -> Void = { event in
            messages.withValue { $0.append(event.message) }
        }
        bridge.enqueueAddStatus(-6)
        XCTAssertThrowsError(try sink.subscribeOnMainActor(handler)) { XCTAssertEqual($0 as? QrcodeError, .outOfMemory) }
        let old = try sink.subscribeOnMainActor(handler)
        bridge.emitRuntime(warning("old"))
        old.cancel()
        XCTAssertEqual(bridge.activeRuntimeSinkCount, 0)
        let current = try sink.subscribeOnMainActor(handler)
        defer { current.cancel() }
        bridge.emitRuntime(warning("new"))
        XCTAssertEqual(queue.count, 2)
        await queue.drain()
        XCTAssertEqual(messages.value, ["new"])
    }

    func testDeinitAndCloseReleaseCapturesBeforeDraining() async throws {
        for close in [false, true] {
            let queue = ManualMainActorDispatcher()
            let bridge = FakeNativeLogBridge()
            let sink = ManagedLogSink(backend: RuntimeLogSinkBackend(bridge: bridge), dispatcher: queue)
            var object: LogBox<Int>? = LogBox(0)
            weak var weakObject = object
            var token: QrcodeLogSubscription? = try sink.subscribeOnMainActor { [object] _ in
                XCTFail("Delivered cancelled event to \(String(describing: object))")
            }
            object = nil
            bridge.emitRuntime(warning("queued"))
            XCTAssertNotNil(weakObject)
            XCTAssertEqual(queue.count, 1)
            if close { sink.close() } else { token = nil }
            XCTAssertTrue(token?.isCancelled ?? true)
            XCTAssertNil(weakObject)
            await queue.drain()
            XCTAssertEqual(bridge.activeRuntimeSinkCount, 0)
        }
    }

    func testSiblingCancellationAndPerSinkReentrancy() async throws {
        let queue = ManualMainActorDispatcher()
        let backend = RuntimeLogSinkBackend(bridge: FakeNativeLogBridge())
        let sink = ManagedLogSink(backend: backend, dispatcher: queue)
        let other = ManagedLogSink(backend: backend, dispatcher: queue)
        let calls = LogBox<[String]>([])
        let sibling = LogBox<QrcodeLogSubscription?>(nil)
        let target = try other.subscribe { _ in calls.withValue { $0.append("other") } }
        defer { target.cancel() }
        let first = try sink.subscribeOnMainActor { event in
            calls.withValue { $0.append("first") }
            sibling.value?.cancel()
            sink.dispatchManaged(event)
            other.dispatchManaged(event)
        }
        defer { first.cancel() }
        sibling.value = try sink.subscribeOnMainActor { _ in XCTFail("Cancelled sibling") }
        sink.dispatchManaged(warning("outer"))
        await queue.drain()
        XCTAssertEqual(queue.count, 0)
        XCTAssertEqual(calls.value, ["first", "other"])
    }
}
