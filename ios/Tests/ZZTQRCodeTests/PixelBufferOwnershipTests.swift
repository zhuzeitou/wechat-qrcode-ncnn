#if canImport(CoreVideo)
import CoreVideo
import XCTest
@testable import ZZTQRCode

private final class FrameRelease: @unchecked Sendable {
    private let lock = NSLock()
    private var releases = 0
    let signal = DispatchSemaphore(value: 0)
    var count: Int { lock.synchronized { releases } }

    func record() {
        lock.synchronized { releases += 1 }
        signal.signal()
    }
}

private func eraseFrame(_ frame: CVPixelBuffer) {
    guard CVPixelBufferLockBaseAddress(frame, []) == kCVReturnSuccess else { return XCTFail("Write lock failed") }
    defer { CVPixelBufferUnlockBaseAddress(frame, []) }
    if CVPixelBufferIsPlanar(frame) {
        for plane in 0..<CVPixelBufferGetPlaneCount(frame) {
            let bytes = CVPixelBufferGetBytesPerRowOfPlane(frame, plane) * CVPixelBufferGetHeightOfPlane(frame, plane)
            memset(CVPixelBufferGetBaseAddressOfPlane(frame, plane)!, 0, bytes)
        }
    } else {
        memset(CVPixelBufferGetBaseAddress(frame)!, 0, CVPixelBufferGetBytesPerRow(frame) * CVPixelBufferGetHeight(frame))
    }
}

final class PixelBufferOwnershipTests: XCTestCase {
    func testAllFormatsBorrowCopyAndSnapshot() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let frames = try [
            ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_32BGRA, extraStride: 64),
            ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8, extraStride: 64),
            ImageTestFixtures.makeNonContiguousNV12PixelBuffer(videoRange: false),
            ImageTestFixtures.makeNV12PixelBuffer(videoRange: true)
        ]
        for frame in frames {
            assertFinderCenters(try await detector.detect(pixelBuffer: frame))
            assertFinderCenters(try await detector.detect(pixelBuffer: frame, ownership: .copy))
            let snapshot = try QrcodePixelSnapshot(copying: frame)
            eraseFrame(frame)
            let bgra = CVPixelBufferGetPixelFormatType(frame) == kCVPixelFormatType_32BGRA
            XCTAssertEqual(snapshot.format, bgra ? .bgra : .gray)
            XCTAssertEqual(snapshot.width, 232)
            XCTAssertEqual(snapshot.height, 232)
            XCTAssertEqual(snapshot.bytesPerRow, snapshot.width * (bgra ? 4 : 1))
            XCTAssertEqual(snapshot.data.count, snapshot.bytesPerRow * snapshot.height)
            assertFinderCenters(try detector.detectSync(snapshot: snapshot))
            assertFinderCenters(try await detector.detect(snapshot: snapshot))
        }
    }

    func testSnapshotCopyingRegionStoresDimensionsOriginAndSurvivesMutation() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let frame = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_32BGRA, extraStride: 64)
        let region = QrcodeRegion(x: 1, y: 1, width: 229, height: 229)
        let snapshot = try QrcodePixelSnapshot(copying: frame, region: region)
        XCTAssertEqual(snapshot.format, .bgra)
        XCTAssertEqual(snapshot.width, region.width)
        XCTAssertEqual(snapshot.height, region.height)
        XCTAssertEqual(snapshot.bytesPerRow, region.width * 4)
        XCTAssertEqual(snapshot.data.count, region.width * region.height * 4)
        XCTAssertEqual(snapshot.originX, region.x)
        XCTAssertEqual(snapshot.originY, region.y)
        assertFinderCenters(try detector.detectSync(snapshot: snapshot))

        eraseFrame(frame)
        assertFinderCenters(try detector.detectSync(snapshot: snapshot))
        assertFinderCenters(try await detector.detect(snapshot: snapshot))
    }

    func testPixelBufferRoiBorrowCopyAndSnapshotParity() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let frame = try ImageTestFixtures.makeNV12PixelBuffer(videoRange: true)
        let region = QrcodeRegion(x: 1, y: 1, width: 229, height: 229)
        let syncBorrow = try detector.detectSync(pixelBuffer: frame, region: region)
        let borrow = try await detector.detect(pixelBuffer: frame, region: region, ownership: .borrow)
        let copy = try await detector.detect(pixelBuffer: frame, region: region, ownership: .copy)
        let snapshot = try QrcodePixelSnapshot(copying: frame, region: region)
        let syncSnapshot = try detector.detectSync(snapshot: snapshot)
        let asyncSnapshot = try await detector.detect(snapshot: snapshot)
        for results in [syncBorrow, borrow, copy, syncSnapshot, asyncSnapshot] {
            assertFinderCenters(results)
        }
        assertRoiPointsMatch(syncBorrow, borrow, context: "sync borrow vs async borrow")
        assertRoiPointsMatch(syncBorrow, copy, context: "borrow vs copy")
        assertRoiPointsMatch(syncBorrow, syncSnapshot, context: "borrow vs sync snapshot")
        assertRoiPointsMatch(syncBorrow, asyncSnapshot, context: "borrow vs async snapshot")
    }

    private func assertRoiPointsMatch(_ actual: [QrcodeResult], _ expected: [QrcodeResult],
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

    func testCopyCompletesBeforeEnqueueAndStripsPadding() async throws {
        let entered = DispatchSemaphore(value: 0), resume = DispatchSemaphore(value: 0)
        let access = TrackingPixelBufferAccessor { eraseFrame($0) }
        let bridge = FakeNativeBridge { input in
            if case .data = input {
                entered.signal()
                XCTAssertEqual(resume.wait(timeout: .now() + 5), .success)
            } else {
                XCTAssertEqual(access.unlockCount, 1)
            }
        }
        let detector = try QrcodeDetector(bridge: bridge)
        defer { resume.signal(); detector.close() }
        let first = Task { try await detector.detect(data: Data([1])) }
        guard await awaitGate(entered, "busy detector") else { return }
        let copy = Task {
            let frame = try ImageTestFixtures.makeNonContiguousNV12PixelBuffer(videoRange: false, cbCrFill: 0)
            return try await detector.detect(pixelBuffer: frame, ownership: .copy, accessor: access)
        }
        guard await awaitGate(access.unlocked, "copy and mutation while first request runs") else { return }
        XCTAssertEqual(bridge.detectPixelsCalls, 0)
        resume.signal()
        _ = try await first.value
        _ = try await copy.value
        let expected = TestFixtures.renderPixels(matrix: TestFixtures.qrV1Hello, format: .gray)
        XCTAssertEqual(bridge.recordedInputs.last, .pixels(format: .gray, width: 232, height: 232,
                                                           stride: 0, bytes: Array(expected.data)))
    }

    func testBorrowCancellationReleasesQueuedFrameWithoutDrainingQueue() async throws {
        let setup = makeBlockedBridge(text: "ACTIVE")
        let queue = try ObservedQueue(setup.bridge)
        let detector = queue.detector
        defer { setup.allowExit.signal(); detector.close() }
        let first = Task { try await detector.detect(data: Data([1])) }
        guard await awaitGate(setup.entered, "active detection") else { return }
        let access = TrackingPixelBufferAccessor()
        let release = FrameRelease()
        let queued = Task {
            let frame = try ImageTestFixtures.makeCVPixelBuffer(format: kCVPixelFormatType_OneComponent8,
                                                                extraStride: 64) { release.record() }
            return try await detector.detect(pixelBuffer: frame, accessor: access)
        }
        guard await queue.waitForSecondRequest() else { return }
        XCTAssertEqual(release.count, 0)
        queued.cancel()
        await expectAsyncError("queued cancellation") { try await queued.value }
        guard await awaitGate(release.signal, timeoutSeconds: 2, "queued frame released") else { return }
        XCTAssertEqual(release.count, 1)
        XCTAssertEqual(access.lockCount, 0)
        XCTAssertEqual(setup.bridge.activeDetectionCount, 1)
        setup.allowExit.signal()
        _ = try await first.value
        XCTAssertEqual(setup.bridge.detectPixelsCalls, 0)
    }

    func testCloseRejectsQueuedBorrowWithoutLocking() async throws {
        let setup = makeBlockedBridge(text: "ACTIVE")
        let queue = try ObservedQueue(setup.bridge)
        let detector = queue.detector
        defer { setup.allowExit.signal(); detector.close() }
        let first = Task { try await detector.detect(data: Data([1])) }
        guard await awaitGate(setup.entered, "active detection") else { return }
        let access = TrackingPixelBufferAccessor()
        let queued = Task {
            let frame = try ImageTestFixtures.makeNV12PixelBuffer(videoRange: true)
            return try await detector.detect(pixelBuffer: frame, accessor: access)
        }
        guard await queue.waitForSecondRequest() else { return }
        detector.close()
        setup.allowExit.signal()
        let results = try await first.value
        XCTAssertEqual(results.map(\.text), ["ACTIVE"])
        await expectAsyncError(expected: .invalidHandle, "closed borrow") { try await queued.value }
        XCTAssertEqual(access.lockCount, 0)
        XCTAssertEqual(setup.bridge.releaseDetectorCalls, 1)
    }

    func testBorrowLifetimeThroughNativeReadAndCancellation() async throws {
        for cancel in [false, true] {
            let setup = makeBlockedBridge(text: "FRAME")
            let detector = try QrcodeDetector(bridge: setup.bridge)
            defer { setup.allowExit.signal(); detector.close() }
            let release = FrameRelease()
            let access = TrackingPixelBufferAccessor { _ in
                XCTAssertEqual(setup.bridge.getResultSizeCalls, 0)
                XCTAssertEqual(release.count, 0)
            }
            let task = Task {
                let buffer = try ImageTestFixtures.makeNonContiguousNV12PixelBuffer(videoRange: true) { release.record() }
                return try await detector.detect(pixelBuffer: buffer, ownership: .borrow, accessor: access)
            }
            guard await awaitGate(setup.entered, "native read") else { return }
            if cancel { task.cancel(); detector.close() }
            XCTAssertEqual(access.lockCount, 1)
            XCTAssertEqual(access.unlockCount, 0)
            XCTAssertEqual(release.count, 0)
            XCTAssertEqual(setup.bridge.releaseDetectorCalls, 0)
            setup.allowExit.signal()
            if cancel {
                await expectAsyncError("active borrow") { try await task.value }
                XCTAssertEqual(setup.bridge.getResultSizeCalls, 0)
                XCTAssertEqual(setup.bridge.releaseDetectorCalls, 1)
            } else {
                let result = try await task.value
                XCTAssertEqual(result.map(\.text), ["FRAME"])
            }
            guard await awaitGate(release.signal, "borrow returned to pool") else { return }
            XCTAssertEqual(access.unlockCount, 1)
            XCTAssertEqual(release.count, 1)
            XCTAssertEqual(setup.bridge.releaseResultCalls, 1)
            XCTAssertEqual(setup.bridge.invalidResultReleases, 0)
        }
    }
}
#endif
