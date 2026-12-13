import Foundation
import XCTest
@testable import ZZTQRCode
import zzt_qrcode

final class LogEventTests: XCTestCase {
    func testSeverityOrderAndBounds() {
        let levels: [QrcodeLogLevel] = [.verbose, .debug, .info, .warn, .error]
        XCTAssertEqual(levels.map(\.rawValue), [0, 1, 2, 3, 4])
        XCTAssertEqual(QrcodeLogLevel.allCases.sorted(), levels)
        for (a, b) in zip(levels, levels.dropFirst()) { XCTAssertLessThan(a, b) }
        for value: Int32 in [-1, 5, .min, .max] { XCTAssertNil(QrcodeLogLevel(rawValue: value)) }
    }

    func testStatusIndependentOfSeverityAndUnsignedIDs() {
        let cases: [(Int32, QrcodeError?)] = [
            (0, nil), (-1, .invalidHandle), (-2, .invalidIndex), (-3, .bufferTooSmall),
            (-4, .decodeFailed), (-5, .invalidArgument), (-6, .outOfMemory), (-7, .internalError),
            (-99, .unknown(-99)), (42, .unknown(42))
        ]
        for (code, expected) in cases {
            let event = QrcodeLogEvent(level: .warn, errorCode: code, operation: "init", message: "fallback",
                                       detectorID: UInt64(Int64.max) + 1, resultID: .max)
            XCTAssertEqual(event.error, expected)
            XCTAssertEqual(event.error?.rawCode ?? 0, code)
            XCTAssertEqual(event.detectorID, 1 << 63)
            XCTAssertEqual(event.resultID, UInt64.max)
        }
    }

    func testExplicitUTF8LengthAndOwnership() {
        XCTAssertEqual(QrcodeLogEvent.decodeUTF8(nil, count: 3), "")
        let text = "二维码-\u{1F600}-二维码"
        var bytes = Array(text.utf8) + [0x41, 0, 0x42, 0xff]
        let copy = bytes.withUnsafeBufferPointer { buffer in
            let start = buffer.baseAddress!
            XCTAssertEqual(QrcodeLogEvent.decodeUTF8(start, count: 0), "")
            XCTAssertEqual(QrcodeLogEvent.decodeUTF8(start + text.utf8.count, count: 3), "A\0B")
            XCTAssertEqual(QrcodeLogEvent.decodeUTF8(start + buffer.count - 1, count: 1), "\u{FFFD}")
            return QrcodeLogEvent.decodeUTF8(start, count: text.utf8.count)
        }
        bytes[0] = 0
        bytes.removeAll()
        XCTAssertEqual(copy, text)
    }

    func testDecodeNativeEventValidationAndBufferIndependence() {
        XCTAssertNil(DefaultNativeLogBridge.decodeNativeEvent(nil))

        let exactSize = UInt32(MemoryLayout<zzt_qrcode_log_event_t>.size)

        for truncatedSize: UInt32 in [0, exactSize - 1] {
            var raw = zzt_qrcode_log_event_t(
                struct_size: truncatedSize,
                level: QrcodeLogLevel.warn.rawValue,
                error_code: 0,
                detector_id: 1,
                result_id: 2,
                operation: nil,
                operation_len: 0,
                message: nil,
                message_len: 0
            )
            XCTAssertNil(
                withUnsafePointer(to: &raw) { DefaultNativeLogBridge.decodeNativeEvent($0) },
                "struct_size=\(truncatedSize)"
            )
        }

        for invalidLevel: Int32 in [-1, 5, .min, .max] {
            var raw = zzt_qrcode_log_event_t(
                struct_size: exactSize,
                level: invalidLevel,
                error_code: 0,
                detector_id: 1,
                result_id: 2,
                operation: nil,
                operation_len: 0,
                message: nil,
                message_len: 0
            )
            XCTAssertNil(
                withUnsafePointer(to: &raw) { DefaultNativeLogBridge.decodeNativeEvent($0) },
                "level=\(invalidLevel)"
            )
        }

        for expectedLevel in QrcodeLogLevel.allCases {
            var raw = zzt_qrcode_log_event_t(
                struct_size: exactSize + 8,
                level: expectedLevel.rawValue,
                error_code: 0,
                detector_id: 0,
                result_id: 0,
                operation: nil,
                operation_len: 5,
                message: nil,
                message_len: 9
            )
            let decoded = withUnsafePointer(to: &raw) { DefaultNativeLogBridge.decodeNativeEvent($0) }
            XCTAssertEqual(decoded?.level, expectedLevel)
            XCTAssertEqual(decoded?.operation, "")
            XCTAssertEqual(decoded?.message, "")
        }

        var opBytes: [UInt8] = Array("op\0\u{1F600}".utf8)
        var msgBytes: [UInt8] = Array("msg-\0-二维码-\u{1F600}-".utf8) + [0xff]
        let expectedOp = "op\0\u{1F600}"
        let expectedMsg = "msg-\0-二维码-\u{1F600}-\u{FFFD}"

        let decoded: QrcodeLogEvent? = opBytes.withUnsafeBufferPointer { opBuffer in
            msgBytes.withUnsafeBufferPointer { msgBuffer in
                opBuffer.baseAddress!.withMemoryRebound(to: CChar.self, capacity: opBuffer.count) { opPtr in
                    msgBuffer.baseAddress!.withMemoryRebound(to: CChar.self, capacity: msgBuffer.count) { msgPtr in
                        var zeroLenRaw = zzt_qrcode_log_event_t(
                            struct_size: exactSize,
                            level: QrcodeLogLevel.info.rawValue,
                            error_code: 0,
                            detector_id: 0,
                            result_id: 0,
                            operation: opPtr,
                            operation_len: 0,
                            message: msgPtr,
                            message_len: 0
                        )
                        let zeroLenEvent = withUnsafePointer(to: &zeroLenRaw) {
                            DefaultNativeLogBridge.decodeNativeEvent($0)
                        }
                        XCTAssertEqual(zeroLenEvent?.operation, "")
                        XCTAssertEqual(zeroLenEvent?.message, "")

                        var raw = zzt_qrcode_log_event_t(
                            struct_size: exactSize,
                            level: Int32(ZZT_QRCODE_LOG_LEVEL_WARN.rawValue),
                            error_code: Int32(ZZT_QRCODE_ERROR_DECODE_FAILED.rawValue),
                            detector_id: UInt64(Int64.max) + 1,
                            result_id: UInt64.max,
                            operation: opPtr,
                            operation_len: UInt32(opBuffer.count),
                            message: msgPtr,
                            message_len: UInt32(msgBuffer.count)
                        )
                        return withUnsafePointer(to: &raw) { DefaultNativeLogBridge.decodeNativeEvent($0) }
                    }
                }
            }
        }

        opBytes.indices.forEach { opBytes[$0] = 0 }
        msgBytes.indices.forEach { msgBytes[$0] = 0 }
        opBytes.removeAll()
        msgBytes.removeAll()

        XCTAssertEqual(decoded?.level, .warn)
        XCTAssertEqual(decoded?.errorCode, -4)
        XCTAssertEqual(decoded?.error, .decodeFailed)
        XCTAssertEqual(decoded?.detectorID, UInt64(Int64.max) + 1)
        XCTAssertEqual(decoded?.resultID, UInt64.max)
        XCTAssertEqual(decoded?.operation, expectedOp)
        XCTAssertEqual(decoded?.message, expectedMsg)
    }

    func testRealRuntimeSinkRemoveDeliversDestroyOnceAndReleasesTarget() {
        let bridge = DefaultNativeLogBridge.shared
        let recorder = ProbeOwnershipRecorder()
        let token: UInt64 = 0x1122_3344_5566_7788

        let registration = registerRealRuntimeSinkAndDropTarget(
            bridge: bridge,
            recorder: recorder,
            lifetimeToken: token,
            minLevel: .warn
        )
        var removed = false
        defer {
            if !removed && registration.sinkID != 0 {
                _ = bridge.removeRuntimeLogSink(registration.sinkID)
            }
        }

        XCTAssertEqual(registration.status, 0)
        XCTAssertNotEqual(registration.sinkID, 0)
        XCTAssertNotNil(registration.weakTarget.value)
        XCTAssertEqual(recorder.destroyTokens, [])
        XCTAssertEqual(recorder.deinitCount, 0)

        XCTAssertEqual(bridge.setRuntimeLogSinkLevel(registration.sinkID, minLevel: .info), 0)

        XCTAssertEqual(bridge.removeRuntimeLogSink(registration.sinkID), 0)
        removed = true

        XCTAssertEqual(recorder.destroyTokens, [token])
        XCTAssertEqual(recorder.deinitCount, 1)
        XCTAssertNil(registration.weakTarget.value)

        XCTAssertEqual(
            bridge.removeRuntimeLogSink(registration.sinkID),
            Int32(ZZT_QRCODE_ERROR_INVALID_HANDLE.rawValue)
        )
        XCTAssertEqual(recorder.destroyTokens, [token])
    }

    func testRealLoggerSinkLifecycleAndInvalidHandleFailureReleasesTargetImmediately() throws {
        let bridge = DefaultNativeLogBridge.shared
        let created = bridge.createLogger()
        XCTAssertEqual(created.status, 0)
        let handle = try XCTUnwrap(created.handle)

        var released = false
        defer {
            if !released {
                _ = bridge.releaseLogger(handle)
            }
        }

        let validRecorder = ProbeOwnershipRecorder()
        let validRegistration = registerRealLoggerSinkAndDropTarget(
            bridge: bridge,
            logger: handle,
            recorder: validRecorder,
            lifetimeToken: 42,
            minLevel: .debug
        )
        var sinkRemoved = false
        defer {
            if !sinkRemoved && validRegistration.sinkID != 0 {
                _ = bridge.removeLoggerLogSink(handle, sinkID: validRegistration.sinkID)
            }
        }

        XCTAssertEqual(validRegistration.status, 0)
        XCTAssertNotEqual(validRegistration.sinkID, 0)
        XCTAssertNotNil(validRegistration.weakTarget.value)
        XCTAssertEqual(validRecorder.destroyTokens, [])
        XCTAssertEqual(validRecorder.deinitCount, 0)

        XCTAssertEqual(bridge.setLoggerLogSinkLevel(handle, sinkID: validRegistration.sinkID, minLevel: .error), 0)
        XCTAssertEqual(bridge.removeLoggerLogSink(handle, sinkID: validRegistration.sinkID), 0)
        sinkRemoved = true

        XCTAssertEqual(validRecorder.destroyTokens, [42])
        XCTAssertEqual(validRecorder.deinitCount, 1)
        XCTAssertNil(validRegistration.weakTarget.value)

        XCTAssertEqual(bridge.releaseLogger(handle), 0)
        released = true

        let invalidRecorder = ProbeOwnershipRecorder()
        let failedRegistration = registerRealLoggerSinkAndDropTarget(
            bridge: bridge,
            logger: handle,
            recorder: invalidRecorder,
            lifetimeToken: 99,
            minLevel: .warn
        )

        XCTAssertEqual(failedRegistration.status, Int32(ZZT_QRCODE_ERROR_INVALID_HANDLE.rawValue))
        XCTAssertEqual(failedRegistration.sinkID, 0)
        XCTAssertEqual(invalidRecorder.destroyTokens, [])
        XCTAssertEqual(invalidRecorder.deinitCount, 1)
        XCTAssertNil(failedRegistration.weakTarget.value)
    }

    @inline(never)
    private func registerRealRuntimeSinkAndDropTarget(
        bridge: DefaultNativeLogBridge,
        recorder: ProbeOwnershipRecorder,
        lifetimeToken: UInt64,
        minLevel: QrcodeLogLevel
    ) -> (weakTarget: ProbeWeakTargetBox, status: Int32, sinkID: NativeLogSinkID) {
        let target = ProbeLogSinkTarget(recorder: recorder)
        let weakTarget = ProbeWeakTargetBox(target)
        let result = bridge.addRuntimeLogSink(target: target, lifetimeToken: lifetimeToken, minLevel: minLevel)
        return (weakTarget, result.status, result.sinkID)
    }

    @inline(never)
    private func registerRealLoggerSinkAndDropTarget(
        bridge: DefaultNativeLogBridge,
        logger: NativeLoggerHandle,
        recorder: ProbeOwnershipRecorder,
        lifetimeToken: UInt64,
        minLevel: QrcodeLogLevel
    ) -> (weakTarget: ProbeWeakTargetBox, status: Int32, sinkID: NativeLogSinkID) {
        let target = ProbeLogSinkTarget(recorder: recorder)
        let weakTarget = ProbeWeakTargetBox(target)
        let result = bridge.addLoggerLogSink(
            logger,
            target: target,
            lifetimeToken: lifetimeToken,
            minLevel: minLevel
        )
        return (weakTarget, result.status, result.sinkID)
    }
}

private final class ProbeWeakTargetBox: @unchecked Sendable {
    private let lock = NSLock()
    private weak var target: ProbeLogSinkTarget?

    init(_ target: ProbeLogSinkTarget) {
        self.target = target
    }

    var value: ProbeLogSinkTarget? {
        lock.synchronized { target }
    }
}

private final class ProbeOwnershipRecorder: @unchecked Sendable {
    private let lock = NSLock()
    private var storedEvents: [(event: QrcodeLogEvent, token: UInt64)] = []
    private var storedDestroyTokens: [UInt64] = []
    private var storedDeinitCount = 0

    func recordEvent(_ event: QrcodeLogEvent, token: UInt64) {
        lock.synchronized { storedEvents.append((event, token)) }
    }

    func recordDestroy(token: UInt64) {
        lock.synchronized { storedDestroyTokens.append(token) }
    }

    func recordDeinit() {
        lock.synchronized { storedDeinitCount += 1 }
    }

    var destroyTokens: [UInt64] {
        lock.synchronized { storedDestroyTokens }
    }

    var deinitCount: Int {
        lock.synchronized { storedDeinitCount }
    }
}

private final class ProbeLogSinkTarget: NativeLogSinkTarget, @unchecked Sendable {
    private let recorder: ProbeOwnershipRecorder

    init(recorder: ProbeOwnershipRecorder) {
        self.recorder = recorder
    }

    deinit {
        recorder.recordDeinit()
    }

    func receiveNativeLog(_ event: QrcodeLogEvent, lifetimeToken: UInt64) {
        recorder.recordEvent(event, token: lifetimeToken)
    }

    func nativeLogSinkDidDestroy(lifetimeToken: UInt64) {
        recorder.recordDestroy(token: lifetimeToken)
    }
}
