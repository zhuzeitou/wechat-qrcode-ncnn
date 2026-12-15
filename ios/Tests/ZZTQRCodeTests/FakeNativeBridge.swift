import Foundation
@testable import ZZTQRCode

internal final class FakeNativeBridge: NativeBridge, @unchecked Sendable {
    struct Row: Sendable, Equatable {
        let textBytes: [UInt8]
        let points: [Float]

        init(textBytes: [UInt8], points: [Float] = []) {
            self.textBytes = textBytes
            self.points = points
        }

        init(text: String, points: [Float] = []) {
            self.textBytes = Array(text.utf8)
            self.points = points
        }
    }

    enum DetectionInput: Sendable, Equatable {
        case data(bytes: [UInt8], length: Int32)
        case path(String)
        case pixels(format: QrcodePixelFormat, width: Int32, height: Int32, stride: Int32, bytes: [UInt8])
    }

    private enum DetectKind {
        case data
        case path
        case pixels
    }

    private let createStatus: Int32
    private let nilDetector: Bool?
    private let detectStatus: Int32
    private let nilResult: Bool?
    private let rows: [Row]
    private let sizeStatus: Int32
    private let sizeOverride: Int32?
    private let textProbeStatus: Int32
    private let textFillStatus: Int32
    private let textProbeSizeOverride: Int32?
    private let textFillSizeOverride: Int32?
    private let pointsProbeStatus: Int32
    private let pointsFillStatus: Int32
    private let pointsProbeSizeOverride: Int32?
    private let pointsFillSizeOverride: Int32?
    private let onDetect: (@Sendable (DetectionInput) -> Void)?

    private let lock = NSLock()
    private var nextHandleID = 1
    private var activeDetectors: Set<NativeDetectorHandle> = []
    private var activeResults: Set<NativeResultHandle> = []
    private var inFlightByDetector: [NativeDetectorHandle: Int] = [:]

    private let onCreateDetector: (@Sendable (NativeLoggerHandle?, Bool) -> Void)?
    private var createOptions: [(logger: NativeLoggerHandle?, propagateToRuntime: Bool)] = []
    private var _releaseDetectorCalls = 0
    private var _detectDataCalls = 0
    private var _detectPathCalls = 0
    private var _detectPixelsCalls = 0
    private var _releaseResultCalls = 0
    private var _getResultSizeCalls = 0
    private var _getResultTextCalls = 0
    private var _getResultPointsCalls = 0

    private var _activeDetectionCount = 0
    private var _maxConcurrentDetections = 0
    private var _prematureDetectorReleases = 0
    private var _invalidDetectorReleases = 0
    private var _invalidResultReleases = 0
    private var _invalidDetectorUses = 0
    private var _recordedInputs: [DetectionInput] = []
    private var _lastRegion: QrcodeRegion?

    init(
        createStatus: Int32 = 0,
        nilDetector: Bool? = nil,
        detectStatus: Int32 = 0,
        nilResult: Bool? = nil,
        rows: [Row] = [],
        sizeStatus: Int32 = 0,
        sizeOverride: Int32? = nil,
        textProbeStatus: Int32 = 0,
        textFillStatus: Int32 = 0,
        textProbeSizeOverride: Int32? = nil,
        textFillSizeOverride: Int32? = nil,
        pointsProbeStatus: Int32 = 0,
        pointsFillStatus: Int32 = 0,
        pointsProbeSizeOverride: Int32? = nil,
        pointsFillSizeOverride: Int32? = nil,
        onCreateDetector: (@Sendable (NativeLoggerHandle?, Bool) -> Void)? = nil,
        onDetect: (@Sendable (DetectionInput) -> Void)? = nil
    ) {
        self.createStatus = createStatus
        self.nilDetector = nilDetector
        self.detectStatus = detectStatus
        self.nilResult = nilResult
        self.rows = rows
        self.sizeStatus = sizeStatus
        self.sizeOverride = sizeOverride
        self.textProbeStatus = textProbeStatus
        self.textFillStatus = textFillStatus
        self.textProbeSizeOverride = textProbeSizeOverride
        self.textFillSizeOverride = textFillSizeOverride
        self.pointsProbeStatus = pointsProbeStatus
        self.pointsFillStatus = pointsFillStatus
        self.pointsProbeSizeOverride = pointsProbeSizeOverride
        self.pointsFillSizeOverride = pointsFillSizeOverride
        self.onCreateDetector = onCreateDetector
        self.onDetect = onDetect
    }

    var createDetectorCalls: Int { withLock { createOptions.count } }
    var recordedCreateOptions: [(logger: NativeLoggerHandle?, propagateToRuntime: Bool)] { withLock { createOptions } }
    var releaseDetectorCalls: Int { withLock { _releaseDetectorCalls } }
    var detectDataCalls: Int { withLock { _detectDataCalls } }
    var detectPathCalls: Int { withLock { _detectPathCalls } }
    var detectPixelsCalls: Int { withLock { _detectPixelsCalls } }
    var detectCalls: Int { withLock { _detectDataCalls + _detectPathCalls + _detectPixelsCalls } }
    var releaseResultCalls: Int { withLock { _releaseResultCalls } }
    var getResultSizeCalls: Int { withLock { _getResultSizeCalls } }
    var getResultTextCalls: Int { withLock { _getResultTextCalls } }
    var getResultPointsCalls: Int { withLock { _getResultPointsCalls } }

    var activeDetectorCount: Int { withLock { activeDetectors.count } }
    var activeResultCount: Int { withLock { activeResults.count } }
    var activeDetectionCount: Int { withLock { _activeDetectionCount } }
    var maxConcurrentDetections: Int { withLock { _maxConcurrentDetections } }
    var prematureDetectorReleases: Int { withLock { _prematureDetectorReleases } }
    var invalidDetectorReleases: Int { withLock { _invalidDetectorReleases } }
    var invalidResultReleases: Int { withLock { _invalidResultReleases } }
    var invalidDetectorUses: Int { withLock { _invalidDetectorUses } }
    var recordedInputs: [DetectionInput] { withLock { _recordedInputs } }
    var lastRegion: QrcodeRegion? { withLock { _lastRegion } }

    func createDetector(logger: NativeLoggerHandle?, propagateToRuntime: Bool) -> (status: Int32, handle: NativeDetectorHandle?) {
        withLock { createOptions.append((logger, propagateToRuntime)) }
        onCreateDetector?(logger, propagateToRuntime)
        return withLock {
            let shouldReturnHandle = !(nilDetector ?? (createStatus != 0))
            guard shouldReturnHandle else {
                return (createStatus, nil)
            }
            let handle = NativeDetectorHandle(rawValue: allocatePointerLocked())
            activeDetectors.insert(handle)
            return (createStatus, handle)
        }
    }

    func releaseDetector(_ handle: NativeDetectorHandle) -> Int32 {
        withLock {
            _releaseDetectorCalls += 1
            guard activeDetectors.remove(handle) != nil else {
                _invalidDetectorReleases += 1
                return -1
            }
            if (inFlightByDetector[handle] ?? 0) > 0 {
                _prematureDetectorReleases += 1
            }
            return 0
        }
    }

    func detectAndDecodeData(
        _ handle: NativeDetectorHandle,
        data: UnsafePointer<UInt8>,
        length: Int32
    ) -> (status: Int32, result: NativeResultHandle?) {
        let bytes = length > 0 ? Array(UnsafeBufferPointer(start: data, count: Int(length))) : []
        return performDetect(handle: handle, kind: .data, input: .data(bytes: bytes, length: length))
    }

    func detectAndDecodePath(
        _ handle: NativeDetectorHandle,
        path: UnsafePointer<UInt8>
    ) -> (status: Int32, result: NativeResultHandle?) {
        let pathString = String(cString: path)
        return performDetect(handle: handle, kind: .path, input: .path(pathString))
    }

    func detectAndDecodePixels(
        _ handle: NativeDetectorHandle,
        pixels: UnsafePointer<UInt8>,
        format: QrcodePixelFormat,
        width: Int32,
        height: Int32,
        stride: Int32,
        region: QrcodeRegion?
    ) -> (status: Int32, result: NativeResultHandle?) {
        withLock { _lastRegion = region }
        let copiedBytes = copyPixelBytes(
            pixels: pixels,
            format: format,
            width: width,
            height: height,
            stride: stride
        )
        let input = DetectionInput.pixels(
            format: format,
            width: width,
            height: height,
            stride: stride,
            bytes: copiedBytes
        )
        return performDetect(handle: handle, kind: .pixels, input: input)
    }

    func releaseResult(_ handle: NativeResultHandle) -> Int32 {
        withLock {
            _releaseResultCalls += 1
            guard activeResults.remove(handle) != nil else {
                _invalidResultReleases += 1
                return -1
            }
            return 0
        }
    }

    func getResultSize(_ handle: NativeResultHandle) -> (status: Int32, size: Int32) {
        withLock {
            _getResultSizeCalls += 1
            guard activeResults.contains(handle) else {
                return (-1, 0)
            }
            if sizeStatus != 0 {
                return (sizeStatus, sizeOverride ?? 0)
            }
            return (0, sizeOverride ?? Int32(rows.count))
        }
    }

    func getResultText(
        _ handle: NativeResultHandle,
        index: Int32,
        buffer: UnsafeMutablePointer<UInt8>?,
        bufferSize: inout Int32
    ) -> Int32 {
        withLock {
            _getResultTextCalls += 1
            guard activeResults.contains(handle) else {
                bufferSize = 0
                return -1
            }

            let isProbe = (buffer == nil)
            if isProbe && textProbeStatus != 0 {
                bufferSize = textProbeSizeOverride ?? 0
                return textProbeStatus
            }
            if !isProbe && textFillStatus != 0 {
                bufferSize = textFillSizeOverride ?? 0
                return textFillStatus
            }

            guard index >= 0 && Int(index) < rows.count else {
                bufferSize = 0
                return -2
            }

            let bytes = rows[Int(index)].textBytes
            let required = Int32(bytes.count + 1)
            if isProbe {
                bufferSize = textProbeSizeOverride ?? required
                return 0
            }

            guard let buffer else {
                bufferSize = required
                return 0
            }

            if bufferSize < required {
                bufferSize = required
                return -3
            }

            if !bytes.isEmpty {
                bytes.withUnsafeBufferPointer { src in
                    if let base = src.baseAddress {
                        buffer.update(from: base, count: bytes.count)
                    }
                }
            }
            buffer[bytes.count] = 0
            bufferSize = textFillSizeOverride ?? required
            return 0
        }
    }

    func getResultPoints(
        _ handle: NativeResultHandle,
        index: Int32,
        buffer: UnsafeMutablePointer<Float>?,
        bufferSize: inout Int32
    ) -> Int32 {
        withLock {
            _getResultPointsCalls += 1
            guard activeResults.contains(handle) else {
                bufferSize = 0
                return -1
            }

            let isProbe = (buffer == nil)
            if isProbe && pointsProbeStatus != 0 {
                bufferSize = pointsProbeSizeOverride ?? 0
                return pointsProbeStatus
            }
            if !isProbe && pointsFillStatus != 0 {
                bufferSize = pointsFillSizeOverride ?? 0
                return pointsFillStatus
            }

            guard index >= 0 && Int(index) < rows.count else {
                bufferSize = 0
                return -2
            }

            let points = rows[Int(index)].points
            let required = Int32(points.count)
            if isProbe {
                bufferSize = pointsProbeSizeOverride ?? required
                return 0
            }

            guard let buffer else {
                bufferSize = required
                return 0
            }

            if bufferSize < required {
                bufferSize = required
                return -3
            }

            if !points.isEmpty {
                points.withUnsafeBufferPointer { src in
                    if let base = src.baseAddress {
                        buffer.update(from: base, count: points.count)
                    }
                }
            }
            bufferSize = pointsFillSizeOverride ?? required
            return 0
        }
    }

    private func performDetect(
        handle: NativeDetectorHandle,
        kind: DetectKind,
        input: DetectionInput
    ) -> (status: Int32, result: NativeResultHandle?) {
        let isHandleActive: Bool = withLock {
            switch kind {
            case .data: _detectDataCalls += 1
            case .path: _detectPathCalls += 1
            case .pixels: _detectPixelsCalls += 1
            }
            _recordedInputs.append(input)

            guard activeDetectors.contains(handle) else {
                _invalidDetectorUses += 1
                return false
            }

            inFlightByDetector[handle, default: 0] += 1
            _activeDetectionCount += 1
            if _activeDetectionCount > _maxConcurrentDetections {
                _maxConcurrentDetections = _activeDetectionCount
            }
            return true
        }

        guard isHandleActive else {
            return (-1, nil)
        }

        onDetect?(input)

        return withLock {
            _activeDetectionCount -= 1
            if let inFlight = inFlightByDetector[handle] {
                if inFlight <= 1 {
                    inFlightByDetector.removeValue(forKey: handle)
                } else {
                    inFlightByDetector[handle] = inFlight - 1
                }
            }

            let shouldReturnResult = !(nilResult ?? (detectStatus != 0))
            guard shouldReturnResult else {
                return (detectStatus, nil)
            }

            let result = NativeResultHandle(rawValue: allocatePointerLocked())
            activeResults.insert(result)
            return (detectStatus, result)
        }
    }

    private func copyPixelBytes(
        pixels: UnsafePointer<UInt8>,
        format: QrcodePixelFormat,
        width: Int32,
        height: Int32,
        stride: Int32
    ) -> [UInt8] {
        guard width > 0, height > 0, stride >= 0 else {
            return []
        }
        let minRowBytes = Int(width) * format.bytesPerPixel
        let effectiveStride = stride == 0 ? minRowBytes : Int(stride)
        guard effectiveStride >= minRowBytes else {
            return []
        }
        let (prefix, overflow1) = effectiveStride.multipliedReportingOverflow(by: Int(height) - 1)
        let (total, overflow2) = prefix.addingReportingOverflow(minRowBytes)
        guard !overflow1, !overflow2, total > 0, total <= 16 * 1024 * 1024 else {
            return []
        }
        return Array(UnsafeBufferPointer(start: pixels, count: total))
    }

    private func allocatePointerLocked() -> OpaquePointer {
        let id = nextHandleID
        nextHandleID += 1
        return OpaquePointer(bitPattern: id)!
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }
}
