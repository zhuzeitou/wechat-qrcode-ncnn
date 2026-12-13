import Foundation

final class DetectorExecutor: @unchecked Sendable {
    private let queue = DispatchQueue(label: "xyz.zhuzeitou.qrcode.detector.\(UUID().uuidString)",
                                      qos: .userInitiated)
    private let queueKey = DispatchSpecificKey<UInt8>()

    init() {
        queue.setSpecific(key: queueKey, value: 1)
    }

    func runSync<T>(_ work: () throws -> T) rethrows -> T {
        // A synchronous native callback can already be on this detector's queue.
        if DispatchQueue.getSpecific(key: queueKey) != nil { return try work() }
        return try queue.sync(execute: work)
    }

    func enqueue(_ work: @escaping @Sendable () -> Void) {
        queue.async(execute: work)
    }
}
