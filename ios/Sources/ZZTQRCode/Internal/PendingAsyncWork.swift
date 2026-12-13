import Foundation

// Only for immutable images or buffers borrowed under a read-only contract.
struct UncheckedSendableBox<Value>: @unchecked Sendable {
    let value: Value
    init(_ value: Value) { self.value = value }
}

// Cancellation may take a queued continuation. Once execution begins only
// the worker may resume it, after all native handles and buffers are safe.
final class PendingAsyncWork: @unchecked Sendable {
    private enum Phase { case queued, running, completed }
    private typealias Continuation = CheckedContinuation<[QrcodeResult], Error>

    typealias Operation = @Sendable (_ isCancelled: @Sendable () -> Bool) throws -> [QrcodeResult]

    private let lock = NSLock()
    private var operation: Operation?
    private var continuation: Continuation?
    private var phase = Phase.queued
    private var cancelRequested = false

    init(_ operation: @escaping Operation) {
        self.operation = operation
    }

    var isCancelled: Bool { lock.synchronized { cancelRequested } }

    func attachAndShouldEnqueue(_ continuation: CheckedContinuation<[QrcodeResult], Error>) -> Bool {
        let enqueue = lock.synchronized {
            if cancelRequested {
                phase = .completed
                return false
            }
            self.continuation = continuation
            return true
        }
        if !enqueue { continuation.resume(throwing: CancellationError()) }
        return enqueue
    }

    func cancel() {
        var dropped: Operation?
        let pending = lock.synchronized { () -> Continuation? in
            cancelRequested = true
            guard phase == .queued else { return nil }
            dropped = operation
            operation = nil
            return continuation == nil ? nil : takeContinuation()
        }
        // A captured object's destructor can call back into the detector.
        withExtendedLifetime(dropped) {}
        dropped = nil
        pending?.resume(throwing: CancellationError())
    }

    func beginExecution() -> Operation? {
        lock.synchronized {
            guard phase == .queued, !cancelRequested, let operation else { return nil }
            phase = .running
            self.operation = nil
            return operation
        }
    }

    func finish(with result: Result<[QrcodeResult], Error>) {
        let (pending, cancelled) = lock.synchronized { (takeContinuation(), cancelRequested) }
        if cancelled {
            pending?.resume(throwing: CancellationError())
        } else {
            pending?.resume(with: result)
        }
    }

    private func takeContinuation() -> Continuation? {
        phase = .completed
        defer { continuation = nil }
        return continuation
    }
}
