#if canImport(CoreVideo)
import CoreVideo
import XCTest
@testable import ZZTQRCode

final class TrackingPixelBufferAccessor: PixelBufferAccessor, @unchecked Sendable {
    enum Fault { case none, lock, address, truncated, wrongPlanarity, missingPlane }
    private let fault: Fault
    private let mutex = NSLock()
    private var locks = 0
    private var unlocks = 0
    private let onUnlock: @Sendable (CVPixelBuffer) -> Void
    let validated = DispatchSemaphore(value: 0)
    let unlocked = DispatchSemaphore(value: 0)
    var lockCount: Int { mutex.synchronized { locks } }
    var unlockCount: Int { mutex.synchronized { unlocks } }

    init(_ fault: Fault = .none, onUnlock: @escaping @Sendable (CVPixelBuffer) -> Void = { _ in }) {
        self.fault = fault
        self.onUnlock = onUnlock
    }

    func isPlanar(_ buffer: CVPixelBuffer) -> Bool { CVPixelBufferIsPlanar(buffer) != (fault == .wrongPlanarity) }
    func planeCount(_ buffer: CVPixelBuffer) -> Int { fault == .missingPlane ? 0 : CVPixelBufferGetPlaneCount(buffer) }
    func dataSize(_ buffer: CVPixelBuffer) -> Int {
        defer { validated.signal() }
        return fault == .truncated ? 1 : CVPixelBufferGetDataSize(buffer)
    }
    func lock(_ buffer: CVPixelBuffer, _ flags: CVPixelBufferLockFlags) -> CVReturn {
        XCTAssertEqual(flags, .readOnly)
        mutex.synchronized { locks += 1 }
        return fault == .lock ? kCVReturnInvalidArgument : CVPixelBufferLockBaseAddress(buffer, flags)
    }
    func unlock(_ buffer: CVPixelBuffer, _ flags: CVPixelBufferLockFlags) {
        XCTAssertEqual(flags, .readOnly)
        XCTAssertEqual(CVPixelBufferUnlockBaseAddress(buffer, flags), kCVReturnSuccess)
        mutex.synchronized { unlocks += 1 }
        onUnlock(buffer)
        unlocked.signal()
    }
    func address(_ buffer: CVPixelBuffer, plane: Int?) -> UnsafeMutableRawPointer? {
        XCTAssertEqual(plane, CVPixelBufferIsPlanar(buffer) ? 0 : nil)
        if fault == .address { return nil }
        return DefaultPixelBufferAccessor.shared.address(buffer, plane: plane)
    }
}

final class PixelBufferTests: XCTestCase {
    func testRegionValidationBeforeLockAndOddRoiFullImagePoints() async throws {
        let bridge = FakeNativeBridge()
        let probe = try QrcodeDetector(bridge: bridge)
        defer { probe.close() }
        let frame = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        let invalid = [
            QrcodeRegion(x: -1, y: 0, width: 10, height: 10),
            QrcodeRegion(x: 0, y: -1, width: 10, height: 10),
            QrcodeRegion(x: 0, y: 0, width: 0, height: 10),
            QrcodeRegion(x: 0, y: 0, width: 10, height: 0),
            QrcodeRegion(x: 220, y: 0, width: 20, height: 10),
            QrcodeRegion(x: 0, y: 220, width: 10, height: 20)
        ]
        for region in invalid {
            let access = TrackingPixelBufferAccessor()
            XCTAssertThrowsError(try probe.detectSync(pixelBuffer: frame, region: region, accessor: access)) {
                XCTAssertEqual($0 as? QrcodeError, .invalidArgument)
            }
            await expectAsyncError(expected: .invalidArgument, "invalid borrow region") {
                _ = try await probe.detect(pixelBuffer: frame, region: region, ownership: .borrow, accessor: access)
            }
            await expectAsyncError(expected: .invalidArgument, "invalid copy region") {
                _ = try await probe.detect(pixelBuffer: frame, region: region, ownership: .copy, accessor: access)
            }
            XCTAssertEqual(access.lockCount, 0)
            XCTAssertEqual(access.unlockCount, 0)
        }
        XCTAssertEqual(bridge.detectCalls, 0)

        let detector = try QrcodeDetector()
        defer { detector.close() }
        let region = QrcodeRegion(x: 1, y: 1, width: 229, height: 229)
        let frames = [
            try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_32BGRA),
            try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8),
            try ImageTestFixtures.makeNV12PixelBuffer(videoRange: true),
            try ImageTestFixtures.makeNonContiguousNV12PixelBuffer(videoRange: false)
        ]
        for input in frames {
            let full = try detector.detectSync(pixelBuffer: input)
            assertFinderCenters(full)
            let sync = try detector.detectSync(pixelBuffer: input, region: region)
            assertFinderCenters(sync)
            assertRegionPointsMatch(sync, full, context: "sync pixel buffer ROI")
            let borrowed = try await detector.detect(pixelBuffer: input, region: region, ownership: .borrow)
            assertFinderCenters(borrowed)
            assertRegionPointsMatch(borrowed, full, context: "borrow pixel buffer ROI")
            let copied = try await detector.detect(pixelBuffer: input, region: region, ownership: .copy)
            assertFinderCenters(copied)
            assertRegionPointsMatch(copied, full, context: "copy pixel buffer ROI")
        }
    }

    private func assertRegionPointsMatch(_ actual: [QrcodeResult], _ expected: [QrcodeResult],
                                         tolerance: CGFloat = 10, context: String,
                                         file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(actual.count, expected.count, context, file: file, line: line)
        for (a, e) in zip(actual, expected) {
            XCTAssertEqual(a.text, e.text, context, file: file, line: line)
            XCTAssertEqual(a.resultPoints.count, e.resultPoints.count, context, file: file, line: line)
            for (index, points) in zip(a.resultPoints, e.resultPoints).enumerated() {
                XCTAssertEqual(points.0.x, points.1.x, accuracy: tolerance,
                               "\(context) x[\(index)]", file: file, line: line)
                XCTAssertEqual(points.0.y, points.1.y, accuracy: tolerance,
                               "\(context) y[\(index)]", file: file, line: line)
            }
        }
    }

    func testPackedAndPaddedRows() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        for format in [kCVPixelFormatType_32BGRA, kCVPixelFormatType_OneComponent8] {
            let v1 = try ImageTestFixtures.makeCVPixelBuffer(format: format)
            assertFinderCenters(try detector.detectSync(pixelBuffer: v1))
            let v2 = try ImageTestFixtures.makeCVPixelBuffer(matrix: TestFixtures.qrV2Test, format: format, extraStride: 64)
            assertFinderCenters(try detector.detectSync(pixelBuffer: v2), version2: true)
            let bridge = FakeNativeBridge()
            let probe = try QrcodeDetector(bridge: bridge)
            defer { probe.close() }
            _ = try probe.detectSync(pixelBuffer: v2)
            guard case let .pixels(actual, _, _, stride, _) = bridge.recordedInputs.first else {
                return XCTFail("Expected pixel input")
            }
            XCTAssertEqual(actual, format == kCVPixelFormatType_32BGRA ? .bgra : .gray)
            XCTAssertEqual(Int(stride), CVPixelBufferGetBytesPerRow(v2))
        }
    }

    func testLumaRangeIlluminationAndChromaIndependence() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        for video in [false, true] {
            let v2 = try ImageTestFixtures.makeNV12PixelBuffer(matrix: TestFixtures.qrV2Test, videoRange: video)
            assertFinderCenters(try detector.detectSync(pixelBuffer: v2), version2: true)
            var reference: [QrcodeResult]?
            for fill: UInt8? in [0, 128, 255, nil] {
                let frame = try ImageTestFixtures.makeNV12PixelBuffer(videoRange: video, cbCrFill: fill)
                let results = try detector.detectSync(pixelBuffer: frame)
                assertFinderCenters(results)
                if let reference { XCTAssertEqual(results, reference) } else { reference = results }
            }
        }
        let gradient = try ImageTestFixtures.makeNV12PixelBuffer(videoRange: true, darkLuma: 48,
                                                                 lightLuma: 196, gradientDelta: 20)
        assertFinderCenters(try detector.detectSync(pixelBuffer: gradient))
    }

    func testSeparatePlanesWithPaddedLuma() throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let buffer = try ImageTestFixtures.makeNonContiguousNV12PixelBuffer(videoRange: true)
        XCTAssertEqual(CVPixelBufferGetDataSize(buffer), 0)
        assertFinderCenters(try detector.detectSync(pixelBuffer: buffer))
        let bridge = FakeNativeBridge()
        let probe = try QrcodeDetector(bridge: bridge)
        defer { probe.close() }
        _ = try probe.detectSync(pixelBuffer: buffer)
        guard case let .pixels(format, width, height, stride, bytes) = bridge.recordedInputs.first else {
            return XCTFail("Expected Y pixels")
        }
        XCTAssertEqual(format, .gray)
        XCTAssertEqual(width, 232)
        XCTAssertEqual(height, 232)
        XCTAssertEqual(stride, width + 64)
        XCTAssertEqual(bytes[0], 235)
        XCTAssertEqual(bytes[32 * Int(stride) + 32], 16)
    }

    func testMalformedLumaPlane() throws {
        let bridge = FakeNativeBridge()
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let frame = try ImageTestFixtures.makeNV12PixelBuffer(videoRange: false)
        for fault in [TrackingPixelBufferAccessor.Fault.wrongPlanarity, .missingPlane, .address] {
            let access = TrackingPixelBufferAccessor(fault)
            XCTAssertThrowsError(try detector.detectSync(pixelBuffer: frame, accessor: access)) {
                XCTAssertEqual($0 as? QrcodeError, .invalidArgument)
            }
            XCTAssertEqual(access.lockCount, fault == .address ? 1 : 0)
            XCTAssertEqual(access.unlockCount, access.lockCount)
        }
        XCTAssertEqual(bridge.detectCalls, 0)
    }

    func testFailedReadsAndLockPairing() throws {
        let bridge = FakeNativeBridge(detectStatus: -4)
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }
        let buffer = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
        let bad = try ImageTestFixtures.makeUnsupportedCVPixelBuffer()
        let cases: [(CVPixelBuffer, TrackingPixelBufferAccessor.Fault, QrcodeError, Int, Int)] = [
            (bad, .none, .invalidArgument, 0, 0), (buffer, .truncated, .invalidArgument, 0, 0),
            (buffer, .wrongPlanarity, .invalidArgument, 0, 0), (buffer, .lock, .internalError, 1, 0),
            (buffer, .address, .invalidArgument, 1, 1), (buffer, .none, .decodeFailed, 1, 1)
        ]
        for (input, fault, error, locks, unlocks) in cases {
            let access = TrackingPixelBufferAccessor(fault)
            XCTAssertThrowsError(try detector.detectSync(pixelBuffer: input, accessor: access)) {
                XCTAssertEqual($0 as? QrcodeError, error)
            }
            XCTAssertEqual(access.lockCount, locks)
            XCTAssertEqual(access.unlockCount, unlocks)
        }
        XCTAssertEqual(bridge.detectCalls, 1)
    }

    func testCloseDuringReadDoesNotLockWaitingInput() async throws {
        let setup = makeBlockedBridge(text: "ACTIVE")
        let detector = try QrcodeDetector(bridge: setup.bridge)
        defer { setup.allowExit.signal(); detector.close() }
        let active = TrackingPixelBufferAccessor { _ in XCTAssertEqual(setup.bridge.getResultSizeCalls, 0) }
        let waiting = TrackingPixelBufferAccessor()
        let first = Task.detached {
            let input = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_32BGRA)
            return try detector.detectSync(pixelBuffer: input, accessor: active)
        }
        guard await awaitGate(setup.entered, "active read") else { return }
        let second = Task.detached {
            let input = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8)
            return try detector.detectSync(pixelBuffer: input, accessor: waiting)
        }
        guard await awaitGate(waiting.validated, "validated input") else { return }
        detector.close()
        XCTAssertEqual(active.unlockCount, 0)
        XCTAssertEqual(waiting.lockCount, 0)
        XCTAssertEqual(setup.bridge.releaseDetectorCalls, 0)
        setup.allowExit.signal()
        let result = try await first.value
        XCTAssertEqual(result.map(\.text), ["ACTIVE"])
        await expectAsyncError(expected: .invalidHandle, "closed while waiting") { try await second.value }
        XCTAssertEqual(active.unlockCount, 1)
        XCTAssertEqual(waiting.lockCount, 0)
        XCTAssertEqual(setup.bridge.releaseDetectorCalls, 1)
    }

    func testIndependentDetectorsCanReadConcurrently() async throws {
        let setup = makeBlockedBridge(text: "OK")
        defer { setup.allowExit.signal(); setup.allowExit.signal() }
        let tasks = [kCVPixelFormatType_32BGRA, kCVPixelFormatType_OneComponent8].map { format in
            Task.detached {
                let detector = try QrcodeDetector(bridge: setup.bridge)
                defer { detector.close() }
                let buffer = try ImageTestFixtures.makeCVPixelBuffer(format: format)
                return try detector.detectSync(pixelBuffer: buffer)
            }
        }
        for _ in tasks { guard await awaitGate(setup.entered, "parallel reads") else { return } }
        XCTAssertEqual(setup.bridge.activeDetectionCount, 2)
        setup.allowExit.signal(); setup.allowExit.signal()
        for task in tasks {
            let results = try await task.value
            XCTAssertEqual(results.map(\.text), ["OK"])
        }
    }
}
#endif
