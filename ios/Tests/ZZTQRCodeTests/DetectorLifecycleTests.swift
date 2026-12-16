import Dispatch
import Foundation
@testable import ZZTQRCode
import XCTest

private final class WeakBox<Object: AnyObject>: @unchecked Sendable {
    private let lock = NSLock()
    private weak var object: Object?

    var value: Object? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return object
        }
        set {
            lock.lock()
            defer { lock.unlock() }
            object = newValue
        }
    }
}

private final class LockedBox<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Value

    init(_ value: Value) {
        self.value = value
    }

    func withValue<T>(_ body: (inout Value) throws -> T) rethrows -> T {
        lock.lock()
        defer { lock.unlock() }
        return try body(&value)
    }
}

final class DetectorLifecycleTests: XCTestCase {
    func testInitFailuresAndStrayHandleCleanup() {
        let cases: [(
            name: String,
            createStatus: Int32,
            nilDetector: Bool?,
            expectedError: QrcodeError,
            expectedReleases: Int
        )] = [
            ("outOfMemoryNilHandle", -6, nil, .outOfMemory, 0),
            ("internalErrorNilHandle", -7, nil, .internalError, 0),
            ("zeroStatusNilHandle", 0, true, .internalError, 0),
            ("outOfMemoryStrayHandleReleased", -6, false, .outOfMemory, 1),
            ("invalidArgumentStrayHandleReleased", -5, false, .invalidArgument, 1),
        ]

        for entry in cases {
            let bridge = FakeNativeBridge(createStatus: entry.createStatus, nilDetector: entry.nilDetector)
            XCTAssertThrowsError(try QrcodeDetector(bridge: bridge), entry.name) { error in
                XCTAssertEqual(error as? QrcodeError, entry.expectedError, entry.name)
            }
            XCTAssertEqual(bridge.createDetectorCalls, 1, entry.name)
            XCTAssertEqual(bridge.releaseDetectorCalls, entry.expectedReleases, entry.name)
            XCTAssertEqual(bridge.activeDetectorCount, 0, entry.name)
            XCTAssertEqual(bridge.invalidDetectorReleases, 0, entry.name)
        }
    }

    func testCloseIsIdempotentAndPostCloseDetectThrowsInvalidHandle() throws {
        let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "OK")])
        let detector = try QrcodeDetector(bridge: bridge)

        XCTAssertFalse(detector.isClosed)
        XCTAssertEqual(bridge.activeDetectorCount, 1)

        detector.close()
        XCTAssertTrue(detector.isClosed)
        XCTAssertEqual(bridge.releaseDetectorCalls, 1)
        XCTAssertEqual(bridge.activeDetectorCount, 0)
        XCTAssertEqual(bridge.invalidDetectorReleases, 0)

        detector.close()
        detector.close()
        XCTAssertTrue(detector.isClosed)
        XCTAssertEqual(bridge.releaseDetectorCalls, 1)
        XCTAssertEqual(bridge.invalidDetectorReleases, 0)

        let samplePixels = Data(repeating: 0x7F, count: 4)
        let validURL = URL(fileURLWithPath: "/tmp/zzt-closed-test.png")

        assertThrowsQrcodeError(.invalidHandle, "postCloseData") {
            _ = try detector.detectSync(data: Data([1, 2, 3]))
        }
        assertThrowsQrcodeError(.invalidHandle, "postCloseEmptyDataChecksClosedFirst") {
            _ = try detector.detectSync(data: Data())
        }
        assertThrowsQrcodeError(.invalidHandle, "postCloseFileURL") {
            _ = try detector.detectSync(fileURL: validURL)
        }
        assertThrowsQrcodeError(.invalidHandle, "postClosePixelsData") {
            _ = try detector.detectSync(pixels: samplePixels, format: .rgba, width: 1, height: 1)
        }
        assertThrowsQrcodeError(.invalidHandle, "postClosePixelsBuffer") {
            _ = try samplePixels.withUnsafeBytes { raw in
                try detector.detectSync(pixels: raw, format: .rgba, width: 1, height: 1)
            }
        }

        XCTAssertEqual(bridge.detectCalls, 0)
        XCTAssertEqual(bridge.invalidDetectorUses, 0)
    }

    func testDeinitReleasesUnclosedHandleOnceAndSkipsClosedHandle() throws {
        let unclosedBridge = FakeNativeBridge()
        try createAndDropDetector(bridge: unclosedBridge, closeFirst: false)
        XCTAssertEqual(unclosedBridge.createDetectorCalls, 1)
        XCTAssertEqual(unclosedBridge.releaseDetectorCalls, 1)
        XCTAssertEqual(unclosedBridge.activeDetectorCount, 0)
        XCTAssertEqual(unclosedBridge.invalidDetectorReleases, 0)

        let closedBridge = FakeNativeBridge()
        try createAndDropDetector(bridge: closedBridge, closeFirst: true)
        XCTAssertEqual(closedBridge.createDetectorCalls, 1)
        XCTAssertEqual(closedBridge.releaseDetectorCalls, 1)
        XCTAssertEqual(closedBridge.activeDetectorCount, 0)
        XCTAssertEqual(closedBridge.invalidDetectorReleases, 0)
    }

    func testNonBlockingCloseDuringInFlightDetection() throws {
        let enteredNative = DispatchSemaphore(value: 0)
        let allowNativeExit = DispatchSemaphore(value: 0)

        let bridge = FakeNativeBridge(
            rows: [FakeNativeBridge.Row(text: "HELLO")],
            onDetect: { _ in
                enteredNative.signal()
                XCTAssertEqual(allowNativeExit.wait(timeout: .now() + .seconds(5)), .success,
                               "In-flight detection was not released by the test")
            }
        )
        let detector = try QrcodeDetector(bridge: bridge)
        let workerResult = LockedBox<Result<[QrcodeResult], Error>?>(nil)
        let group = DispatchGroup()

        workers.async(group: group, qos: .default, flags: .enforceQoS) {
            let outcome = Result { try detector.detectSync(data: Data([1, 2, 3])) }
            workerResult.withValue { $0 = outcome }
        }

        defer {
            allowNativeExit.signal()
            _ = group.wait(timeout: .now() + .seconds(5))
        }

        guard waitSemaphore(enteredNative, "worker entering native detection") else {
            return
        }

        XCTAssertEqual(bridge.activeDetectionCount, 1)
        XCTAssertEqual(bridge.releaseDetectorCalls, 0)

        detector.close()
        XCTAssertTrue(detector.isClosed)
        XCTAssertEqual(bridge.releaseDetectorCalls, 0)
        XCTAssertEqual(bridge.prematureDetectorReleases, 0)

        assertThrowsQrcodeError(.invalidHandle, "concurrentDetectWhileClosing") {
            _ = try detector.detectSync(data: Data([4, 5, 6]))
        }
        assertThrowsQrcodeError(.invalidHandle, "concurrentFileWhileClosing") {
            _ = try detector.detectSync(fileURL: URL(fileURLWithPath: "/tmp/closing.png"))
        }
        assertThrowsQrcodeError(.invalidHandle, "concurrentPixelsWhileClosing") {
            _ = try detector.detectSync(pixels: Data([0]), format: .gray, width: 1, height: 1)
        }
        XCTAssertEqual(bridge.detectCalls, 1)

        allowNativeExit.signal()
        guard waitGroup(group, "in-flight detection finishing") else {
            return
        }

        let captured = workerResult.withValue { $0 }
        let results = try XCTUnwrap(captured).get()
        XCTAssertEqual(results.map(\.text), ["HELLO"])
        XCTAssertEqual(bridge.releaseDetectorCalls, 1)
        XCTAssertEqual(bridge.activeDetectorCount, 0)
        XCTAssertEqual(bridge.prematureDetectorReleases, 0)
        XCTAssertEqual(bridge.invalidDetectorReleases, 0)
        XCTAssertEqual(bridge.invalidDetectorUses, 0)
    }

    func testReentrantCloseInsideNativeCallbackReleasesAfterOuterReturns() throws {
        let detectorHolder = WeakBox<QrcodeDetector>()
        let bridgeHolder = WeakBox<FakeNativeBridge>()
        let observed = LockedBox<(isClosed: Bool, releaseCalls: Int, activeDetectors: Int)?>(nil)

        let bridge = FakeNativeBridge(
            rows: [FakeNativeBridge.Row(text: "REENTRANT-CLOSE")],
            onDetect: { _ in
                detectorHolder.value?.close()
                let isClosed = detectorHolder.value?.isClosed ?? false
                let releaseCalls = bridgeHolder.value?.releaseDetectorCalls ?? -1
                let activeDetectors = bridgeHolder.value?.activeDetectorCount ?? -1
                observed.withValue { $0 = (isClosed, releaseCalls, activeDetectors) }
            }
        )
        bridgeHolder.value = bridge

        do {
            let detector = try QrcodeDetector(bridge: bridge)
            detectorHolder.value = detector

            let results = try detector.detectSync(data: Data([9, 8, 7]))
            XCTAssertEqual(results.map(\.text), ["REENTRANT-CLOSE"])

            let snapshot = try XCTUnwrap(observed.withValue { $0 })
            XCTAssertTrue(snapshot.isClosed)
            XCTAssertEqual(snapshot.releaseCalls, 0)
            XCTAssertEqual(snapshot.activeDetectors, 1)

            XCTAssertTrue(detector.isClosed)
            XCTAssertEqual(bridge.releaseDetectorCalls, 1)
            XCTAssertEqual(bridge.activeDetectorCount, 0)
            XCTAssertEqual(bridge.prematureDetectorReleases, 0)
            XCTAssertEqual(bridge.invalidDetectorReleases, 0)
        }

        XCTAssertNil(detectorHolder.value)
        XCTAssertEqual(bridge.releaseDetectorCalls, 1)
        XCTAssertEqual(bridge.invalidDetectorReleases, 0)
    }

    func testSameThreadReentrantDetectSyncInsideNativeCallback() throws {
        let detectorHolder = WeakBox<QrcodeDetector>()
        let depthBox = LockedBox(0)
        let nestedOutcome = LockedBox<Result<[QrcodeResult], Error>?>(nil)

        let bridge = FakeNativeBridge(
            rows: [FakeNativeBridge.Row(text: "REENTRANT-DETECT")],
            onDetect: { _ in
                let currentDepth = depthBox.withValue { value -> Int in
                    value += 1
                    return value
                }
                if currentDepth == 1, let detector = detectorHolder.value {
                    let result = Result { try detector.detectSync(data: Data([0x02])) }
                    nestedOutcome.withValue { $0 = result }
                }
            }
        )

        let detector = try QrcodeDetector(bridge: bridge)
        detectorHolder.value = detector

        let outerResults = try detector.detectSync(data: Data([0x01]))
        XCTAssertEqual(outerResults.map(\.text), ["REENTRANT-DETECT"])

        let innerResults = try XCTUnwrap(nestedOutcome.withValue { $0 }).get()
        XCTAssertEqual(innerResults.map(\.text), ["REENTRANT-DETECT"])
        XCTAssertEqual(depthBox.withValue { $0 }, 2)
        XCTAssertEqual(bridge.detectDataCalls, 2)
        XCTAssertEqual(bridge.activeDetectorCount, 1)

        detector.close()
        XCTAssertEqual(bridge.releaseDetectorCalls, 1)
        XCTAssertEqual(bridge.activeDetectorCount, 0)
        XCTAssertEqual(bridge.prematureDetectorReleases, 0)
        XCTAssertEqual(bridge.invalidDetectorReleases, 0)
    }

    func testReentrantCloseFollowedByReentrantDetectThrowsInvalidHandle() throws {
        let detectorHolder = WeakBox<QrcodeDetector>()
        let depthBox = LockedBox(0)
        let nestedOutcome = LockedBox<Result<[QrcodeResult], Error>?>(nil)

        let bridge = FakeNativeBridge(
            rows: [FakeNativeBridge.Row(text: "OUTER-OK")],
            onDetect: { _ in
                let currentDepth = depthBox.withValue { value -> Int in
                    value += 1
                    return value
                }
                if currentDepth == 1, let detector = detectorHolder.value {
                    detector.close()
                    let result = Result { try detector.detectSync(data: Data([0x02])) }
                    nestedOutcome.withValue { $0 = result }
                }
            }
        )

        let detector = try QrcodeDetector(bridge: bridge)
        detectorHolder.value = detector

        let outerResults = try detector.detectSync(data: Data([0x01]))
        XCTAssertEqual(outerResults.map(\.text), ["OUTER-OK"])

        let innerResult = try XCTUnwrap(nestedOutcome.withValue { $0 })
        switch innerResult {
        case .success:
            XCTFail("Expected nested detectSync after reentrant close to fail")
        case .failure(let error):
            XCTAssertEqual(error as? QrcodeError, .invalidHandle)
        }

        XCTAssertEqual(bridge.detectDataCalls, 1)
        XCTAssertEqual(bridge.releaseDetectorCalls, 1)
        XCTAssertEqual(bridge.activeDetectorCount, 0)
        XCTAssertEqual(bridge.prematureDetectorReleases, 0)
        XCTAssertEqual(bridge.invalidDetectorUses, 0)
    }

    func testDataAndFileURLArgumentBoundaries() throws {
        let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "BOUNDARY")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }

        assertThrowsQrcodeError(.invalidArgument, "emptyData") {
            _ = try detector.detectSync(data: Data())
        }

        let fullData = Data([0xAA, 0x11, 0x22, 0x33, 0xBB])
        let slicedData = fullData[1..<4]
        let sliceResults = try detector.detectSync(data: slicedData)
        XCTAssertEqual(sliceResults.map(\.text), ["BOUNDARY"])
        XCTAssertEqual(bridge.recordedInputs.last, .data(bytes: [0x11, 0x22, 0x33], length: 3))

        let httpURL = try XCTUnwrap(URL(string: "https://example.com/qr.png"))
        assertThrowsQrcodeError(.invalidArgument, "nonFileURL") {
            _ = try detector.detectSync(fileURL: httpURL)
        }

        let nulFileURL = try XCTUnwrap(URL(string: "file:///tmp/a%00b"))
        XCTAssertTrue(nulFileURL.isFileURL)
        assertThrowsQrcodeError(.invalidArgument, "nulInFilePath") {
            _ = try detector.detectSync(fileURL: nulFileURL)
        }

        let validFileURL = URL(fileURLWithPath: "/tmp/zzt-%00-qr.png")
        let fileResults = try detector.detectSync(fileURL: validFileURL)
        XCTAssertEqual(fileResults.map(\.text), ["BOUNDARY"])
        XCTAssertEqual(bridge.recordedInputs.last, .path(validFileURL.path))
        XCTAssertEqual(bridge.detectDataCalls, 1)
        XCTAssertEqual(bridge.detectPathCalls, 1)
    }

    func testPixelArgumentBoundariesAndOmitLastRowPadding() throws {
        let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "PIXELS")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }

        let scratchBytes = Data(repeating: 0x55, count: 64)

        var invalidCases: [(
            name: String,
            data: Data,
            format: QrcodePixelFormat,
            width: Int,
            height: Int,
            stride: Int
        )] = [
            ("zeroWidth", scratchBytes, .gray, 0, 1, 0),
            ("negativeWidth", scratchBytes, .gray, -1, 1, 0),
            ("zeroHeight", scratchBytes, .gray, 1, 0, 0),
            ("negativeHeight", scratchBytes, .gray, 1, -2, 0),
            ("negativeStride", scratchBytes, .gray, 1, 1, -1),
            ("strideBelowRGBA", scratchBytes, .rgba, 4, 2, 15),
            ("strideBelowRGB", scratchBytes, .rgb, 4, 2, 11),
            ("emptyPixelData", Data(), .gray, 1, 1, 0),
            ("overflowWidthAndHeightInt32MaxRGBA", scratchBytes, .rgba, Int(Int32.max), Int(Int32.max), 0),
            ("overflowWidthIntMaxRGBA", scratchBytes, .rgba, Int.max, 2, 0),
            ("overflowHeightIntMaxRGBA", scratchBytes, .rgba, 2, Int.max, 0),
            ("overflowStrideIntMaxRGBA", scratchBytes, .rgba, 2, 2, Int.max),
        ]

        if Int.max > Int(Int32.max) {
            let overInt32 = Int(Int32.max) + 1
            invalidCases.append(("widthExceedsInt32Max", scratchBytes, .gray, overInt32, 1, 0))
            invalidCases.append(("heightExceedsInt32Max", scratchBytes, .gray, 1, overInt32, 0))
            invalidCases.append(("strideExceedsInt32Max", scratchBytes, .gray, 1, 1, overInt32))
        }

        for entry in invalidCases {
            assertThrowsQrcodeError(.invalidArgument, "data:\(entry.name)") {
                _ = try detector.detectSync(
                    pixels: entry.data,
                    format: entry.format,
                    width: entry.width,
                    height: entry.height,
                    stride: entry.stride
                )
            }
            assertThrowsQrcodeError(.invalidArgument, "raw:\(entry.name)") {
                _ = try entry.data.withUnsafeBytes { raw in
                    try detector.detectSync(
                        pixels: raw,
                        format: entry.format,
                        width: entry.width,
                        height: entry.height,
                        stride: entry.stride
                    )
                }
            }
        }

        assertThrowsQrcodeError(.invalidArgument, "nilBaseAddressRawBuffer") {
            let emptyRaw = UnsafeRawBufferPointer(start: nil, count: 0)
            _ = try detector.detectSync(pixels: emptyRaw, format: .gray, width: 1, height: 1)
        }

        // 3x2 RGB (minRowBytes = 9) with stride 16: requires 16 * (2 - 1) + 9 = 25 bytes.
        let truncated = Data(repeating: 0x1A, count: 24)
        assertThrowsQrcodeError(.invalidArgument, "truncatedByOneByteData") {
            _ = try detector.detectSync(pixels: truncated, format: .rgb, width: 3, height: 2, stride: 16)
        }
        assertThrowsQrcodeError(.invalidArgument, "truncatedByOneByteRaw") {
            _ = try truncated.withUnsafeBytes { raw in
                try detector.detectSync(pixels: raw, format: .rgb, width: 3, height: 2, stride: 16)
            }
        }
        XCTAssertEqual(bridge.detectPixelsCalls, 0)

        let paddedContainer = Data([0xEE, 0xEE] + (0..<25).map { UInt8($0) } + [0xFF])
        let exactSlice = paddedContainer[2..<27]
        let expectedBytes = (0..<25).map { UInt8($0) }

        let sliceResult = try detector.detectSync(pixels: exactSlice, format: .rgb, width: 3, height: 2, stride: 16)
        XCTAssertEqual(sliceResult.map(\.text), ["PIXELS"])
        XCTAssertEqual(
            bridge.recordedInputs.last,
            .pixels(format: .rgb, width: 3, height: 2, stride: 16, bytes: expectedBytes)
        )

        let rawResult = try exactSlice.withUnsafeBytes { raw in
            try detector.detectSync(pixels: raw, format: .rgb, width: 3, height: 2, stride: 16)
        }
        XCTAssertEqual(rawResult.map(\.text), ["PIXELS"])
        XCTAssertEqual(bridge.detectPixelsCalls, 2)
    }

    func testSameDetectorSerializesConcurrentDetectSyncCalls() throws {
        let bridge = FakeNativeBridge(rows: [FakeNativeBridge.Row(text: "SERIAL")])
        let detector = try QrcodeDetector(bridge: bridge)
        defer { detector.close() }

        let workerCount = 6
        let readyGroup = DispatchGroup()
        let doneGroup = DispatchGroup()
        let startGate = DispatchSemaphore(value: 0)
        let outcomes = LockedBox<[Result<[QrcodeResult], Error>]>([])

        for index in 0..<workerCount {
            readyGroup.enter()
            workers.async(group: doneGroup, qos: .default, flags: .enforceQoS) {
                readyGroup.leave()
                guard startGate.wait(timeout: .now() + .seconds(5)) == .success else {
                    outcomes.withValue { $0.append(.failure(QrcodeError.internalError)) }
                    return
                }
                let result = Result { try detector.detectSync(data: Data([UInt8(index + 1)])) }
                outcomes.withValue { $0.append(result) }
            }
        }

        let readyResult = readyGroup.wait(timeout: .now() + .seconds(5))
        XCTAssertEqual(readyResult, .success)
        for _ in 0..<workerCount {
            startGate.signal()
        }

        guard waitGroup(doneGroup, "serialized concurrent detectSync calls") else {
            return
        }

        let recordedOutcomes = outcomes.withValue { $0 }
        XCTAssertEqual(recordedOutcomes.count, workerCount)
        for outcome in recordedOutcomes {
            XCTAssertEqual(try outcome.get().map(\.text), ["SERIAL"])
        }
        XCTAssertEqual(bridge.detectDataCalls, workerCount)
        XCTAssertEqual(bridge.maxConcurrentDetections, 1)
        XCTAssertEqual(bridge.activeDetectionCount, 0)
    }

    func testSeparateDetectorsRunConcurrentlyViaBarrier() throws {
        let enteredA = DispatchSemaphore(value: 0)
        let enteredB = DispatchSemaphore(value: 0)
        let bothTimedOut = LockedBox(false)

        let bridge = FakeNativeBridge(
            rows: [FakeNativeBridge.Row(text: "PARALLEL")],
            onDetect: { input in
                guard case .data(let bytes, _) = input else {
                    return
                }
                if bytes == [1] {
                    enteredA.signal()
                    if enteredB.wait(timeout: .now() + .seconds(5)) != .success {
                        bothTimedOut.withValue { $0 = true }
                    }
                } else if bytes == [2] {
                    enteredB.signal()
                    if enteredA.wait(timeout: .now() + .seconds(5)) != .success {
                        bothTimedOut.withValue { $0 = true }
                    }
                }
            }
        )

        let detectorA = try QrcodeDetector(bridge: bridge)
        let detectorB = try QrcodeDetector(bridge: bridge)
        defer {
            detectorA.close()
            detectorB.close()
        }

        let resultA = LockedBox<Result<[QrcodeResult], Error>?>(nil)
        let resultB = LockedBox<Result<[QrcodeResult], Error>?>(nil)
        let group = DispatchGroup()

        workers.async(group: group, qos: .default, flags: .enforceQoS) {
            let outcome = Result { try detectorA.detectSync(data: Data([1])) }
            resultA.withValue { $0 = outcome }
        }
        workers.async(group: group, qos: .default, flags: .enforceQoS) {
            let outcome = Result { try detectorB.detectSync(data: Data([2])) }
            resultB.withValue { $0 = outcome }
        }

        defer {
            enteredA.signal()
            enteredB.signal()
            _ = group.wait(timeout: .now() + .seconds(5))
        }

        guard waitGroup(group, "parallel detectors barrier") else {
            return
        }

        XCTAssertFalse(bothTimedOut.withValue { $0 })
        XCTAssertEqual(try XCTUnwrap(resultA.withValue { $0 }).get().map(\.text), ["PARALLEL"])
        XCTAssertEqual(try XCTUnwrap(resultB.withValue { $0 }).get().map(\.text), ["PARALLEL"])
        XCTAssertEqual(bridge.detectDataCalls, 2)
        XCTAssertEqual(bridge.maxConcurrentDetections, 2)
        XCTAssertEqual(bridge.activeDetectionCount, 0)
    }

    @inline(never)
    private func createAndDropDetector(bridge: FakeNativeBridge, closeFirst: Bool) throws {
        let detector = try QrcodeDetector(bridge: bridge)
        XCTAssertEqual(bridge.activeDetectorCount, 1)
        if closeFirst {
            detector.close()
        }
    }

    private let workers = DispatchQueue.global(qos: .default)

    private func assertThrowsQrcodeError(
        _ expected: QrcodeError,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ body: () throws -> Void
    ) {
        XCTAssertThrowsError(try body(), message, file: file, line: line) { error in
            XCTAssertEqual(error as? QrcodeError, expected, message, file: file, line: line)
        }
    }

    @discardableResult
    private func waitSemaphore(
        _ semaphore: DispatchSemaphore,
        timeoutSeconds: Int = 5,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) -> Bool {
        let result = semaphore.wait(timeout: .now() + .seconds(timeoutSeconds))
        XCTAssertEqual(result, .success, "Timed out waiting for \(message)", file: file, line: line)
        return result == .success
    }

    @discardableResult
    private func waitGroup(
        _ group: DispatchGroup,
        timeoutSeconds: Int = 5,
        _ message: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) -> Bool {
        let result = group.wait(timeout: .now() + .seconds(timeoutSeconds))
        XCTAssertEqual(result, .success, "Timed out waiting for \(message)", file: file, line: line)
        return result == .success
    }
}
