import Dispatch
import Foundation
import XCTest
@testable import ZZTQRCode

// MARK: - Local test doubles

private final class FrameResultSink: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: [Result<[QrcodeResult], Error>] = []
    let arrived = DispatchSemaphore(value: 0)

    func record(_ result: Result<[QrcodeResult], Error>) {
        lock.lock()
        stored.append(result)
        lock.unlock()
        arrived.signal()
    }

    var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return stored.count
    }

    var all: [Result<[QrcodeResult], Error>] {
        lock.lock()
        defer { lock.unlock() }
        return stored
    }

    func waitForCount(_ target: Int, timeout: TimeInterval = 5) -> Bool {
        let deadline = DispatchTime.now() + timeout
        while count < target {
            if arrived.wait(timeout: deadline) == .timedOut { return false }
        }
        return true
    }
}

/// Blocks the very first native decode so backpressure and close behaviour can be
/// observed while a frame is genuinely in flight. Later decodes pass straight through.
private final class FrameDetectionGate: @unchecked Sendable {
    private let lock = NSLock()
    private var claimed = false
    private let entered = DispatchSemaphore(value: 0)
    private let exit = DispatchSemaphore(value: 0)

    func blockFirstDetection() {
        lock.lock()
        let isFirst = !claimed
        claimed = true
        lock.unlock()
        guard isFirst else { return }
        entered.signal()
        _ = exit.wait(timeout: .now() + 5)
    }

    func waitUntilEntered(timeout: TimeInterval = 5) -> Bool {
        entered.wait(timeout: .now() + timeout) == .success
    }

    func release() { exit.signal() }
}

/// Forwards to the real native bridge while blocking the first pixel decode.
private final class RoiGateBridge: NativeBridge, @unchecked Sendable {
    private let gate: FrameDetectionGate
    private let base = DefaultNativeBridge.shared
    private let lock = NSLock()
    private var recordedRegions: [QrcodeRegion?] = []

    init(gate: FrameDetectionGate) {
        self.gate = gate
    }

    var regions: [QrcodeRegion?] { lock.synchronized { recordedRegions } }

    func createDetector(logger: NativeLoggerHandle?, propagateToRuntime: Bool) -> (status: Int32, handle: NativeDetectorHandle?) {
        base.createDetector(logger: logger, propagateToRuntime: propagateToRuntime)
    }

    func releaseDetector(_ handle: NativeDetectorHandle) -> Int32 {
        base.releaseDetector(handle)
    }

    func detectAndDecodeData(_ handle: NativeDetectorHandle, data: UnsafePointer<UInt8>,
                             length: Int32) -> NativeDetection {
        base.detectAndDecodeData(handle, data: data, length: length)
    }

    func detectAndDecodePath(_ handle: NativeDetectorHandle, path: UnsafePointer<UInt8>) -> NativeDetection {
        base.detectAndDecodePath(handle, path: path)
    }

    func detectAndDecodePixels(_ handle: NativeDetectorHandle, pixels: UnsafePointer<UInt8>,
                               format: QrcodePixelFormat, width: Int32, height: Int32, stride: Int32,
                               region: QrcodeRegion?) -> NativeDetection {
        lock.synchronized { recordedRegions.append(region) }
        gate.blockFirstDetection()
        return base.detectAndDecodePixels(handle, pixels: pixels, format: format, width: width,
                                          height: height, stride: stride, region: region)
    }

    func releaseResult(_ handle: NativeResultHandle) -> Int32 {
        base.releaseResult(handle)
    }

    func getResultSize(_ handle: NativeResultHandle) -> (status: Int32, size: Int32) {
        base.getResultSize(handle)
    }

    func getResultText(_ handle: NativeResultHandle, index: Int32,
                       buffer: UnsafeMutablePointer<UInt8>?, bufferSize: inout Int32) -> Int32 {
        base.getResultText(handle, index: index, buffer: buffer, bufferSize: &bufferSize)
    }

    func getResultPoints(_ handle: NativeResultHandle, index: Int32,
                         buffer: UnsafeMutablePointer<Float>?, bufferSize: inout Int32) -> Int32 {
        base.getResultPoints(handle, index: index, buffer: buffer, bufferSize: &bufferSize)
    }
}

private final class FrameClock: @unchecked Sendable {
    private let lock = NSLock()
    private var nanos: UInt64

    init(_ nanos: UInt64 = 0) {
        self.nanos = nanos
    }

    func now() -> UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return nanos
    }

    func advance(by delta: UInt64) {
        lock.lock()
        nanos += delta
        lock.unlock()
    }
}

private final class FrameManualMainActorDispatcher: MainActorDispatcher, @unchecked Sendable {
    private let lock = NSLock()
    private var work: [@MainActor @Sendable () -> Void] = []
    let arrived = DispatchSemaphore(value: 0)

    func enqueue(_ work: @escaping @MainActor @Sendable () -> Void) {
        lock.lock()
        self.work.append(work)
        lock.unlock()
        arrived.signal()
    }

    @MainActor func drain() {
        lock.lock()
        let batch = work
        work = []
        lock.unlock()
        for body in batch { body() }
    }
}

// MARK: - Helpers

private func makeFrameProcessor(
    detector: QrcodeDetector,
    options: QrcodeFrameProcessorOptions = QrcodeFrameProcessorOptions(),
    dispatcher: any MainActorDispatcher = FrameManualMainActorDispatcher(),
    clock: FrameClock? = nil,
    sink: FrameResultSink
) throws -> QrcodeFrameProcessor {
    let now: @Sendable () -> UInt64
    if let clock {
        now = { clock.now() }
    } else {
        now = { DispatchTime.now().uptimeNanoseconds }
    }
    return try QrcodeFrameProcessor(
        detector: detector,
        options: options,
        mainActorDispatcher: dispatcher,
        nowNanos: now,
        onResult: { result in sink.record(result) }
    )
}

#if canImport(CoreVideo)
private func makeFrameProcessor(
    detector: QrcodeDetector,
    options: QrcodeFrameProcessorOptions = QrcodeFrameProcessorOptions(),
    accessor: TrackingPixelBufferAccessor,
    dispatcher: any MainActorDispatcher = FrameManualMainActorDispatcher(),
    clock: FrameClock? = nil,
    sink: FrameResultSink
) throws -> QrcodeFrameProcessor {
    let now: @Sendable () -> UInt64
    if let clock {
        now = { clock.now() }
    } else {
        now = { DispatchTime.now().uptimeNanoseconds }
    }
    return try QrcodeFrameProcessor(
        detector: detector,
        options: options,
        accessor: accessor,
        mainActorDispatcher: dispatcher,
        nowNanos: now,
        onResult: { result in sink.record(result) }
    )
}
#endif

private func grayFrame(_ fill: UInt8, width: Int = 32, height: Int = 32) -> Data {
    Data(repeating: fill, count: width * height)
}

@discardableResult
private func awaitFrameSemaphore(
    _ semaphore: DispatchSemaphore,
    timeoutSeconds: Int = 5,
    _ description: String,
    file: StaticString = #filePath,
    line: UInt = #line
) async -> Bool {
    let timedOut = await withCheckedContinuation { continuation in
        DispatchQueue.global(qos: .userInitiated).async {
            continuation.resume(returning: semaphore.wait(timeout: .now() + .seconds(timeoutSeconds)) != .success)
        }
    }
    if timedOut { XCTFail("Timed out waiting for \(description)", file: file, line: line) }
    return !timedOut
}


// MARK: - Tests

final class FrameProcessorTests: XCTestCase {
    func testInvalidMaxFpsIsRejected() throws {
        let detector = try QrcodeDetector(bridge: FakeNativeBridge())
        defer { detector.close() }
        let sink = FrameResultSink()

        let invalid: [Double] = [-1, -0.5, Double.nan, Double.infinity, -Double.infinity]
        for fps in invalid {
            XCTAssertThrowsError(try makeFrameProcessor(
                detector: detector,
                options: QrcodeFrameProcessorOptions(maxFps: fps),
                sink: sink
            )) { error in
                XCTAssertEqual(error as? QrcodeError, .invalidArgument)
            }
        }
        XCTAssertEqual(sink.count, 0)
    }

    func testDropIfBusyDropsWhileBusyWithoutDecoding() throws {
        let gate = FrameDetectionGate()
        let bridge = FakeNativeBridge(rows: [.init(text: "FIRST")], onDetect: { _ in
            gate.blockFirstDetection()
        })
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(detector: detector, sink: sink)
        defer { processor.close() }

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x11), format: .gray, width: 32, height: 32),
            .accepted
        )
        guard gate.waitUntilEntered() else { return XCTFail("first decode did not start") }
        XCTAssertEqual(processor.stats.acceptedFrames, 1)
        XCTAssertEqual(processor.stats.processedFrames, 0)

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x22), format: .gray, width: 32, height: 32),
            .droppedBusy
        )
        XCTAssertEqual(processor.stats.submittedFrames, 2)
        XCTAssertEqual(processor.stats.droppedFrames, 1)
        XCTAssertEqual(bridge.detectPixelsCalls, 1)

        gate.release()
        guard sink.waitForCount(1) else { return XCTFail("first result not delivered") }
        XCTAssertEqual(try sink.all[0].get().map(\.text), ["FIRST"])
        XCTAssertEqual(processor.stats.processedFrames, 1)
        XCTAssertEqual(bridge.detectPixelsCalls, 1)
    }

    func testKeepLatestReplacesPendingAndDecodesOnlyLatest() throws {
        let gate = FrameDetectionGate()
        let bridge = FakeNativeBridge(rows: [.init(text: "OK")], onDetect: { _ in
            gate.blockFirstDetection()
        })
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(backpressureStrategy: .keepLatest),
            sink: sink
        )
        defer { processor.close() }

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x11), format: .gray, width: 32, height: 32),
            .accepted
        )
        guard gate.waitUntilEntered() else { return XCTFail("first decode did not start") }

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x22), format: .gray, width: 32, height: 32),
            .accepted
        )
        let latest = grayFrame(0x33)
        XCTAssertEqual(
            processor.submit(pixels: latest, format: .gray, width: 32, height: 32),
            .accepted
        )
        XCTAssertEqual(processor.stats.acceptedFrames, 3)
        XCTAssertEqual(processor.stats.replacedFrames, 1)
        XCTAssertEqual(processor.stats.droppedFrames, 0)

        gate.release()
        guard sink.waitForCount(2) else { return XCTFail("expected two decodes") }
        XCTAssertEqual(processor.stats.processedFrames, 2)
        XCTAssertEqual(bridge.detectPixelsCalls, 2)
        guard case let .pixels(_, _, _, _, bytes) = bridge.recordedInputs.last else {
            return XCTFail("expected a pixel input")
        }
        XCTAssertEqual(bytes, Array(latest))
    }

    func testMaxFpsThrottlesWithInjectedClock() throws {
        let clock = FrameClock(1_000)
        let bridge = FakeNativeBridge(rows: [.init(text: "OK")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(maxFps: 10),
            clock: clock,
            sink: sink
        )
        defer { processor.close() }

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x11), format: .gray, width: 32, height: 32),
            .accepted
        )
        guard sink.waitForCount(1) else { return XCTFail("first result not delivered") }

        clock.advance(by: 50_000_000)
        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x22), format: .gray, width: 32, height: 32),
            .droppedThrottled
        )
        XCTAssertEqual(bridge.detectPixelsCalls, 1)

        clock.advance(by: 50_000_000)
        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x33), format: .gray, width: 32, height: 32),
            .accepted
        )
        guard sink.waitForCount(2) else { return XCTFail("second result not delivered") }
        XCTAssertEqual(processor.stats.submittedFrames, 3)
        XCTAssertEqual(processor.stats.acceptedFrames, 2)
        XCTAssertEqual(processor.stats.droppedFrames, 1)
        XCTAssertEqual(processor.stats.processedFrames, 2)
        XCTAssertEqual(bridge.detectPixelsCalls, 2)
    }

    func testInvalidPixelLayoutIsRejectedWithoutDecoding() throws {
        let bridge = FakeNativeBridge()
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(detector: detector, sink: sink)
        defer { processor.close() }

        XCTAssertEqual(
            processor.submit(pixels: Data(repeating: 0, count: 100), format: .gray, width: 0, height: 10),
            .rejectedInvalidArgument
        )
        XCTAssertEqual(
            processor.submit(pixels: Data(repeating: 0, count: 100), format: .gray,
                             width: 10, height: 10, stride: 4),
            .rejectedInvalidArgument
        )
        XCTAssertEqual(
            processor.submit(pixels: Data(repeating: 0, count: 10), format: .gray, width: 10, height: 10),
            .rejectedInvalidArgument
        )
        XCTAssertEqual(processor.stats.submittedFrames, 3)
        XCTAssertEqual(processor.stats.acceptedFrames, 0)
        XCTAssertEqual(bridge.detectCalls, 0)
        XCTAssertEqual(sink.count, 0)
    }

    func testDecodeFailureIsDeliveredAndCounted() throws {
        let bridge = FakeNativeBridge(detectStatus: -4)
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(detector: detector, sink: sink)
        defer { processor.close() }

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x11), format: .gray, width: 32, height: 32),
            .accepted
        )
        guard sink.waitForCount(1) else { return XCTFail("failure result not delivered") }
        guard case let .failure(error) = sink.all[0] else { return XCTFail("expected a failure result") }
        XCTAssertEqual(error as? QrcodeError, .decodeFailed)
        XCTAssertEqual(processor.stats.processedFrames, 1)
        XCTAssertEqual(processor.stats.failedFrames, 1)
    }

    func testPaddedGraySubmissionPreservesLayoutAndStats() throws {
        let bridge = FakeNativeBridge(rows: [.init(text: "HELLO")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(detector: detector, sink: sink)
        defer { processor.close() }

        let rendered = TestFixtures.renderPixels(
            matrix: TestFixtures.qrV1Hello,
            format: .gray,
            extraStride: 32,
            omitLastRowPadding: true
        )
        XCTAssertEqual(
            processor.submit(
                pixels: rendered.data,
                format: .gray,
                width: rendered.width,
                height: rendered.height,
                stride: rendered.stride
            ),
            .accepted
        )
        guard sink.waitForCount(1) else { return XCTFail("result not delivered") }

        guard case let .pixels(format, width, height, stride, bytes) = bridge.recordedInputs.last else {
            return XCTFail("expected a pixel input")
        }
        XCTAssertEqual(format, .gray)
        XCTAssertEqual(Int(width), rendered.width)
        XCTAssertEqual(Int(height), rendered.height)
        XCTAssertEqual(Int(stride), rendered.stride)
        XCTAssertEqual(bytes, Array(rendered.data))
        XCTAssertEqual(try sink.all[0].get().map(\.text), ["HELLO"])

        let stats = processor.stats
        XCTAssertEqual(stats.submittedFrames, 1)
        XCTAssertEqual(stats.acceptedFrames, 1)
        XCTAssertEqual(stats.processedFrames, 1)
        XCTAssertEqual(stats.droppedFrames, 0)
        XCTAssertEqual(stats.replacedFrames, 0)
        XCTAssertEqual(stats.failedFrames, 0)
        XCTAssertGreaterThanOrEqual(stats.lastProcessingDuration, 0)
        XCTAssertLessThan(stats.lastProcessingDuration, 5)
    }

    func testCloseDuringInFlightDropsPendingAndSuppressesDelivery() throws {
        let gate = FrameDetectionGate()
        let queue = DispatchQueue(label: "test.frame.close")
        let bridge = FakeNativeBridge(rows: [.init(text: "LATE")], onDetect: { _ in
            gate.blockFirstDetection()
        })
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try QrcodeFrameProcessor(
            detector: detector, options: .init(backpressureStrategy: .keepLatest),
            workerQueue: queue, onResult: { sink.record($0) }
        )

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x11), format: .gray, width: 32, height: 32),
            .accepted
        )
        guard gate.waitUntilEntered() else { return XCTFail("first decode did not start") }
        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x22), format: .gray, width: 32, height: 32),
            .accepted
        )

        processor.close()
        XCTAssertTrue(processor.isClosed)
        XCTAssertFalse(detector.isClosed)
        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x33), format: .gray, width: 32, height: 32),
            .droppedClosed
        )

        gate.release()
        let drained = DispatchSemaphore(value: 0)
        queue.async { drained.signal() }
        XCTAssertEqual(drained.wait(timeout: .now() + 5), .success)
        XCTAssertEqual(processor.stats.processedFrames, 1)
        XCTAssertEqual(processor.stats.droppedFrames, 1)
        XCTAssertEqual(sink.count, 0)
        XCTAssertEqual(bridge.detectPixelsCalls, 1)
        XCTAssertFalse(detector.isClosed)
        processor.close()
        XCTAssertTrue(processor.isClosed)
    }

    func testDeliverOnMainActorOptionRoutesThroughInjectedDispatcher() async throws {
        let bridge = FakeNativeBridge(rows: [.init(text: "MAIN")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let dispatcher = FrameManualMainActorDispatcher()
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(deliverOnMainActor: true),
            dispatcher: dispatcher,
            sink: sink
        )
        defer { processor.close() }

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x11), format: .gray, width: 32, height: 32),
            .accepted
        )
        guard await awaitFrameSemaphore(dispatcher.arrived, "queued main-actor delivery") else { return }
        XCTAssertEqual(sink.count, 0)
        await MainActor.run { dispatcher.drain() }
        XCTAssertEqual(sink.count, 1)
        XCTAssertEqual(try sink.all[0].get().map(\.text), ["MAIN"])
    }

    func testPublicOnMainActorResultDeliversOnMainActor() async throws {
        let bridge = FakeNativeBridge(rows: [.init(text: "MAIN-ACTOR")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try QrcodeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(),
            onMainActorResult: { result in
                MainActor.assertIsolated()
                sink.record(result)
            }
        )
        defer { processor.close() }

        XCTAssertEqual(
            processor.submit(pixels: grayFrame(0x11), format: .gray, width: 32, height: 32),
            .accepted
        )
        guard await awaitFrameSemaphore(sink.arrived, "main-actor result") else { return }
        XCTAssertEqual(sink.count, 1)
        XCTAssertEqual(try sink.all[0].get().map(\.text), ["MAIN-ACTOR"])
    }

    func testRealNativeRawGrayDataDecode() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try QrcodeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(),
            onResult: { result in sink.record(result) }
        )
        defer { processor.close() }

        let packed = TestFixtures.renderPixels(matrix: TestFixtures.qrV1Hello, format: .gray)
        XCTAssertEqual(
            processor.submit(
                pixels: packed.data,
                format: .gray,
                width: packed.width,
                height: packed.height,
                stride: packed.stride
            ),
            .accepted
        )
        guard await awaitFrameSemaphore(sink.arrived, timeoutSeconds: 15, "real native packed decode") else { return }
        let packedResults = try XCTUnwrap(sink.all.first).get()
        XCTAssertEqual(packedResults.map(\.text), ["HELLO"])
        XCTAssertEqual(packedResults.first?.resultPoints.count, 3)

        let padded = TestFixtures.renderPixels(
            matrix: TestFixtures.qrV1Hello,
            format: .gray,
            extraStride: 64,
            omitLastRowPadding: true
        )
        XCTAssertEqual(
            processor.submit(
                pixels: padded.data,
                format: .gray,
                width: padded.width,
                height: padded.height,
                stride: padded.stride
            ),
            .accepted
        )
        guard await awaitFrameSemaphore(sink.arrived, timeoutSeconds: 15, "real native padded decode") else { return }
        XCTAssertEqual(sink.count, 2)
        let paddedResults = try sink.all[1].get()
        XCTAssertEqual(paddedResults.map(\.text), ["HELLO"])
        XCTAssertEqual(processor.stats.processedFrames, 2)
        XCTAssertEqual(processor.stats.failedFrames, 0)
    }

    func testInvalidRegionIsRejectedWithoutDecoding() throws {
        let bridge = FakeNativeBridge(rows: [.init(text: "NONE")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(detector: detector, sink: sink)
        defer { processor.close() }

        let pixels = grayFrame(0x11)
        let invalid = [
            QrcodeRegion(x: -1, y: 0, width: 4, height: 4),
            QrcodeRegion(x: 0, y: -1, width: 4, height: 4),
            QrcodeRegion(x: 0, y: 0, width: 0, height: 4),
            QrcodeRegion(x: 0, y: 0, width: 4, height: 0),
            QrcodeRegion(x: 30, y: 0, width: 4, height: 4),
            QrcodeRegion(x: 0, y: 30, width: 4, height: 4)
        ]
        for region in invalid {
            XCTAssertEqual(
                processor.submit(pixels: pixels, format: .gray, width: 32, height: 32, region: region),
                .rejectedInvalidArgument
            )
        }
        XCTAssertEqual(processor.stats.submittedFrames, UInt64(invalid.count))
        XCTAssertEqual(processor.stats.acceptedFrames, 0)
        XCTAssertEqual(processor.stats.droppedFrames, 0)
        XCTAssertEqual(bridge.detectCalls, 0)
        XCTAssertEqual(sink.count, 0)
    }

    func testKeepLatestReplacesPendingRegionAndDecodesEachFrameWithOwnRegion() throws {
        let gate = FrameDetectionGate()
        let bridge = RoiGateBridge(gate: gate)
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(backpressureStrategy: .keepLatest),
            sink: sink
        )
        defer { processor.close() }
        let canvas = TestFixtures.renderMultiQrCanvas()
        let regionA = QrcodeRegion(x: 80, y: 200, width: 232, height: 232)
        let regionB = QrcodeRegion(x: 0, y: 0, width: canvas.width, height: canvas.height)
        let regionC = QrcodeRegion(x: 650, y: 180, width: 264, height: 264)

        XCTAssertEqual(processor.submit(pixels: canvas.data, format: .gray, width: canvas.width,
                                        height: canvas.height, stride: canvas.stride, region: regionA),
                       .accepted)
        guard gate.waitUntilEntered(timeout: 5) else { return XCTFail("first decode did not start") }
        XCTAssertEqual(bridge.regions, [regionA] as [QrcodeRegion?])

        XCTAssertEqual(processor.submit(pixels: canvas.data, format: .gray, width: canvas.width,
                                        height: canvas.height, stride: canvas.stride, region: regionB),
                       .accepted)
        XCTAssertEqual(processor.submit(pixels: canvas.data, format: .gray, width: canvas.width,
                                        height: canvas.height, stride: canvas.stride, region: regionC),
                       .accepted)
        XCTAssertEqual(processor.stats.replacedFrames, 1)
        gate.release()
        guard sink.waitForCount(2, timeout: 15) else { return XCTFail("expected two decodes") }
        XCTAssertEqual(processor.stats.processedFrames, 2)
        XCTAssertEqual(bridge.regions, [regionA, regionC] as [QrcodeRegion?])

        let first = try sink.all[0].get()
        XCTAssertEqual(first.map(\.text), ["HELLO"])
        let second = try sink.all[1].get()
        XCTAssertEqual(second.map(\.text), ["ZZT-QRCODE-V2-TEST-001"])
        let topLeft = try XCTUnwrap(second.first?.topLeft)
        XCTAssertEqual(topLeft.x, 710, accuracy: 16)
        XCTAssertEqual(topLeft.y, 240, accuracy: 16)
    }
}

// MARK: - Core Video frame tests

#if canImport(CoreVideo)
import CoreVideo

extension FrameProcessorTests {
    func testRealCameraLumaBorrowAndCopy() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try QrcodeFrameProcessor(detector: detector, onResult: { sink.record($0) })
        defer { processor.close() }
        for (index, ownership) in [QrcodePixelBufferOwnership.borrow, .copy].enumerated() {
            let buffer = try ImageTestFixtures.makeNonContiguousNV12PixelBuffer(videoRange: false)
            XCTAssertEqual(processor.submit(pixelBuffer: buffer, ownership: ownership), .accepted)
            guard sink.waitForCount(index + 1) else { return XCTFail("No camera result") }
            XCTAssertEqual(try sink.all[index].get().map(\.text), ["HELLO"])
        }
    }

    func testPixelBufferDropIfBusyNeverLocksDroppedCopyFrame() throws {
        let gate = FrameDetectionGate()
        let bridge = FakeNativeBridge(rows: [.init(text: "FIRST")], onDetect: { _ in
            gate.blockFirstDetection()
        })
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let accessor = TrackingPixelBufferAccessor()
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(
            detector: detector,
            accessor: accessor,
            sink: sink
        )
        defer { processor.close() }

        let first = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: first), .accepted)
        guard gate.waitUntilEntered() else { return XCTFail("first decode did not start") }
        XCTAssertEqual(accessor.lockCount, 1)

        let dropped = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_32BGRA)
        XCTAssertEqual(processor.submit(pixelBuffer: dropped, ownership: .copy), .droppedBusy)
        XCTAssertEqual(accessor.lockCount, 1, "a dropped copy frame must not be locked")
        XCTAssertEqual(processor.stats.droppedFrames, 1)

        gate.release()
        guard sink.waitForCount(1) else { return XCTFail("first result not delivered") }
        XCTAssertEqual(try sink.all[0].get().map(\.text), ["FIRST"])
        XCTAssertEqual(accessor.unlockCount, 1)
        XCTAssertEqual(bridge.detectPixelsCalls, 1)
    }

    func testPixelBufferKeepLatestReleasesReplacedPendingFrame() throws {
        let gate = FrameDetectionGate()
        let bridge = FakeNativeBridge(rows: [.init(text: "OK")], onDetect: { _ in
            gate.blockFirstDetection()
        })
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let accessor = TrackingPixelBufferAccessor()
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(backpressureStrategy: .keepLatest),
            accessor: accessor,
            sink: sink
        )
        defer { processor.close() }

        let first = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: first), .accepted)
        guard gate.waitUntilEntered() else { return XCTFail("first decode did not start") }

        let replacedRelease = DispatchSemaphore(value: 0)
        var replaced: CVPixelBuffer? = try ImageTestFixtures.makeCVPixelBuffer(
            format: kCVPixelFormatType_OneComponent8,
            extraStride: 64,
            onRelease: { replacedRelease.signal() }
        )
        XCTAssertEqual(processor.submit(pixelBuffer: replaced!), .accepted)
        replaced = nil
        XCTAssertEqual(replacedRelease.wait(timeout: .now()), .timedOut)

        let latest = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: latest), .accepted)
        XCTAssertEqual(replacedRelease.wait(timeout: .now() + .seconds(5)), .success)
        XCTAssertEqual(processor.stats.replacedFrames, 1)

        gate.release()
        guard sink.waitForCount(2) else { return XCTFail("expected two decodes") }
        XCTAssertEqual(processor.stats.processedFrames, 2)
        XCTAssertEqual(bridge.detectPixelsCalls, 2)
        XCTAssertEqual(accessor.unlockCount, 2)
        XCTAssertEqual(replacedRelease.wait(timeout: .now()), .timedOut, "replacement must release exactly once")
    }

    func testPixelBufferCloseReleasesPendingFrameAndSuppressesDelivery() throws {
        let gate = FrameDetectionGate()
        let queue = DispatchQueue(label: "test.frame.close")
        let bridge = FakeNativeBridge(rows: [.init(text: "LATE")], onDetect: { _ in
            gate.blockFirstDetection()
        })
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let accessor = TrackingPixelBufferAccessor()
        let sink = FrameResultSink()
        let processor = try QrcodeFrameProcessor(
            detector: detector, options: .init(backpressureStrategy: .keepLatest),
            accessor: accessor, workerQueue: queue, onResult: { sink.record($0) }
        )

        let first = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: first), .accepted)
        guard gate.waitUntilEntered() else { return XCTFail("first decode did not start") }

        let pendingRelease = DispatchSemaphore(value: 0)
        var pending: CVPixelBuffer? = try ImageTestFixtures.makeCVPixelBuffer(
            format: kCVPixelFormatType_OneComponent8,
            extraStride: 64,
            onRelease: { pendingRelease.signal() }
        )
        XCTAssertEqual(processor.submit(pixelBuffer: pending!), .accepted)
        pending = nil
        XCTAssertEqual(pendingRelease.wait(timeout: .now()), .timedOut)

        processor.close()
        XCTAssertTrue(processor.isClosed)
        XCTAssertEqual(pendingRelease.wait(timeout: .now() + .seconds(5)), .success,
                       "close must release the pending frame immediately")
        XCTAssertFalse(detector.isClosed)

        gate.release()
        let drained = DispatchSemaphore(value: 0)
        queue.async { drained.signal() }
        XCTAssertEqual(drained.wait(timeout: .now() + 5), .success)
        XCTAssertEqual(processor.stats.processedFrames, 1)
        XCTAssertEqual(sink.count, 0)
        XCTAssertEqual(bridge.detectPixelsCalls, 1)
        XCTAssertFalse(detector.isClosed)
    }

    func testPixelBufferThrottledFrameIsNeverLocked() throws {
        let clock = FrameClock(10)
        let bridge = FakeNativeBridge(rows: [.init(text: "OK")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let accessor = TrackingPixelBufferAccessor()
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(maxFps: 10),
            accessor: accessor,
            clock: clock,
            sink: sink
        )
        defer { processor.close() }

        let first = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: first), .accepted)
        guard sink.waitForCount(1) else { return XCTFail("first result not delivered") }
        XCTAssertEqual(accessor.lockCount, 1)

        let throttled = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: throttled), .droppedThrottled)
        XCTAssertEqual(accessor.lockCount, 1, "a throttled frame must not be locked")

        clock.advance(by: 100_000_000)
        let later = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: later), .accepted)
        guard sink.waitForCount(2) else { return XCTFail("second result not delivered") }
        XCTAssertEqual(accessor.lockCount, 2)
        XCTAssertEqual(accessor.unlockCount, 2)
    }

    func testPixelBufferBorrowAndCopyRegionParity() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let sink = FrameResultSink()
        let processor = try QrcodeFrameProcessor(detector: detector, onResult: { sink.record($0) })
        defer { processor.close() }
        let region = QrcodeRegion(x: 1, y: 1, width: 229, height: 229)
        for (index, ownership) in [QrcodePixelBufferOwnership.borrow, .copy].enumerated() {
            let buffer = try ImageTestFixtures.makeNV12PixelBuffer(videoRange: true)
            XCTAssertEqual(processor.submit(pixelBuffer: buffer, region: region, ownership: ownership), .accepted)
            guard sink.waitForCount(index + 1) else { return XCTFail("No region result") }
            let results = try sink.all[index].get()
            assertFinderCenters(results)
        }
        XCTAssertEqual(processor.stats.processedFrames, 2)
        XCTAssertEqual(processor.stats.failedFrames, 0)
    }

    func testPixelBufferCopyRegionDroppedBusyDoesNotLock() throws {
        let gate = FrameDetectionGate()
        let bridge = FakeNativeBridge(rows: [.init(text: "FIRST")], onDetect: { _ in
            gate.blockFirstDetection()
        })
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let accessor = TrackingPixelBufferAccessor()
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(detector: detector, accessor: accessor, sink: sink)
        defer { processor.close() }
        let region = QrcodeRegion(x: 1, y: 1, width: 200, height: 200)
        let first = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: first, region: region, ownership: .copy), .accepted)
        guard gate.waitUntilEntered() else { return XCTFail("first decode did not start") }
        XCTAssertEqual(accessor.lockCount, 1)

        let dropped = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_32BGRA)
        XCTAssertEqual(processor.submit(pixelBuffer: dropped, region: region, ownership: .copy), .droppedBusy)
        XCTAssertEqual(accessor.lockCount, 1, "a dropped copy frame must not be locked")
        XCTAssertEqual(processor.stats.droppedFrames, 1)
        gate.release()
        guard sink.waitForCount(1) else { return XCTFail("first result not delivered") }
        XCTAssertEqual(accessor.unlockCount, 1)
    }

    func testPixelBufferCopyRegionThrottledDoesNotLock() throws {
        let clock = FrameClock(10)
        let bridge = FakeNativeBridge(rows: [.init(text: "OK")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let accessor = TrackingPixelBufferAccessor()
        let sink = FrameResultSink()
        let processor = try makeFrameProcessor(
            detector: detector,
            options: QrcodeFrameProcessorOptions(maxFps: 10),
            accessor: accessor,
            clock: clock,
            sink: sink
        )
        defer { processor.close() }
        let region = QrcodeRegion(x: 1, y: 1, width: 200, height: 200)
        let first = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        XCTAssertEqual(processor.submit(pixelBuffer: first, region: region, ownership: .copy), .accepted)
        guard sink.waitForCount(1) else { return XCTFail("first result not delivered") }
        XCTAssertEqual(accessor.lockCount, 1)

        let throttled = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_32BGRA)
        XCTAssertEqual(processor.submit(pixelBuffer: throttled, region: region, ownership: .copy),
                       .droppedThrottled)
        XCTAssertEqual(accessor.lockCount, 1, "a throttled copy frame must not be locked")
        XCTAssertEqual(processor.stats.droppedFrames, 1)
        XCTAssertEqual(accessor.unlockCount, 1)
    }
}
#endif
