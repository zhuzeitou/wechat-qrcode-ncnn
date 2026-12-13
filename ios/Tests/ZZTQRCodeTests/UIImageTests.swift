#if canImport(UIKit)
import CoreImage
import UIKit
import XCTest
import ZZTQRCode

final class UIImageTests: XCTestCase {
    @MainActor
    func testOrientationMatchesUIKitInActualPixels() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let size = CGSize(width: 360, height: 480)
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        let orientations: [UIImage.Orientation] = [.up, .down, .left, .right, .upMirrored, .downMirrored,
                                                   .leftMirrored, .rightMirrored]
        for orientation in orientations {
            for scale: CGFloat in [1, 2, 3] {
                let image = try ImageTestFixtures.makeOrientedUIImage(orientation: orientation, scale: scale)
                let results = try detector.detectSync(image: image)
                assertFinderCenters(results, x: 30, y: 40)
                let reference = renderer.image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
                let cg = try XCTUnwrap(reference.cgImage)
                XCTAssertEqual(try detector.detectSync(cgImage: cg), results, "\(orientation), scale \(scale)")
                let asyncResults = try await detector.detect(image: image)
                XCTAssertEqual(asyncResults, results)
            }
        }
    }

    func testCoreImageNonzeroExtentAndOrientation() async throws {
        let detector = try QrcodeDetector()
        defer { detector.close() }
        let cg = try ImageTestFixtures.makeRGBACGImage(transparentBackground: true)
        assertFinderCenters(try detector.detectSync(image: UIImage(cgImage: cg)))
        assertFinderCenters(try detector.detectSync(image: UIImage(ciImage: CIImage(cgImage: cg))))
        let rotated = try ImageTestFixtures.makeOrientedUIImage(orientation: .right)
        let raw = try XCTUnwrap(rotated.cgImage)
        let shifted = CIImage(cgImage: raw).transformed(by: CGAffineTransform(translationX: 47, y: -23))
        let image = UIImage(ciImage: shifted, scale: 3, orientation: .right)
        XCTAssertNil(image.cgImage)
        let results = try await detector.detect(image: image)
        assertFinderCenters(results, x: 30, y: 40)
        XCTAssertEqual(try detector.detectSync(image: image), results)
    }

    func testInvalidSourcesAndClosedDetector() async throws {
        let detector = try QrcodeDetector()
        for image in [UIImage(), UIImage(ciImage: CIImage.empty()), UIImage(ciImage: CIImage(color: .white))] {
            XCTAssertThrowsError(try detector.detectSync(image: image)) {
                XCTAssertEqual($0 as? QrcodeError, .invalidArgument)
            }
        }
        detector.close()
        let image = try ImageTestFixtures.makeOrientedUIImage(orientation: .up)
        XCTAssertThrowsError(try detector.detectSync(image: image)) { XCTAssertEqual($0 as? QrcodeError, .invalidHandle) }
        await expectAsyncError(expected: .invalidHandle, "closed") { try await detector.detect(image: image) }
    }
}
#endif
