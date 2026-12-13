import Foundation

// The native sink retains this state, never the public logger. Closing rejects
// new borrows immediately, but removal and existing creation calls still need the handle.
final class LoggerLifetime: @unchecked Sendable {
    private let lock = NSLock()
    private let bridge: any NativeLogBridge
    private var handle: NativeLoggerHandle?
    private var isClosing = false
    private var activeBorrows = 0
    private var sinkQuiesced = false

    init(handle: NativeLoggerHandle, bridge: any NativeLogBridge) {
        self.handle = handle
        self.bridge = bridge
    }

    var isClosed: Bool { lock.synchronized { isClosing } }

    func tryBorrowHandle() -> NativeLoggerHandle? {
        lock.synchronized {
            guard !isClosing, let handle else { return nil }
            activeBorrows += 1
            return handle
        }
    }

    func currentHandleForSinkOperation() -> NativeLoggerHandle? { lock.synchronized { handle } }

    func beginClose() -> Bool {
        lock.synchronized {
            guard !isClosing else { return false }
            isClosing = true
            return true
        }
    }

    func endBorrow() { updateAndReleaseIfReady { activeBorrows -= 1 } }
    func markSinkQuiesced() { updateAndReleaseIfReady { sinkQuiesced = true } }

    private func updateAndReleaseIfReady(_ update: () -> Void) {
        let pending = lock.synchronized { () -> NativeLoggerHandle? in
            update()
            guard isClosing, activeBorrows == 0, sinkQuiesced else { return nil }
            defer { handle = nil }
            return handle
        }
        if let pending { _ = bridge.releaseLogger(pending) }
    }
}

struct LoggerSinkBackend: ManagedLogSinkBackend {
    let lifetime: LoggerLifetime
    let bridge: any NativeLogBridge

    func addSink(target: any NativeLogSinkTarget, lifetimeToken: UInt64,
                 minLevel: QrcodeLogLevel) -> NativeSinkRegistration {
        guard let handle = lifetime.tryBorrowHandle() else { return (QrcodeError.invalidHandle.rawCode, 0) }
        defer { lifetime.endBorrow() }
        return bridge.addLoggerLogSink(handle, target: target, lifetimeToken: lifetimeToken, minLevel: minLevel)
    }

    func removeSink(_ sinkID: NativeLogSinkID) -> Int32 {
        guard let handle = lifetime.currentHandleForSinkOperation() else { return QrcodeError.invalidHandle.rawCode }
        return bridge.removeLoggerLogSink(handle, sinkID: sinkID)
    }

    func setSinkLevel(_ sinkID: NativeLogSinkID, minLevel: QrcodeLogLevel) -> Int32 {
        guard let handle = lifetime.currentHandleForSinkOperation() else { return QrcodeError.invalidHandle.rawCode }
        return bridge.setLoggerLogSinkLevel(handle, sinkID: sinkID, minLevel: minLevel)
    }
}
