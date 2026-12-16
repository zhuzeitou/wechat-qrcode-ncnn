import Dispatch
import Foundation
@testable import ZZTQRCode
import XCTest

private final class ReleaseToken: Sendable {
    let onRelease: @Sendable () -> Void
    init(_ onRelease: @escaping @Sendable () -> Void) { self.onRelease = onRelease }
    deinit { onRelease() }
}

private final class AsyncStateBox<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Value
    init(_ value: Value) { self.value = value }
    func withValue<T>(_ body: (inout Value) throws -> T) rethrows -> T { try lock.synchronized { try body(&value) } }
}

@discardableResult
func awaitGate(_ semaphore: DispatchSemaphore, timeoutSeconds: Int = 5, _ description: String,
                       file: StaticString = #filePath, line: UInt = #line) async -> Bool {
    let timedOut = await withCheckedContinuation { continuation in
        DispatchQueue.global(qos: .default).async(qos: .default, flags: .enforceQoS) {
            continuation.resume(returning: semaphore.wait(timeout: .now() + .seconds(timeoutSeconds)) != .success)
        }
    }
    if timedOut { XCTFail("Timed out waiting for \(description)", file: file, line: line) }
    return !timedOut
}

func expectAsyncError<T>(expected: QrcodeError? = nil, _ description: String,
                                 file: StaticString = #filePath, line: UInt = #line,
                                 _ operation: () async throws -> T) async {
    do {
        _ = try await operation()
        XCTFail("Expected \(expected.map { "\($0)" } ?? "CancellationError") for \(description)", file: file, line: line)
    } catch is CancellationError where expected == nil {
    } catch let error as QrcodeError where expected == error {
    } catch { XCTFail("Unexpected error \(error) for \(description)", file: file, line: line) }
}

// Native callbacks run on the SDK's user-initiated queues. Park them on a
// condition rather than a semaphore signalled by a lower-QoS test thread.
final class NativeExitGate: @unchecked Sendable {
    private let condition = NSCondition()
    private var permits = 0

    func signal() {
        condition.lock()
        permits += 1
        condition.signal()
        condition.unlock()
    }

    func wait(file: StaticString = #filePath, line: UInt = #line) {
        let deadline = Date(timeIntervalSinceNow: 5)
        condition.lock()
        defer { condition.unlock() }
        while permits == 0 {
            if !condition.wait(until: deadline) && permits == 0 {
                return XCTFail("Timed out waiting to release native callback", file: file, line: line)
            }
        }
        permits -= 1
    }
}

func makeBlockedBridge(text: String) -> (bridge: FakeNativeBridge, entered: DispatchSemaphore, allowExit: NativeExitGate) {
    let entered = DispatchSemaphore(value: 0)
    let allowExit = NativeExitGate()
    let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: text)], onDetect: { _ in
        entered.signal()
        allowExit.wait()
    })
    return (bridge, entered, allowExit)
}

// The first operation is blocked in native code. Acknowledgements can arrive
// after native entry, so wait for both submissions before cancelling or closing.
struct ObservedQueue: Sendable {
    let detector: QrcodeDetector
    private let enqueued = DispatchSemaphore(value: 0)

    init(_ bridge: FakeNativeBridge) throws {
        detector = try QrcodeDetector(bridge: bridge) { [enqueued] in enqueued.signal() }
    }

    func waitForSecondRequest() async -> Bool {
        guard await awaitGate(enqueued, "first enqueue") else { return false }
        return await awaitGate(enqueued, "second enqueue")
    }
}

final class DetectorAsyncTests: XCTestCase {
    func testAsyncDetectDataFileURLPixelsAndPreEnqueueValidation() async throws {
        let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "ASYNC-OK")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }

        let slice = Data([0xAA, 0x11, 0x22, 0x33, 0xBB])[1..<4]
        let dataResults = try await detector.detect(data: slice)
        XCTAssertEqual(dataResults.map(\.text), ["ASYNC-OK"])
        XCTAssertEqual(bridge.recordedInputs.last, .data(bytes: [0x11, 0x22, 0x33], length: 3))

        let fileURL = URL(fileURLWithPath: "/tmp/zzt-async-ok.png")
        let fileResults = try await detector.detect(fileURL: fileURL)
        XCTAssertEqual(fileResults.map(\.text), ["ASYNC-OK"])
        XCTAssertEqual(bridge.recordedInputs.last, .path(fileURL.path))

        let pixels = Data((0..<25).map { UInt8($0) })
        let pixelResults = try await detector.detect(pixels: pixels, format: .rgb, width: 3, height: 2, stride: 16)
        XCTAssertEqual(pixelResults.map(\.text), ["ASYNC-OK"])
        XCTAssertEqual(bridge.recordedInputs.last, .pixels(format: .rgb, width: 3, height: 2, stride: 16, bytes: Array(pixels)))

        await expectAsyncError(expected: .invalidArgument, "empty data rejected") { try await detector.detect(data: Data()) }
        detector.close()
        await expectAsyncError(expected: .invalidHandle, "closed detector rejected") { try await detector.detect(data: Data([1])) }
        XCTAssertEqual(bridge.detectCalls, 3)
    }

    func testPendingAsyncWorkDirectCancelBeforeAndAfterAttach() async {
        let owner = AsyncStateBox<PendingAsyncWork?>(nil)
        let released = DispatchSemaphore(value: 0)
        let beforeWork = PendingAsyncWork { [token = ReleaseToken {
            XCTAssertTrue(owner.withValue { $0?.isCancelled == true })
            released.signal()
        }] _ in
            withExtendedLifetime(token) { [] }
        }
        owner.withValue { $0 = beforeWork }
        beforeWork.cancel()
        XCTAssertEqual(released.wait(timeout: .now()), .success)
        XCTAssertNil(beforeWork.beginExecution())

        let attachedAfterCancel = AsyncStateBox(true)
        await expectAsyncError("cancel-before-attach") {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<[QrcodeResult], Error>) in
                let shouldEnqueue = beforeWork.attachAndShouldEnqueue(continuation)
                attachedAfterCancel.withValue { $0 = shouldEnqueue }
            }
        }
        XCTAssertFalse(attachedAfterCancel.withValue { $0 })
        beforeWork.cancel(); beforeWork.finish(with: .success([]))

        let afterWork = PendingAsyncWork { [token = ReleaseToken { released.signal() }] _ in
            withExtendedLifetime(token) { [] }
        }
        let attachedBeforeCancel = AsyncStateBox(false)
        await expectAsyncError("cancel-after-attach") {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<[QrcodeResult], Error>) in
                let shouldEnqueue = afterWork.attachAndShouldEnqueue(continuation)
                attachedBeforeCancel.withValue { $0 = shouldEnqueue }
                afterWork.cancel()
            }
        }
        XCTAssertTrue(attachedBeforeCancel.withValue { $0 })
        XCTAssertTrue(afterWork.isCancelled)
        XCTAssertEqual(released.wait(timeout: .now()), .success)
        XCTAssertNil(afterWork.beginExecution())
        afterWork.finish(with: .success([]))
    }

    func testQueuedCancellationReleasesCapturedResourceBeforeBlockingTaskCompletes() async throws {
        let setup = makeBlockedBridge(text: "BUSY")
        let queue = try ObservedQueue(setup.bridge)
        let detector = queue.detector
        defer { setup.allowExit.signal(); detector.close() }
        let first = Task { try await detector.detect(data: Data([1])) }
        guard await awaitGate(setup.entered, "first native call") else { return }

        let released = DispatchSemaphore(value: 0)
        let second = Task {
            try await detector.runAsync { [input = ReleaseToken { released.signal() }] _ in
                XCTFail("Cancelled work executed")
                return withExtendedLifetime(input) { [] }
            }
        }
        guard await queue.waitForSecondRequest() else { return }
        second.cancel()
        await expectAsyncError("queued input") { try await second.value }
        XCTAssertEqual(released.wait(timeout: .now()), .success)
        XCTAssertEqual(setup.bridge.activeDetectionCount, 1)
        setup.allowExit.signal()
        _ = try await first.value
    }

    func testInFlightCancellationReleasesCapturedResourceBeforeResuming() async throws {
        let setup = makeBlockedBridge(text: "BUSY")
        let detector = try QrcodeDetector(bridge: setup.bridge)
        defer { setup.allowExit.signal(); detector.close() }
        let released = DispatchSemaphore(value: 0)
        let task = Task {
            try await detector.runAsync { [token = ReleaseToken { released.signal() }] _ in
                try withExtendedLifetime(token) { try detector.detectSync(data: Data([1])) }
            }
        }
        guard await awaitGate(setup.entered, "native read") else { return }
        task.cancel()
        XCTAssertEqual(released.wait(timeout: .now()), .timedOut)
        setup.allowExit.signal()
        await expectAsyncError("running input") { try await task.value }
        XCTAssertEqual(released.wait(timeout: .now()), .success)
    }

    func testPreCancelledTaskDoesNotInvokeNativeBridge() async throws {
        let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "NEVER")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }

        let ready = DispatchSemaphore(value: 0)
        let proceed = DispatchSemaphore(value: 0)
        let task = Task {
            ready.signal()
            _ = await awaitGate(proceed, "pre-cancelled proceed")
            return try await detector.detect(data: Data([1, 2, 3]))
        }
        defer { proceed.signal() }

        guard await awaitGate(ready, "pre-cancelled task ready") else { return }
        task.cancel(); proceed.signal()

        await expectAsyncError("pre-cancelled task") { try await task.value }
        XCTAssertEqual(bridge.detectCalls, 0)
    }

    func testQueuedTaskCancelledWhileFirstBlocked() async throws {
        let setup = makeBlockedBridge(text: "FIRST")
        let queue = try ObservedQueue(setup.bridge)
        let detector = queue.detector
        defer { setup.allowExit.signal(); detector.close() }

        let firstTask = Task { try await detector.detect(data: Data([1])) }
        guard await awaitGate(setup.entered, "first task entering native") else { return }
        let secondTask = Task { try await detector.detect(data: Data([2])) }
        guard await queue.waitForSecondRequest() else { return }

        secondTask.cancel()
        await expectAsyncError("queued task cancelled before first completes") { try await secondTask.value }
        XCTAssertEqual(setup.bridge.detectCalls, 1)

        setup.allowExit.signal()
        let firstResults = try await firstTask.value
        XCTAssertEqual(firstResults.map(\.text), ["FIRST"])
        XCTAssertEqual(setup.bridge.detectCalls, 1)
        XCTAssertEqual(setup.bridge.releaseResultCalls, 1)
        XCTAssertEqual(setup.bridge.activeResultCount, 0)
    }

    func testInFlightCancelSkipsResultParsingAndReleasesOnce() async throws {
        let setup = makeBlockedBridge(text: "DISCARDED")
        let detector = try QrcodeDetector(bridge: setup.bridge)
        defer { setup.allowExit.signal(); detector.close() }

        let finished = AsyncStateBox(false)
        let task = Task {
            defer { finished.withValue { $0 = true } }
            return try await detector.detect(data: Data([7]))
        }
        guard await awaitGate(setup.entered, "in-flight native entry") else { return }

        task.cancel()
        XCTAssertFalse(finished.withValue { $0 })
        XCTAssertEqual(setup.bridge.activeDetectionCount, 1)
        XCTAssertEqual(setup.bridge.releaseDetectorCalls, 0)
        XCTAssertEqual(setup.bridge.releaseResultCalls, 0)

        setup.allowExit.signal()
        await expectAsyncError("in-flight cancelled task") { try await task.value }

        XCTAssertEqual(setup.bridge.detectCalls, 1)
        XCTAssertEqual([setup.bridge.getResultSizeCalls, setup.bridge.getResultTextCalls, setup.bridge.getResultPointsCalls], [0, 0, 0])
        XCTAssertEqual(setup.bridge.releaseResultCalls, 1)
        XCTAssertEqual(setup.bridge.activeResultCount, 0)
        XCTAssertEqual(setup.bridge.invalidResultReleases, 0)
        XCTAssertEqual(setup.bridge.releaseDetectorCalls, 0)

        detector.close()
        XCTAssertEqual(setup.bridge.releaseDetectorCalls, 1)
        XCTAssertEqual(setup.bridge.prematureDetectorReleases, 0)
    }

    func testCloseWhileQueuedFinishesActiveAndRejectsQueued() async throws {
        let setup = makeBlockedBridge(text: "ACTIVE-DONE")
        let queue = try ObservedQueue(setup.bridge)
        let detector = queue.detector
        defer { setup.allowExit.signal(); detector.close() }

        let firstTask = Task { try await detector.detect(data: Data([1])) }
        guard await awaitGate(setup.entered, "active task entering native") else { return }
        let secondTask = Task { try await detector.detect(data: Data([2])) }
        guard await queue.waitForSecondRequest() else { return }

        detector.close()
        XCTAssertTrue(detector.isClosed); XCTAssertEqual(setup.bridge.releaseDetectorCalls, 0)

        setup.allowExit.signal()
        let firstResults = try await firstTask.value
        XCTAssertEqual(firstResults.map(\.text), ["ACTIVE-DONE"])
        await expectAsyncError(expected: .invalidHandle, "queued task rejected after close") { try await secondTask.value }

        XCTAssertEqual(setup.bridge.detectCalls, 1)
        XCTAssertEqual(setup.bridge.releaseDetectorCalls, 1)
        XCTAssertEqual(setup.bridge.activeDetectorCount, 0)
        XCTAssertEqual(setup.bridge.prematureDetectorReleases, 0)
        XCTAssertEqual(setup.bridge.invalidDetectorUses, 0)
    }

    func testSameDetectorSerializesAsyncCalls() async throws {
        let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "SERIAL")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }

        let count = 6
        let results = try await withThrowingTaskGroup(of: [QrcodeResult].self) { group in
            for index in 0..<count { group.addTask { try await detector.detect(data: Data([UInt8(index + 1)])) } }
            var collected: [[QrcodeResult]] = []
            for try await item in group { collected.append(item) }
            return collected
        }

        XCTAssertEqual(results.count, count)
        for item in results { XCTAssertEqual(item.map(\.text), ["SERIAL"]) }
        XCTAssertEqual(bridge.detectDataCalls, count)
        XCTAssertEqual(bridge.maxConcurrentDetections, 1)
        XCTAssertEqual(bridge.activeDetectionCount, 0)
    }

    func testSeparateDetectorsRunAsyncCallsConcurrentlyViaBarrier() async throws {
        let enteredA = DispatchSemaphore(value: 0)
        let enteredB = DispatchSemaphore(value: 0)
        let timedOut = AsyncStateBox(false)
        let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "PARALLEL")], onDetect: { input in
            guard case .data(let bytes, _) = input else { return }
            let peer = (bytes == [1]) ? enteredB : enteredA
            (bytes == [1] ? enteredA : enteredB).signal()
            if peer.wait(timeout: .now() + .seconds(5)) != .success { timedOut.withValue { $0 = true } }
        })

        let detectorA = try QrcodeDetector(bridge: bridge)
        let detectorB = try QrcodeDetector(bridge: bridge)
        defer { enteredA.signal(); enteredB.signal(); detectorA.close(); detectorB.close() }

        let taskA = Task { try await detectorA.detect(data: Data([1])) }
        let taskB = Task { try await detectorB.detect(data: Data([2])) }
        let resultsA = try await taskA.value; let resultsB = try await taskB.value

        XCTAssertFalse(timedOut.withValue { $0 })
        XCTAssertEqual(resultsA.map(\.text), ["PARALLEL"])
        XCTAssertEqual(resultsB.map(\.text), ["PARALLEL"])
        XCTAssertEqual(bridge.detectDataCalls, 2)
        XCTAssertEqual(bridge.maxConcurrentDetections, 2)
        XCTAssertEqual(bridge.activeDetectionCount, 0)
    }
}
