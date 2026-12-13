import Foundation

/// Cancels on deinit. A handler that has already started may finish.
public final class QrcodeLogSubscription: @unchecked Sendable {
    private typealias State = (sink: ManagedLogSink, entry: ManagedLogSink.SubscriptionEntry)
    private let lock = NSLock()
    private var state: State?

    init(sink: ManagedLogSink, entry: ManagedLogSink.SubscriptionEntry) {
        state = (sink, entry)
    }

    public var isCancelled: Bool {
        guard let current = lock.synchronized({ state }) else { return true }
        return !current.sink.isSubscriptionActive(current.entry)
    }

    public func cancel() {
        let current = lock.synchronized { () -> State? in
            defer { state = nil }
            return state
        }
        if let current { current.sink.unsubscribe(current.entry) }
    }

    deinit { cancel() }
}
