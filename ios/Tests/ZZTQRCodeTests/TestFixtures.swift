import Foundation
import ZZTQRCode

internal enum TestFixtures {
    static let qrV1Hello: [String] = [
        "#######..#.##.#######",
        "#.....#.#...#.#.....#",
        "#.###.#..#..#.#.###.#",
        "#.###.#.......#.###.#",
        "#.###.#.#..##.#.###.#",
        "#.....#..#.#..#.....#",
        "#######.#.#.#.#######",
        ".....................",
        "#.#.#.#..##.#...#..#.",
        "##..##..##.#.#.#....#",
        "####.#######.###.#...",
        "####.#.#.#.###.#####.",
        "..##.#####.#.###..#.#",
        "........#.#...#...#.#",
        "#######..##.#...#.#..",
        "#.....#..##...#...###",
        "#.###.#.##..#.#.#.#.#",
        "#.###.#....#.#.#.#.#.",
        "#.###.#.####.###..#.#",
        "#.....#...####.###.##",
        "#######.##.#.###..#.#"
    ]

    static let qrV2Test: [String] = [
        "#######.#....#..#.#######",
        "#.....#.#..###..#.#.....#",
        "#.###.#.##..#...#.#.###.#",
        "#.###.#.###.##.#..#.###.#",
        "#.###.#..##.#.#.#.#.###.#",
        "#.....#.###..#..#.#.....#",
        "#######.#.#.#.#.#.#######",
        "..........##..##.........",
        "##..###...#.#.#....#.####",
        "#....#..#....#..#.#.##.##",
        "..#...#..##....##....##..",
        ".#####.#.#..#..#...#.####",
        "#..#.###...#..#.#.###.#..",
        "#.####.####.##..#...#####",
        "...####.##.##..#..###.#..",
        "...#...###.#...#...##.###",
        "###...#..##.#.########...",
        "........##...#..#...#..##",
        "#######..##.....#.#.#.#..",
        "#.....#.##..#.###...#.###",
        "#.###.#.#..#.##.######.##",
        "#.###.#..#..#.#.#####..##",
        "#.###.#..########..#.#.#.",
        "#.....#.#.##.#.....##.##.",
        "#######.###.##.....##..##"
    ]

    static func renderPixels(
        matrix: [String],
        format: QrcodePixelFormat,
        moduleSize: Int = 8,
        quietZone: Int = 4,
        extraStride: Int = 0,
        omitLastRowPadding: Bool = false
    ) -> (data: Data, width: Int, height: Int, stride: Int) {
        let rows = validatedRows(matrix)
        precondition(moduleSize > 0, "moduleSize must be positive.")
        precondition(quietZone >= 0, "quietZone must be non-negative.")
        precondition(extraStride >= 0, "extraStride must be non-negative.")

        let bpp = bytesPerPixel(for: format)
        let totalModules = rows.count + 2 * quietZone
        let width = totalModules * moduleSize
        let height = width
        let minRowBytes = width * bpp
        let stride = minRowBytes + extraStride
        let totalBytes = omitLastRowPadding
            ? (height - 1) * stride + minRowBytes
            : height * stride

        var buffer = [UInt8](repeating: 0xFF, count: totalBytes)
        renderMatrix(
            rows,
            into: &buffer,
            canvasWidth: width,
            canvasHeight: height,
            stride: stride,
            format: format,
            offsetX: 0,
            offsetY: 0,
            moduleSize: moduleSize,
            quietZone: quietZone
        )
        return (Data(buffer), width, height, stride)
    }

    static func renderMultiQrCanvas() -> (data: Data, width: Int, height: Int, stride: Int) {
        let canvasWidth = 1200
        let canvasHeight = 800
        let stride = canvasWidth
        var buffer = [UInt8](repeating: 0xFF, count: canvasWidth * canvasHeight)

        renderMatrix(
            validatedRows(qrV1Hello),
            into: &buffer,
            canvasWidth: canvasWidth,
            canvasHeight: canvasHeight,
            stride: stride,
            format: .gray,
            offsetX: 80,
            offsetY: 200,
            moduleSize: 8,
            quietZone: 4
        )
        renderMatrix(
            validatedRows(qrV2Test),
            into: &buffer,
            canvasWidth: canvasWidth,
            canvasHeight: canvasHeight,
            stride: stride,
            format: .gray,
            offsetX: 650,
            offsetY: 180,
            moduleSize: 8,
            quietZone: 4
        )
        return (Data(buffer), canvasWidth, canvasHeight, stride)
    }

    static func renderPgmData(
        matrix: [String],
        moduleSize: Int = 8,
        quietZone: Int = 4
    ) -> Data {
        let rendered = renderPixels(
            matrix: matrix,
            format: .gray,
            moduleSize: moduleSize,
            quietZone: quietZone
        )
        let header = "P5\n\(rendered.width) \(rendered.height)\n255\n"
        var data = Data(capacity: header.utf8.count + rendered.data.count)
        data.append(contentsOf: header.utf8)
        data.append(rendered.data)
        return data
    }

    static func createBlankPgmData(width: Int, height: Int) -> Data {
        precondition(width > 0 && height > 0, "PGM dimensions must be positive.")
        let pixelCount = width * height
        let header = "P5\n\(width) \(height)\n255\n"
        var data = Data(capacity: header.utf8.count + pixelCount)
        data.append(contentsOf: header.utf8)
        data.append(contentsOf: repeatElement(UInt8(0xFF), count: pixelCount))
        return data
    }

    static func withTemporaryFile<T>(
        data: Data,
        fileName: String,
        _ body: (URL) throws -> T
    ) throws -> T {
        let temp = try createTemporaryFile(data: data, fileName: fileName)
        defer { removeTemporaryDirectory(temp.directory) }
        return try body(temp.file)
    }

    static func withTemporaryFile<T>(
        data: Data,
        fileName: String,
        _ body: (URL) async throws -> T
    ) async throws -> T {
        let temp = try createTemporaryFile(data: data, fileName: fileName)
        defer { removeTemporaryDirectory(temp.directory) }
        return try await body(temp.file)
    }

    private static func validatedRows(_ matrix: [String]) -> [[UInt8]] {
        precondition(!matrix.isEmpty, "QR matrix must be non-empty.")
        let dim = matrix.count
        return matrix.map { row in
            let bytes = Array(row.utf8)
            precondition(bytes.count == dim, "QR matrix must be square.")
            return bytes
        }
    }

    private static func bytesPerPixel(for format: QrcodePixelFormat) -> Int {
        switch format {
        case .gray:
            return 1
        case .rgb, .bgr:
            return 3
        case .rgba, .bgra, .argb, .abgr:
            return 4
        }
    }

    private static func renderMatrix(
        _ rows: [[UInt8]],
        into buffer: inout [UInt8],
        canvasWidth: Int,
        canvasHeight: Int,
        stride: Int,
        format: QrcodePixelFormat,
        offsetX: Int,
        offsetY: Int,
        moduleSize: Int,
        quietZone: Int
    ) {
        let dim = rows.count
        let bpp = bytesPerPixel(for: format)
        let boxSize = (dim + 2 * quietZone) * moduleSize
        let hashByte = UInt8(ascii: "#")

        for ly in 0..<boxSize {
            let y = offsetY + ly
            if y < 0 || y >= canvasHeight { continue }
            let my = ly / moduleSize - quietZone
            let rowOffset = y * stride

            for lx in 0..<boxSize {
                let x = offsetX + lx
                if x < 0 || x >= canvasWidth { continue }
                let mx = lx / moduleSize - quietZone
                let isBlack = mx >= 0 && mx < dim && my >= 0 && my < dim && rows[my][mx] == hashByte
                let value: UInt8 = isBlack ? 0 : 255
                writePixel(into: &buffer, offset: rowOffset + x * bpp, format: format, value: value)
            }
        }
    }

    private static func writePixel(
        into buffer: inout [UInt8],
        offset: Int,
        format: QrcodePixelFormat,
        value: UInt8
    ) {
        switch format {
        case .gray:
            buffer[offset] = value
        case .rgb, .bgr:
            buffer[offset] = value
            buffer[offset + 1] = value
            buffer[offset + 2] = value
        case .argb:
            buffer[offset] = 0xAA
            buffer[offset + 1] = value
            buffer[offset + 2] = value
            buffer[offset + 3] = value
        case .abgr:
            buffer[offset] = 0x55
            buffer[offset + 1] = value
            buffer[offset + 2] = value
            buffer[offset + 3] = value
        case .rgba, .bgra:
            buffer[offset] = value
            buffer[offset + 1] = value
            buffer[offset + 2] = value
            buffer[offset + 3] = 0xFF
        }
    }

    private static func createTemporaryFile(
        data: Data,
        fileName: String
    ) throws -> (directory: URL, file: URL) {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("zzt-qrcode-tests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let fileURL = directory.appendingPathComponent(fileName, isDirectory: false)
        do {
            try data.write(to: fileURL, options: .atomic)
            return (directory, fileURL)
        } catch {
            removeTemporaryDirectory(directory)
            throw error
        }
    }

    private static func removeTemporaryDirectory(_ url: URL) {
        try? FileManager.default.removeItem(at: url)
    }
}
