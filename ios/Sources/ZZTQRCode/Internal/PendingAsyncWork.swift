import Foundation

// Cancellation may take a queued continuation. Once execution begins only
// the worker may resume it, after all native handles and buffers are safe.
final class PendingAsyncWork: @unchecked Sendable {
    private enum Phase { case queued, running, completed }
    private typealias Continuation = CheckedContinuation<[QrcodeResult], Error>

    private let lock = NSLock()
    private var continuation: Continuation?
    private var phase = Phase.queued
    private var cancelRequested = false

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
        let pending = lock.synchronized { () -> Continuation? in
            cancelRequested = true
            guard phase == .queued, continuation != nil else { return nil }
            return takeContinuation()
        }
        pending?.resume(throwing: CancellationError())
    }

    func beginExecution() -> Bool {
        lock.synchronized {
            guard phase == .queued, !cancelRequested else { return false }
            phase = .running
            return true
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
