import Foundation

// The lock protects leases, not inference. Never hold it across a native call:
// the native code may synchronously call back into close().
final class DetectorLifetime: @unchecked Sendable {
    private let lock = NSLock()
    private let bridge: any NativeBridge
    private var handle: NativeDetectorHandle?
    private var isClosing = false
    private var inFlightCount = 0

    init(handle: NativeDetectorHandle, bridge: any NativeBridge) {
        self.handle = handle
        self.bridge = bridge
    }

    var isClosed: Bool { lock.synchronized { isClosing } }

    func tryAcquireLease() -> NativeDetectorHandle? {
        lock.synchronized {
            guard !isClosing, let handle else { return nil }
            inFlightCount += 1
            return handle
        }
    }

    func releaseLease() {
        let pending = lock.synchronized {
            inFlightCount -= 1
            return takeIfIdle()
        }
        if let pending { _ = bridge.releaseDetector(pending) }
    }

    func close() {
        let pending = lock.synchronized { () -> NativeDetectorHandle? in
            guard !isClosing else { return nil }
            isClosing = true
            return takeIfIdle()
        }
        if let pending { _ = bridge.releaseDetector(pending) }
    }

    private func takeIfIdle() -> NativeDetectorHandle? {
        guard isClosing, inFlightCount == 0 else { return nil }
        defer { handle = nil }
        return handle
    }

    deinit { close() }
}
