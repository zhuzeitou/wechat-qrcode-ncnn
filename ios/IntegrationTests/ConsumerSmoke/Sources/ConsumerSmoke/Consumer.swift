import CoreVideo
import UIKit
import ZZTQRCode

public func decodeData(_ data: Data) async throws -> [String] {
    let detector = try QrcodeDetector()
    defer { detector.close() }
    return try await detector.detect(data: data).map(\.text)
}

@MainActor
public func decodeOnMainActor(image: UIImage, cgImage: CGImage) async throws -> ([String], [String]) {
    let detector = try QrcodeDetector()
    defer { detector.close() }
    let photo = try await detector.detect(image: image)
    let bitmap = try await detector.detect(cgImage: cgImage)
    return (photo.map(\.text), bitmap.map(\.text))
}

public func decodeSnapshotFromSyncCallback(pixelBuffer: CVPixelBuffer) throws -> Task<[String], Error> {
    let snapshot = try QrcodePixelSnapshot(copying: pixelBuffer)
    return Task {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        return try await detector.detect(snapshot: snapshot).map(\.text)
    }
}

public func decodePixelBufferAsync(makeBuffer: () throws -> CVPixelBuffer,
                                   ownership: QrcodePixelBufferOwnership) async throws -> [String] {
    let detector = try QrcodeDetector()
    defer { detector.close() }
    let frame = try makeBuffer()
    return try await detector.detect(pixelBuffer: frame, ownership: ownership).map(\.text)
}

public func decodePixelBufferSync(_ pixelBuffer: CVPixelBuffer) throws -> [String] {
    let detector = try QrcodeDetector()
    defer { detector.close() }
    return try detector.detectSync(pixelBuffer: pixelBuffer).map(\.text)
}

public func decodePixelBufferRegionSync(_ pixelBuffer: CVPixelBuffer, region: QrcodeRegion) throws -> [String] {
    let detector = try QrcodeDetector()
    defer { detector.close() }
    return try detector.detectSync(pixelBuffer: pixelBuffer, region: region).map(\.text)
}

public func decodePixelBufferRegionAsync(
    makeBuffer: () throws -> CVPixelBuffer, region: QrcodeRegion,
    ownership: QrcodePixelBufferOwnership
) async throws -> [String] {
    let detector = try QrcodeDetector()
    defer { detector.close() }
    let frame = try makeBuffer()
    return try await detector.detect(pixelBuffer: frame, region: region, ownership: ownership).map(\.text)
}

public func decodeSnapshotRegionFromSyncCallback(
    pixelBuffer: CVPixelBuffer, region: QrcodeRegion
) throws -> Task<[String], Error> {
    let snapshot = try QrcodePixelSnapshot(copying: pixelBuffer, region: region)
    return Task {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        return try await detector.detect(snapshot: snapshot).map(\.text)
    }
}

public func makeRegionFrameProcessor(
    pixelBuffer: CVPixelBuffer, region: QrcodeRegion, ownership: QrcodePixelBufferOwnership,
    onResult: @escaping @Sendable (Result<[QrcodeResult], Error>) -> Void
) throws -> (processor: QrcodeFrameProcessor, detector: QrcodeDetector) {
    let detector = try QrcodeDetector()
    let processor = try QrcodeFrameProcessor(detector: detector, onResult: onResult)
    let status = processor.submit(pixelBuffer: pixelBuffer, region: region, ownership: ownership)
    guard status.isAccepted else {
        processor.close()
        detector.close()
        throw QrcodeError.invalidArgument
    }
    return (processor, detector)
}

public func startLogging(
    runtime: @escaping @Sendable (QrcodeLogEvent) -> Void,
    direct: @escaping @Sendable (QrcodeLogEvent) -> Void,
    display: @escaping @MainActor @Sendable (QrcodeLogEvent) -> Void
) throws -> (QrcodeDetector, QrcodeLogger, [QrcodeLogSubscription]) {
    try QrcodeLog.setMinimumLevel(.warn)
    let logger = try QrcodeLogger(minimumLevel: .debug)
    let tokens = try [QrcodeLog.subscribe(runtime), logger.subscribe(direct),
                      logger.subscribeOnMainActor(display)]
    let detector = try QrcodeDetector(options: .init(logger: logger, propagateToRuntime: true))
    return (detector, logger, tokens)
}
