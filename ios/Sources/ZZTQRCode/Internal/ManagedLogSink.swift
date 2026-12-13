import Foundation
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

protocol ManagedLogSinkBackend: Sendable {
    func addSink(target: any NativeLogSinkTarget, lifetimeToken: UInt64,
                 minLevel: QrcodeLogLevel) -> NativeSinkRegistration
    func removeSink(_ sinkID: NativeLogSinkID) -> Int32
    func setSinkLevel(_ sinkID: NativeLogSinkID, minLevel: QrcodeLogLevel) -> Int32
}

struct RuntimeLogSinkBackend: ManagedLogSinkBackend {
    let bridge: any NativeLogBridge

    func addSink(target: any NativeLogSinkTarget, lifetimeToken: UInt64,
                 minLevel: QrcodeLogLevel) -> NativeSinkRegistration {
        bridge.addRuntimeLogSink(target: target, lifetimeToken: lifetimeToken, minLevel: minLevel)
    }

    func removeSink(_ sinkID: NativeLogSinkID) -> Int32 {
        bridge.removeRuntimeLogSink(sinkID)
    }

    func setSinkLevel(_ sinkID: NativeLogSinkID, minLevel: QrcodeLogLevel) -> Int32 {
        bridge.setRuntimeLogSinkLevel(sinkID, minLevel: minLevel)
    }
}

// Native callbacks are synchronous and can nest across destinations on one thread.
private final class ThreadCallbackState {
    var nativeDepth = 0
    var pendingReconciles: [ManagedLogSink] = []
    var activeSinks: [ObjectIdentifier] = []
}

private enum ThreadCallbackStorage {
    private static let key: pthread_key_t = {
        var key = pthread_key_t()
        let status = pthread_key_create(&key) { pointer in
            #if !canImport(Darwin)
            guard let pointer else { return }
            #endif
            Unmanaged<ThreadCallbackState>.fromOpaque(pointer).release()
        }
        precondition(status == 0)
        return key
    }()

    static func existing() -> ThreadCallbackState? {
        guard let raw = pthread_getspecific(key) else { return nil }
        return Unmanaged<ThreadCallbackState>.fromOpaque(raw).takeUnretainedValue()
    }

    static func current() -> ThreadCallbackState {
        if let state = existing() { return state }
        let state = ThreadCallbackState()
        let status = pthread_setspecific(key, Unmanaged.passRetained(state).toOpaque())
        precondition(status == 0)
        return state
    }

    static func clearIfEmpty(_ state: ThreadCallbackState) {
        guard state.nativeDepth == 0, state.pendingReconciles.isEmpty, state.activeSinks.isEmpty,
              existing() === state else { return }
        let status = pthread_setspecific(key, nil)
        precondition(status == 0)
        Unmanaged.passUnretained(state).release()
    }
}

final class ManagedLogSink: NativeLogSinkTarget, @unchecked Sendable {
    final class SubscriptionEntry {
        enum Handler: Sendable {
            case direct(@Sendable (QrcodeLogEvent) -> Void)
            case mainActor(@MainActor @Sendable (QrcodeLogEvent) -> Void)
        }

        let id: UInt64
        fileprivate var handler: Handler?
        fileprivate var active: Bool { handler != nil }

        init(id: UInt64, handler: Handler) {
            self.id = id
            self.handler = handler
        }

        fileprivate func deactivate() -> Handler? {
            defer { handler = nil }
            return handler
        }
    }

    private final class SinkLifetime {
        let token: UInt64
        var destroyed = false
        init(token: UInt64) { self.token = token }
    }

    private enum Change { case add, update, remove }
    private enum CompletionOwner { case initiator, destroyCallback }
    private let backend: any ManagedLogSinkBackend
    private let dispatcher: any MainActorDispatcher
    private let onQuiesced: (@Sendable (Bool) -> Void)?
    // Protects all mutable fields, including entries and lifetime. Never call out under it.
    private let condition = NSCondition()
    private var direct: [SubscriptionEntry] = []
    private var main: [SubscriptionEntry] = []
    private var closed = false
    private var notifyOnIdle = false
    private var transitioning = false
    private var completionOwner = CompletionOwner.initiator
    private var nextLifetimeToken: UInt64 = 1
    private var nextSubscriptionID: UInt64 = 1
    private var desiredLevel: QrcodeLogLevel
    private var actualLevel = QrcodeLogLevel.verbose
    private var sinkID: NativeLogSinkID = 0
    private var activeLifetime: SinkLifetime?

    init(backend: any ManagedLogSinkBackend, dispatcher: any MainActorDispatcher = DefaultMainActorDispatcher.shared,
         minimumLevel: QrcodeLogLevel = .warn, onQuiesced: (@Sendable (Bool) -> Void)? = nil) {
        self.backend = backend
        self.dispatcher = dispatcher
        self.desiredLevel = minimumLevel
        self.onQuiesced = onQuiesced
    }

    var minimumLevel: QrcodeLogLevel { condition.synchronized { desiredLevel } }
    var isQuiesced: Bool { condition.synchronized { !transitioning && activeLifetime == nil } }

    func setMinimumLevel(_ level: QrcodeLogLevel) throws {
        try condition.synchronized {
            guard !closed else { throw QrcodeError.invalidHandle }
            desiredLevel = level
        }
        if let error = QrcodeError(nativeStatus: schedule()) { throw error }
    }

    func subscribe(_ handler: @escaping @Sendable (QrcodeLogEvent) -> Void) throws -> QrcodeLogSubscription {
        try register(.direct(handler))
    }

    func subscribeOnMainActor(
        _ handler: @escaping @MainActor @Sendable (QrcodeLogEvent) -> Void
    ) throws -> QrcodeLogSubscription {
        try register(.mainActor(handler))
    }

    private func register(_ handler: SubscriptionEntry.Handler) throws -> QrcodeLogSubscription {
        let entry = try condition.synchronized {
            guard !closed else { throw QrcodeError.invalidHandle }
            let entry = SubscriptionEntry(id: nextSubscriptionID, handler: handler)
            nextSubscriptionID += 1
            switch handler {
            case .direct: direct.append(entry)
            case .mainActor: main.append(entry)
            }
            return entry
        }
        if let error = QrcodeError(nativeStatus: schedule()) {
            unsubscribe(entry)
            throw error
        }
        return QrcodeLogSubscription(sink: self, entry: entry)
    }

    func isSubscriptionActive(_ entry: SubscriptionEntry) -> Bool {
        condition.synchronized { entry.active }
    }

    func unsubscribe(_ entry: SubscriptionEntry) {
        let removed = condition.synchronized { () -> SubscriptionEntry.Handler? in
            switch entry.handler {
            case .direct: direct.removeAll { $0 === entry }
            case .mainActor: main.removeAll { $0 === entry }
            case nil: return nil
            }
            return entry.deactivate()
        }
        // Captured objects may themselves cancel subscriptions on deinit.
        guard removed != nil else { return }
        withExtendedLifetime(removed) {}
        _ = schedule()
    }

    func close() {
        let removed = condition.synchronized {
            if !closed { notifyOnIdle = true }
            closed = true
            defer { direct.removeAll(); main.removeAll() }
            return direct.compactMap { $0.deactivate() } + main.compactMap { $0.deactivate() }
        }
        withExtendedLifetime(removed) {}
        _ = schedule()
    }

    private func schedule() -> Int32 {
        guard let state = ThreadCallbackStorage.existing(), state.nativeDepth > 0 else {
            return reconcile(callbackOrigin: false)
        }
        if !state.pendingReconciles.contains(where: { $0 === self }) { state.pendingReconciles.append(self) }
        return 0
    }

    private func nextChange() -> Change? {
        if direct.isEmpty && main.isEmpty { return activeLifetime == nil ? nil : .remove }
        if activeLifetime == nil { return .add }
        return actualLevel == desiredLevel ? nil : .update
    }

    // One writer drives the registration to the latest desired state. A native callback
    // cannot wait for a writer: that writer may be waiting for this callback to return.
    private func reconcile(callbackOrigin: Bool) -> Int32 {
        defer { notifyIfIdle() }
        while true {
            condition.lock()
            while transitioning {
                if callbackOrigin { condition.unlock(); return 0 }
                condition.wait()
            }
            guard let change = nextChange() else { condition.unlock(); return 0 }
            transitioning = true
            completionOwner = .initiator
            if change == .add {
                activeLifetime = SinkLifetime(token: nextLifetimeToken)
                nextLifetimeToken += 1
            }
            let lifetime = activeLifetime!
            let level = desiredLevel
            var id = sinkID
            condition.unlock()

            let status: Int32
            switch change {
            case .add: (status, id) = backend.addSink(target: self, lifetimeToken: lifetime.token, minLevel: level)
            case .update: status = backend.setSinkLevel(id, minLevel: level)
            case .remove: status = backend.removeSink(id)
            }

            condition.synchronized {
                if change == .remove, status == 0, !lifetime.destroyed {
                    // Callback-origin removal can return before native destruction.
                    completionOwner = .destroyCallback
                    return
                }
                switch change {
                case .add:
                    if status == 0 && !lifetime.destroyed {
                        notifyOnIdle = true
                        sinkID = id
                        actualLevel = level
                    } else { clearRegistration() }
                case .remove:
                    if status == 0 || lifetime.destroyed { clearRegistration() }
                case .update:
                    if status == 0 { actualLevel = level }
                }
                finishTransition()
            }
            if status != 0 { return status }
        }
    }

    private func clearRegistration() {
        activeLifetime = nil
        sinkID = 0
    }

    private func finishTransition() {
        transitioning = false
        condition.broadcast()
    }

    private func notifyIfIdle() {
        guard let onQuiesced else { return }
        let idle = condition.synchronized { () -> Bool? in
            guard notifyOnIdle, !transitioning, activeLifetime == nil else { return nil }
            notifyOnIdle = false
            return closed
        }
        if let idle { onQuiesced(idle) }
    }

    func nativeLogSinkDidDestroy(lifetimeToken: UInt64) {
        let resume = condition.synchronized {
            guard let lifetime = activeLifetime, lifetime.token == lifetimeToken else { return false }
            lifetime.destroyed = true
            guard completionOwner == .destroyCallback else { return false }
            clearRegistration()
            finishTransition()
            return true
        }
        if resume { _ = reconcile(callbackOrigin: true) }
    }

    func receiveNativeLog(_ event: QrcodeLogEvent, lifetimeToken: UInt64) {
        let state = ThreadCallbackStorage.current()
        state.nativeDepth += 1
        defer {
            state.nativeDepth -= 1
            if state.nativeDepth == 0 {
                while let sink = state.pendingReconciles.popLast() { _ = sink.reconcile(callbackOrigin: true) }
            }
            ThreadCallbackStorage.clearIfEmpty(state)
        }
        dispatchEvent(event, lifetimeToken: lifetimeToken)
    }

    func dispatchManaged(_ event: QrcodeLogEvent) { dispatchEvent(event, lifetimeToken: nil) }

    private func dispatchEvent(_ event: QrcodeLogEvent, lifetimeToken: UInt64?) {
        // Direct delivery can borrow the COW entry list. Queued work must not retain handlers.
        let (entries, mainIDs) = condition.synchronized { () -> ([SubscriptionEntry], [UInt64]) in
            guard !closed, event.level >= desiredLevel else { return ([], []) }
            if let lifetimeToken, activeLifetime?.token != lifetimeToken { return ([], []) }
            return (direct, main.map(\.id))
        }
        guard !entries.isEmpty || !mainIDs.isEmpty else { return }
        inSinkScope {
            for entry in entries {
                if case let .direct(handler) = condition.synchronized({ entry.handler }) { handler(event) }
            }
            if !mainIDs.isEmpty {
                dispatcher.enqueue { [weak self] in
                    self?.deliverMainActor(subscriptionIDs: mainIDs, event: event)
                }
            }
        }
    }

    @MainActor
    private func deliverMainActor(subscriptionIDs: [UInt64], event: QrcodeLogEvent) {
        inSinkScope {
            for id in subscriptionIDs {
                let current = condition.synchronized { main.first { $0.id == id }?.handler }
                if case let .mainActor(handler) = current { handler(event) }
            }
        }
    }

    private func inSinkScope(_ body: () -> Void) {
        let state = ThreadCallbackStorage.current()
        let id = ObjectIdentifier(self)
        guard !state.activeSinks.contains(id) else { return }
        state.activeSinks.append(id)
        defer {
            state.activeSinks.removeLast()
            ThreadCallbackStorage.clearIfEmpty(state)
        }
        body()
    }
}
