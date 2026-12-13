import Foundation
@testable import ZZTQRCode

internal final class FakeNativeLogBridge: NativeLogBridge, @unchecked Sendable {
    enum DestroyMode: Sendable {
        case immediate
        case deferred
    }

    struct RegisteredSink: Sendable, Equatable {
        let sinkID: NativeLogSinkID
        let lifetimeToken: UInt64
        let minLevel: QrcodeLogLevel
        let logger: NativeLoggerHandle?
    }

    private struct SinkRecord {
        let sinkID: NativeLogSinkID
        let target: any NativeLogSinkTarget
        let lifetimeToken: UInt64
        var minLevel: QrcodeLogLevel
        let logger: NativeLoggerHandle?

        var registered: RegisteredSink {
            RegisteredSink(sinkID: sinkID, lifetimeToken: lifetimeToken, minLevel: minLevel, logger: logger)
        }
    }

    private let lock = NSLock()
    private var nextHandleID = 1
    private var nextSinkID: NativeLogSinkID = 1

    private var _createStatus: Int32
    private var _nilLogger: Bool?
    private var _releaseLoggerStatus: Int32
    private var _addStatus: Int32
    private var _setLevelStatus: Int32
    private var _removeStatus: Int32
    private var _destroyMode: DestroyMode

    private var createStatusQueue: [Int32] = []
    private var releaseLoggerStatusQueue: [Int32] = []
    private var addStatusQueue: [Int32] = []
    private var setLevelStatusQueue: [Int32] = []
    private var removeStatusQueue: [Int32] = []

    private var _onAddSink: (@Sendable () -> Void)?
    private var _onSetSinkLevel: (@Sendable () -> Void)?
    private var _onRemoveSink: (@Sendable () -> Void)?
    private var _onReleaseLogger: (@Sendable () -> Void)?

    private var activeLoggers: Set<NativeLoggerHandle> = []
    private var runtimeSinks: [NativeLogSinkID: SinkRecord] = [:]
    private var loggerSinks: [NativeLoggerHandle: [NativeLogSinkID: SinkRecord]] = [:]
    private var deferredDestroys: [NativeLogSinkID: SinkRecord] = [:]

    private var _addRuntimeCalls = 0
    private var _removeRuntimeCalls = 0
    private var _setRuntimeLevelCalls = 0
    private var _createLoggerCalls = 0
    private var _releaseLoggerCalls = 0
    private var _addLoggerSinkCalls = 0
    private var _removeLoggerSinkCalls = 0
    private var _setLoggerSinkLevelCalls = 0

    private var _invalidLoggerReleases = 0
    private var _invalidLoggerUses = 0
    private var _invalidSinkRemovals = 0
    private var _invalidSinkLevelUpdates = 0
    private var _prematureLoggerReleases = 0

    init(
        createStatus: Int32 = 0,
        nilLogger: Bool? = nil,
        releaseLoggerStatus: Int32 = 0,
        addStatus: Int32 = 0,
        setLevelStatus: Int32 = 0,
        removeStatus: Int32 = 0,
        destroyMode: DestroyMode = .immediate,
        onAddSink: (@Sendable () -> Void)? = nil,
        onSetSinkLevel: (@Sendable () -> Void)? = nil,
        onRemoveSink: (@Sendable () -> Void)? = nil,
        onReleaseLogger: (@Sendable () -> Void)? = nil
    ) {
        self._createStatus = createStatus
        self._nilLogger = nilLogger
        self._releaseLoggerStatus = releaseLoggerStatus
        self._addStatus = addStatus
        self._setLevelStatus = setLevelStatus
        self._removeStatus = removeStatus
        self._destroyMode = destroyMode
        self._onAddSink = onAddSink
        self._onSetSinkLevel = onSetSinkLevel
        self._onRemoveSink = onRemoveSink
        self._onReleaseLogger = onReleaseLogger
    }

    var createStatus: Int32 {
        get { lock.synchronized { _createStatus } }
        set { lock.synchronized { _createStatus = newValue } }
    }

    var nilLogger: Bool? {
        get { lock.synchronized { _nilLogger } }
        set { lock.synchronized { _nilLogger = newValue } }
    }

    var releaseLoggerStatus: Int32 {
        get { lock.synchronized { _releaseLoggerStatus } }
        set { lock.synchronized { _releaseLoggerStatus = newValue } }
    }

    var addStatus: Int32 {
        get { lock.synchronized { _addStatus } }
        set { lock.synchronized { _addStatus = newValue } }
    }

    var setLevelStatus: Int32 {
        get { lock.synchronized { _setLevelStatus } }
        set { lock.synchronized { _setLevelStatus = newValue } }
    }

    var removeStatus: Int32 {
        get { lock.synchronized { _removeStatus } }
        set { lock.synchronized { _removeStatus = newValue } }
    }

    var destroyMode: DestroyMode {
        get { lock.synchronized { _destroyMode } }
        set { lock.synchronized { _destroyMode = newValue } }
    }

    var onAddSink: (@Sendable () -> Void)? {
        get { lock.synchronized { _onAddSink } }
        set { lock.synchronized { _onAddSink = newValue } }
    }

    var onSetSinkLevel: (@Sendable () -> Void)? {
        get { lock.synchronized { _onSetSinkLevel } }
        set { lock.synchronized { _onSetSinkLevel = newValue } }
    }

    var onRemoveSink: (@Sendable () -> Void)? {
        get { lock.synchronized { _onRemoveSink } }
        set { lock.synchronized { _onRemoveSink = newValue } }
    }

    var onReleaseLogger: (@Sendable () -> Void)? {
        get { lock.synchronized { _onReleaseLogger } }
        set { lock.synchronized { _onReleaseLogger = newValue } }
    }

    func enqueueCreateStatus(_ statuses: Int32...) {
        lock.synchronized { createStatusQueue.append(contentsOf: statuses) }
    }

    func enqueueReleaseLoggerStatus(_ statuses: Int32...) {
        lock.synchronized { releaseLoggerStatusQueue.append(contentsOf: statuses) }
    }

    func enqueueAddStatus(_ statuses: Int32...) {
        lock.synchronized { addStatusQueue.append(contentsOf: statuses) }
    }

    func enqueueSetLevelStatus(_ statuses: Int32...) {
        lock.synchronized { setLevelStatusQueue.append(contentsOf: statuses) }
    }

    func enqueueRemoveStatus(_ statuses: Int32...) {
        lock.synchronized { removeStatusQueue.append(contentsOf: statuses) }
    }

    var addRuntimeCalls: Int { lock.synchronized { _addRuntimeCalls } }
    var removeRuntimeCalls: Int { lock.synchronized { _removeRuntimeCalls } }
    var setRuntimeLevelCalls: Int { lock.synchronized { _setRuntimeLevelCalls } }
    var createLoggerCalls: Int { lock.synchronized { _createLoggerCalls } }
    var releaseLoggerCalls: Int { lock.synchronized { _releaseLoggerCalls } }
    var addLoggerSinkCalls: Int { lock.synchronized { _addLoggerSinkCalls } }
    var removeLoggerSinkCalls: Int { lock.synchronized { _removeLoggerSinkCalls } }
    var setLoggerSinkLevelCalls: Int { lock.synchronized { _setLoggerSinkLevelCalls } }

    var invalidLoggerReleases: Int { lock.synchronized { _invalidLoggerReleases } }
    var invalidLoggerUses: Int { lock.synchronized { _invalidLoggerUses } }
    var invalidSinkRemovals: Int { lock.synchronized { _invalidSinkRemovals } }
    var invalidSinkLevelUpdates: Int { lock.synchronized { _invalidSinkLevelUpdates } }
    var prematureLoggerReleases: Int { lock.synchronized { _prematureLoggerReleases } }

    var activeLoggerCount: Int { lock.synchronized { activeLoggers.count } }
    var activeLoggerHandles: Set<NativeLoggerHandle> { lock.synchronized { activeLoggers } }
    var activeRuntimeSinkCount: Int { lock.synchronized { runtimeSinks.count } }
    var pendingDeferredDestroyCount: Int { lock.synchronized { deferredDestroys.count } }
    var pendingDeferredDestroySinkIDs: [NativeLogSinkID] {
        lock.synchronized { deferredDestroys.keys.sorted() }
    }

    var activeRuntimeSinks: [RegisteredSink] {
        lock.synchronized {
            runtimeSinks.values.sorted { $0.sinkID < $1.sinkID }.map(\.registered)
        }
    }

    var currentRuntimeSink: RegisteredSink? { activeRuntimeSinks.last }
    var currentRuntimeSinkID: NativeLogSinkID? { currentRuntimeSink?.sinkID }
    var currentRuntimeLifetimeToken: UInt64? { currentRuntimeSink?.lifetimeToken }
    var currentRuntimeLevel: QrcodeLogLevel? { currentRuntimeSink?.minLevel }

    func activeSinkCount(for logger: NativeLoggerHandle) -> Int {
        lock.synchronized { loggerSinks[logger]?.count ?? 0 }
    }

    func activeSinks(for logger: NativeLoggerHandle) -> [RegisteredSink] {
        lock.synchronized {
            (loggerSinks[logger]?.values.sorted { $0.sinkID < $1.sinkID } ?? []).map(\.registered)
        }
    }

    func currentSink(for logger: NativeLoggerHandle) -> RegisteredSink? {
        activeSinks(for: logger).last
    }

    func sinkInfo(sinkID: NativeLogSinkID) -> RegisteredSink? {
        lock.synchronized {
            if let record = runtimeSinks[sinkID] {
                return record.registered
            }
            return loggerSinks.values.lazy.compactMap { $0[sinkID]?.registered }.first
        }
    }

    func addRuntimeLogSink(
        target: any NativeLogSinkTarget,
        lifetimeToken: UInt64,
        minLevel: QrcodeLogLevel
    ) -> (status: Int32, sinkID: NativeLogSinkID) {
        performAdd(logger: nil, target: target, lifetimeToken: lifetimeToken, minLevel: minLevel)
    }

    func removeRuntimeLogSink(_ sinkID: NativeLogSinkID) -> Int32 {
        performRemove(logger: nil, sinkID: sinkID)
    }

    func setRuntimeLogSinkLevel(_ sinkID: NativeLogSinkID, minLevel: QrcodeLogLevel) -> Int32 {
        performSetLevel(logger: nil, sinkID: sinkID, minLevel: minLevel)
    }

    func createLogger() -> (status: Int32, handle: NativeLoggerHandle?) {
        lock.synchronized {
            _createLoggerCalls += 1
            let status = nextStatus(&createStatusQueue, fallback: _createStatus)
            let shouldReturnHandle = !(_nilLogger ?? (status != 0))
            guard shouldReturnHandle else { return (status, nil) }
            let handle = NativeLoggerHandle(rawValue: allocatePointerLocked())
            activeLoggers.insert(handle)
            return (status, handle)
        }
    }

    func releaseLogger(_ handle: NativeLoggerHandle) -> Int32 {
        let hook = lock.synchronized { () -> (@Sendable () -> Void)? in
            _releaseLoggerCalls += 1
            return _onReleaseLogger
        }
        hook?()

        return lock.synchronized {
            let status = nextStatus(&releaseLoggerStatusQueue, fallback: _releaseLoggerStatus)
            guard status == 0 else { return status }
            guard activeLoggers.remove(handle) != nil else {
                _invalidLoggerReleases += 1
                return -1
            }
            let hasActive = loggerSinks[handle]?.isEmpty == false
            let hasDeferred = deferredDestroys.values.contains { $0.logger == handle }
            if hasActive || hasDeferred {
                _prematureLoggerReleases += 1
            }
            loggerSinks.removeValue(forKey: handle)
            return 0
        }
    }

    func addLoggerLogSink(
        _ logger: NativeLoggerHandle,
        target: any NativeLogSinkTarget,
        lifetimeToken: UInt64,
        minLevel: QrcodeLogLevel
    ) -> (status: Int32, sinkID: NativeLogSinkID) {
        performAdd(logger: logger, target: target, lifetimeToken: lifetimeToken, minLevel: minLevel)
    }

    func removeLoggerLogSink(_ logger: NativeLoggerHandle, sinkID: NativeLogSinkID) -> Int32 {
        performRemove(logger: logger, sinkID: sinkID)
    }

    func setLoggerLogSinkLevel(
        _ logger: NativeLoggerHandle,
        sinkID: NativeLogSinkID,
        minLevel: QrcodeLogLevel
    ) -> Int32 {
        performSetLevel(logger: logger, sinkID: sinkID, minLevel: minLevel)
    }

    func emitRuntime(_ event: QrcodeLogEvent) {
        deliver(event, from: lock.synchronized {
            matchingTargetsLocked(in: runtimeSinks, level: event.level)
        })
    }

    func emitLogger(_ logger: NativeLoggerHandle, event: QrcodeLogEvent) {
        deliver(event, from: lock.synchronized {
            guard activeLoggers.contains(logger), let sinks = loggerSinks[logger] else { return [] }
            return matchingTargetsLocked(in: sinks, level: event.level)
        })
    }

    func emitStale(target: any NativeLogSinkTarget, event: QrcodeLogEvent, lifetimeToken: UInt64) {
        target.receiveNativeLog(event, lifetimeToken: lifetimeToken)
    }

    func fireDestroy(target: any NativeLogSinkTarget, lifetimeToken: UInt64) {
        target.nativeLogSinkDidDestroy(lifetimeToken: lifetimeToken)
    }

    @discardableResult
    func completeDeferredDestroy(sinkID: NativeLogSinkID) -> Bool {
        let record = lock.synchronized { deferredDestroys.removeValue(forKey: sinkID) }
        guard let record else { return false }
        record.target.nativeLogSinkDidDestroy(lifetimeToken: record.lifetimeToken)
        return true
    }

    @discardableResult
    func completeAllDeferredDestroys() -> Int {
        let records = lock.synchronized {
            let sorted = deferredDestroys.values.sorted { $0.sinkID < $1.sinkID }
            deferredDestroys.removeAll()
            return sorted
        }
        for record in records {
            record.target.nativeLogSinkDidDestroy(lifetimeToken: record.lifetimeToken)
        }
        return records.count
    }

    private func performAdd(
        logger: NativeLoggerHandle?,
        target: any NativeLogSinkTarget,
        lifetimeToken: UInt64,
        minLevel: QrcodeLogLevel
    ) -> (status: Int32, sinkID: NativeLogSinkID) {
        let hook = lock.synchronized { () -> (@Sendable () -> Void)? in
            if logger == nil { _addRuntimeCalls += 1 } else { _addLoggerSinkCalls += 1 }
            return _onAddSink
        }
        hook?()

        return lock.synchronized {
            if let logger, !activeLoggers.contains(logger) {
                _invalidLoggerUses += 1
                return (-1, 0)
            }
            let status = nextStatus(&addStatusQueue, fallback: _addStatus)
            guard status == 0 else { return (status, 0) }
            let sinkID = allocateSinkIDLocked()
            let record = SinkRecord(
                sinkID: sinkID,
                target: target,
                lifetimeToken: lifetimeToken,
                minLevel: minLevel,
                logger: logger
            )
            if let logger {
                loggerSinks[logger, default: [:]][sinkID] = record
            } else {
                runtimeSinks[sinkID] = record
            }
            return (0, sinkID)
        }
    }

    private func performRemove(logger: NativeLoggerHandle?, sinkID: NativeLogSinkID) -> Int32 {
        let hook = lock.synchronized { () -> (@Sendable () -> Void)? in
            if logger == nil { _removeRuntimeCalls += 1 } else { _removeLoggerSinkCalls += 1 }
            return _onRemoveSink
        }
        var removed: SinkRecord?
        let status: Int32 = lock.synchronized {
            if let logger, !activeLoggers.contains(logger) {
                _invalidLoggerUses += 1
                return -1
            }
            let injected = nextStatus(&removeStatusQueue, fallback: _removeStatus)
            guard injected == 0 else { return injected }
            let record: SinkRecord?
            if let logger {
                record = sinkID == 0 ? nil : loggerSinks[logger]?.removeValue(forKey: sinkID)
            } else {
                record = sinkID == 0 ? nil : runtimeSinks.removeValue(forKey: sinkID)
            }
            guard let record else {
                _invalidSinkRemovals += 1
                return -1
            }
            if _destroyMode == .deferred {
                deferredDestroys[sinkID] = record
            } else {
                removed = record
            }
            return 0
        }

        // Signal retirement only once the pending destroy is observable to another thread.
        hook?()
        if let removed {
            removed.target.nativeLogSinkDidDestroy(lifetimeToken: removed.lifetimeToken)
        }
        return status
    }

    private func performSetLevel(
        logger: NativeLoggerHandle?,
        sinkID: NativeLogSinkID,
        minLevel: QrcodeLogLevel
    ) -> Int32 {
        let hook = lock.synchronized { () -> (@Sendable () -> Void)? in
            if logger == nil { _setRuntimeLevelCalls += 1 } else { _setLoggerSinkLevelCalls += 1 }
            return _onSetSinkLevel
        }
        hook?()

        return lock.synchronized {
            if let logger, !activeLoggers.contains(logger) {
                _invalidLoggerUses += 1
                return -1
            }
            let status = nextStatus(&setLevelStatusQueue, fallback: _setLevelStatus)
            guard status == 0 else { return status }
            let exists: Bool
            if let logger {
                exists = sinkID != 0 && loggerSinks[logger]?[sinkID] != nil
            } else {
                exists = sinkID != 0 && runtimeSinks[sinkID] != nil
            }
            guard exists else {
                _invalidSinkLevelUpdates += 1
                return -1
            }
            if let logger {
                loggerSinks[logger]?[sinkID]?.minLevel = minLevel
            } else {
                runtimeSinks[sinkID]?.minLevel = minLevel
            }
            return 0
        }
    }

    private func matchingTargetsLocked(
        in sinks: [NativeLogSinkID: SinkRecord],
        level: QrcodeLogLevel
    ) -> [(any NativeLogSinkTarget, UInt64)] {
        sinks.values
            .filter { level >= $0.minLevel }
            .sorted { $0.sinkID < $1.sinkID }
            .map { ($0.target, $0.lifetimeToken) }
    }

    private func deliver(_ event: QrcodeLogEvent, from targets: [(any NativeLogSinkTarget, UInt64)]) {
        for (target, lifetimeToken) in targets {
            target.receiveNativeLog(event, lifetimeToken: lifetimeToken)
        }
    }

    private func nextStatus(_ queue: inout [Int32], fallback: Int32) -> Int32 {
        queue.isEmpty ? fallback : queue.removeFirst()
    }

    private func allocateSinkIDLocked() -> NativeLogSinkID {
        let id = nextSinkID
        nextSinkID += 1
        return id
    }

    private func allocatePointerLocked() -> OpaquePointer {
        let id = nextHandleID
        nextHandleID += 1
        return OpaquePointer(bitPattern: id)!
    }
}
