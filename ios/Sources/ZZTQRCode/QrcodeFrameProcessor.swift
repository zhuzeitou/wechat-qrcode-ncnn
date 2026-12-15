import Dispatch
import Foundation
#if canImport(CoreVideo)
import CoreVideo
#endif

public enum QrcodeFrameBackpressureStrategy: Sendable, Equatable {
    case dropIfBusy, keepLatest
}

public enum QrcodeFrameSubmitResult: Sendable, Equatable {
    case accepted, droppedBusy, droppedThrottled, droppedClosed, rejectedInvalidArgument
    public var isAccepted: Bool { self == .accepted }
}

public struct QrcodeFrameProcessorOptions: Sendable, Equatable {
    public var backpressureStrategy: QrcodeFrameBackpressureStrategy
    /// Maximum admission rate, or zero for unlimited.
    public var maxFps: Double
    public var deliverOnMainActor: Bool

    public init(backpressureStrategy: QrcodeFrameBackpressureStrategy = .dropIfBusy,
                maxFps: Double = 0, deliverOnMainActor: Bool = false) {
        self.backpressureStrategy = backpressureStrategy
        self.maxFps = maxFps
        self.deliverOnMainActor = deliverOnMainActor
    }
}

public struct QrcodeFrameProcessorStats: Sendable, Equatable {
    public fileprivate(set) var submittedFrames: UInt64 = 0
    public fileprivate(set) var acceptedFrames: UInt64 = 0
    public fileprivate(set) var processedFrames: UInt64 = 0
    public fileprivate(set) var droppedFrames: UInt64 = 0
    public fileprivate(set) var replacedFrames: UInt64 = 0
    public fileprivate(set) var failedFrames: UInt64 = 0
    public fileprivate(set) var lastProcessingDuration: TimeInterval = 0
}

/// Serial frame admission and decoding. Keep the processor alive for the stream.
/// Closing it does not close the detector or wait for a running decode.
public final class QrcodeFrameProcessor: @unchecked Sendable {
    private typealias Frame = @Sendable (QrcodeDetector) throws -> [QrcodeResult]
    private typealias Output = Result<[QrcodeResult], Error>
    private enum Delivery: Sendable {
        case worker(@Sendable (Output) -> Void)
        case main(@MainActor @Sendable (Output) -> Void)
    }

    private let detector: QrcodeDetector
    private let strategy: QrcodeFrameBackpressureStrategy
    private let interval: UInt64
    private let delivery: Delivery
    private let dispatcher: any MainActorDispatcher
    private let queue: DispatchQueue
    private let now: @Sendable () -> UInt64
    #if canImport(CoreVideo)
    private var accessor: any PixelBufferAccessor = DefaultPixelBufferAccessor.shared
    #endif

    // All stream state is protected by lock. Neither the dispatch block nor a
    // posted result captures a frame: releasing a camera buffer may reenter us.
    private let lock = NSLock()
    private var counters = QrcodeFrameProcessorStats()
    private var lastAccepted: UInt64?
    private var closed = false
    private var preparing = false
    private var busy = false
    private var current: Frame?
    private var pending: Frame?

    public var isClosed: Bool { lock.synchronized { closed } }
    public var stats: QrcodeFrameProcessorStats { lock.synchronized { counters } }

    public convenience init(detector: QrcodeDetector, options: QrcodeFrameProcessorOptions = .init(),
                            onResult: @escaping @Sendable (Result<[QrcodeResult], Error>) -> Void) throws {
        try self.init(detector: detector, options: options, mainActorDispatcher: DefaultMainActorDispatcher.shared,
                      onResult: onResult)
    }

    public convenience init(detector: QrcodeDetector, options: QrcodeFrameProcessorOptions = .init(),
                            onMainActorResult: @escaping @MainActor @Sendable (Result<[QrcodeResult], Error>) -> Void) throws {
        try self.init(detector: detector, options: options, dispatcher: DefaultMainActorDispatcher.shared,
                      queue: Self.makeQueue(), clock: { DispatchTime.now().uptimeNanoseconds },
                      delivery: .main(onMainActorResult))
    }

    private static func makeQueue() -> DispatchQueue {
        DispatchQueue(label: "xyz.zhuzeitou.qrcode.frame-processor", qos: .userInitiated)
    }

    convenience init(detector: QrcodeDetector, options: QrcodeFrameProcessorOptions = .init(),
                     mainActorDispatcher: any MainActorDispatcher = DefaultMainActorDispatcher.shared,
                     workerQueue: DispatchQueue = QrcodeFrameProcessor.makeQueue(),
                     nowNanos: @escaping @Sendable () -> UInt64 = { DispatchTime.now().uptimeNanoseconds },
                     onResult: @escaping @Sendable (Result<[QrcodeResult], Error>) -> Void) throws {
        let delivery: Delivery = options.deliverOnMainActor ? .main { onResult($0) } : .worker(onResult)
        try self.init(detector: detector, options: options, dispatcher: mainActorDispatcher,
                      queue: workerQueue, clock: nowNanos, delivery: delivery)
    }

    #if canImport(CoreVideo)
    convenience init(detector: QrcodeDetector, options: QrcodeFrameProcessorOptions = .init(),
                     accessor: any PixelBufferAccessor,
                     mainActorDispatcher: any MainActorDispatcher = DefaultMainActorDispatcher.shared,
                     workerQueue: DispatchQueue = QrcodeFrameProcessor.makeQueue(),
                     nowNanos: @escaping @Sendable () -> UInt64 = { DispatchTime.now().uptimeNanoseconds },
                     onResult: @escaping @Sendable (Result<[QrcodeResult], Error>) -> Void) throws {
        try self.init(detector: detector, options: options, mainActorDispatcher: mainActorDispatcher,
                      workerQueue: workerQueue, nowNanos: nowNanos, onResult: onResult)
        self.accessor = accessor
    }
    #endif

    private init(detector: QrcodeDetector, options: QrcodeFrameProcessorOptions, dispatcher: any MainActorDispatcher,
                 queue: DispatchQueue, clock: @escaping @Sendable () -> UInt64, delivery: Delivery) throws {
        guard options.maxFps.isFinite, options.maxFps >= 0 else { throw QrcodeError.invalidArgument }
        self.detector = detector
        strategy = options.backpressureStrategy
        let nanos = options.maxFps == 0 ? 0 : (1e9 / options.maxFps).rounded(.up)
        interval = nanos >= Double(UInt64.max) ? UInt64.max : UInt64(nanos)
        self.dispatcher = dispatcher
        self.queue = queue
        now = clock
        self.delivery = delivery
    }

    /// Retains Data using copy-on-write. Do not reuse externally owned bytesNoCopy storage.
    /// Region coordinates are in the full image and use the top-left origin.
    @discardableResult
    public func submit(pixels: Data, format: QrcodePixelFormat, width: Int, height: Int,
                       stride: Int = 0, region: QrcodeRegion? = nil) -> QrcodeFrameSubmitResult {
        guard (try? PixelLayout(format: format, width: width, height: height, stride: stride,
                                byteCount: pixels.count)) != nil,
              region?.fits(imageWidth: width, imageHeight: height) ?? true else { return rejectInvalid() }
        return submit {
            { try $0.detectSync(pixels: pixels, format: format, width: width, height: height,
                                stride: stride, region: region) }
        }
    }

    #if canImport(CoreVideo)
    /// Borrow keeps a read-only reference until decode or discard. Copy takes a
    /// packed snapshot before returning, and only after passing admission checks.
    /// Region coordinates are in the full image and use the top-left origin.
    @discardableResult
    public func submit(pixelBuffer: CVPixelBuffer, region: QrcodeRegion? = nil,
                       ownership: QrcodePixelBufferOwnership = .borrow) -> QrcodeFrameSubmitResult {
        let access = accessor
        guard (try? PixelBufferAdapter.validate(pixelBuffer, region: region, accessor: access)) != nil else {
            return rejectInvalid()
        }
        return submit {
            switch ownership {
            case .borrow:
                let frame = UncheckedSendableBox(pixelBuffer)
                return { try $0.detectSync(pixelBuffer: frame.value, region: region, accessor: access) }
            case .copy:
                let snapshot = try QrcodePixelSnapshot(copying: pixelBuffer, region: region, accessor: access)
                return { try $0.detectSync(snapshot: snapshot) }
            }
        }
    }
    #endif

    private func rejectInvalid() -> QrcodeFrameSubmitResult {
        lock.synchronized { counters.submittedFrames += 1 }
        return .rejectedInvalidArgument
    }

    private func submit(prepare: () throws -> Frame) -> QrcodeFrameSubmitResult {
        let admission: QrcodeFrameSubmitResult = lock.synchronized {
            counters.submittedFrames += 1
            let reason: QrcodeFrameSubmitResult
            if closed || detector.isClosed {
                reason = .droppedClosed
            } else if interval > 0, let lastAccepted, now() &- lastAccepted < interval {
                reason = .droppedThrottled
            } else if preparing || (busy && strategy == .dropIfBusy) {
                reason = .droppedBusy
            } else {
                preparing = true
                return .accepted
            }
            counters.droppedFrames += 1
            return reason
        }
        guard admission.isAccepted else { return admission }
        let frame: Frame
        do { frame = try prepare() } catch {
            lock.synchronized { preparing = false }
            return .rejectedInvalidArgument
        }
        var replaced: Frame?
        var start = false
        let status: QrcodeFrameSubmitResult = lock.synchronized {
            preparing = false
            guard !closed, !detector.isClosed else {
                counters.droppedFrames += 1
                return .droppedClosed
            }
            counters.acceptedFrames += 1
            lastAccepted = now()
            if busy {
                replaced = pending
                if replaced != nil { counters.replacedFrames += 1 }
                pending = frame
            } else {
                busy = true
                current = frame
                start = true
            }
            return .accepted
        }
        withExtendedLifetime(replaced) {}
        if start { queue.async { [weak self] in self?.drain() } }
        return status
    }

    private func decodeCurrent() -> Output? {
        let frame = lock.synchronized { () -> Frame? in
            defer { current = nil }
            return current
        }
        guard let frame else { return nil }
        return Result { try frame(detector) }
    }

    private func drain() {
        while true {
            let start = now()
            guard let result = decodeCurrent() else { return }
            let duration = TimeInterval(now() &- start) / 1e9
            let more = lock.synchronized {
                counters.processedFrames += 1
                counters.lastProcessingDuration = duration
                if case .failure = result { counters.failedFrames += 1 }
                current = pending
                pending = nil
                busy = current != nil
                return busy
            }
            if !isClosed {
                switch delivery {
                case .worker(let callback): callback(result)
                case .main(let callback):
                    dispatcher.enqueue { [weak self] in
                        guard let self, !self.isClosed else { return }
                        callback(result)
                    }
                }
            }
            if !more { return }
        }
    }

    public func close() {
        let dropped = lock.synchronized {
            closed = true
            defer { current = nil; pending = nil }
            return (current, pending)
        }
        withExtendedLifetime(dropped) {}
    }

    deinit { close() }
}
