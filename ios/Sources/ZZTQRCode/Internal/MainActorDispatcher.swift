import Foundation

protocol MainActorDispatcher: Sendable {
    func enqueue(_ work: @escaping @MainActor @Sendable () -> Void)
}

final class DefaultMainActorDispatcher: MainActorDispatcher, @unchecked Sendable {
    static let shared = DefaultMainActorDispatcher()

    #if canImport(Darwin)
    func enqueue(_ work: @escaping @MainActor @Sendable () -> Void) {
        DispatchQueue.main.async { MainActor.assumeIsolated { work() } }
    }
    #else
    // One drain task preserves enqueue order even without a main run loop.
    private let lock = NSLock()
    private var pending: [@MainActor @Sendable () -> Void] = []
    private var draining = false

    func enqueue(_ work: @escaping @MainActor @Sendable () -> Void) {
        let start = lock.synchronized {
            pending.append(work)
            defer { draining = true }
            return !draining
        }
        if start { Task { @MainActor in self.drain() } }
    }

    @MainActor private func drain() {
        while true {
            let batch = lock.synchronized {
                if pending.isEmpty { draining = false }
                defer { pending = [] }
                return pending
            }
            if batch.isEmpty { return }
            for work in batch { work() }
        }
    }
    #endif
}
