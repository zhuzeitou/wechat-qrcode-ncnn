import zzt_qrcode

// Registry tokens, never dereferenced in Swift. Detector leases and the result
// parser own their respective releases.
struct NativeDetectorHandle: Hashable, @unchecked Sendable {
    let rawValue: OpaquePointer
}

struct NativeResultHandle: Hashable, @unchecked Sendable {
    let rawValue: OpaquePointer
}

typealias NativeDetection = (status: Int32, result: NativeResultHandle?)

protocol NativeBridge: Sendable {
    func createDetector(logger: NativeLoggerHandle?, propagateToRuntime: Bool) -> (status: Int32, handle: NativeDetectorHandle?)
    func releaseDetector(_ handle: NativeDetectorHandle) -> Int32
    func detectAndDecodeData(_ handle: NativeDetectorHandle, data: UnsafePointer<UInt8>,
                             length: Int32) -> NativeDetection
    func detectAndDecodePath(_ handle: NativeDetectorHandle, path: UnsafePointer<UInt8>) -> NativeDetection
    func detectAndDecodePixels(_ handle: NativeDetectorHandle, pixels: UnsafePointer<UInt8>,
                               format: QrcodePixelFormat, width: Int32, height: Int32, stride: Int32,
                               region: QrcodeRegion?) -> NativeDetection
    func releaseResult(_ handle: NativeResultHandle) -> Int32
    func getResultSize(_ handle: NativeResultHandle) -> (status: Int32, size: Int32)
    func getResultText(_ handle: NativeResultHandle, index: Int32,
                       buffer: UnsafeMutablePointer<UInt8>?, bufferSize: inout Int32) -> Int32
    func getResultPoints(_ handle: NativeResultHandle, index: Int32,
                         buffer: UnsafeMutablePointer<Float>?, bufferSize: inout Int32) -> Int32
}

extension NativeBridge {
    func createDetector() -> (status: Int32, handle: NativeDetectorHandle?) {
        createDetector(logger: nil, propagateToRuntime: false)
    }

    func detectAndDecodePixels(_ handle: NativeDetectorHandle, pixels: UnsafePointer<UInt8>,
                               format: QrcodePixelFormat, width: Int32, height: Int32,
                               stride: Int32) -> NativeDetection {
        detectAndDecodePixels(handle, pixels: pixels, format: format, width: width, height: height,
                              stride: stride, region: nil)
    }
}

struct DefaultNativeBridge: NativeBridge {
    static let shared = DefaultNativeBridge()

    func createDetector(logger: NativeLoggerHandle?, propagateToRuntime: Bool) -> (status: Int32, handle: NativeDetectorHandle?) {
        var raw: OpaquePointer?
        let status: zzt_qrcode_error_t
        if logger == nil && !propagateToRuntime {
            status = zzt_qrcode_create_detector_with_options(nil, &raw)
        } else {
            let flags = propagateToRuntime ? ZZT_QRCODE_DETECTOR_LOG_PROPAGATE_TO_RUNTIME : ZZT_QRCODE_DETECTOR_LOG_NONE
            var options = zzt_qrcode_detector_options_t(
                struct_size: UInt32(MemoryLayout<zzt_qrcode_detector_options_t>.size),
                logger: logger?.rawValue, log_flags: UInt32(flags.rawValue)
            )
            status = zzt_qrcode_create_detector_with_options(&options, &raw)
        }
        return (Int32(status.rawValue), raw.map(NativeDetectorHandle.init))
    }

    func releaseDetector(_ handle: NativeDetectorHandle) -> Int32 {
        Int32(zzt_qrcode_release_detector(handle.rawValue).rawValue)
    }

    func detectAndDecodeData(_ handle: NativeDetectorHandle, data: UnsafePointer<UInt8>,
                             length: Int32) -> NativeDetection {
        var raw: OpaquePointer?
        let status = zzt_qrcode_detect_and_decode_data(handle.rawValue, data, length, &raw)
        return (Int32(status.rawValue), raw.map(NativeResultHandle.init))
    }

    func detectAndDecodePath(_ handle: NativeDetectorHandle, path: UnsafePointer<UInt8>) -> NativeDetection {
        var raw: OpaquePointer?
        let status = zzt_qrcode_detect_and_decode_path_u8(handle.rawValue, path, &raw)
        return (Int32(status.rawValue), raw.map(NativeResultHandle.init))
    }

    func detectAndDecodePixels(_ handle: NativeDetectorHandle, pixels: UnsafePointer<UInt8>,
                               format: QrcodePixelFormat, width: Int32, height: Int32, stride: Int32,
                               region: QrcodeRegion?) -> NativeDetection {
        let nativeFormat: zzt_qrcode_pixel_format_t
        switch format {
        case .gray: nativeFormat = ZZT_QRCODE_PIXEL_GRAY
        case .rgb: nativeFormat = ZZT_QRCODE_PIXEL_RGB
        case .bgr: nativeFormat = ZZT_QRCODE_PIXEL_BGR
        case .rgba: nativeFormat = ZZT_QRCODE_PIXEL_RGBA
        case .bgra: nativeFormat = ZZT_QRCODE_PIXEL_BGRA
        case .argb: nativeFormat = ZZT_QRCODE_PIXEL_ARGB
        case .abgr: nativeFormat = ZZT_QRCODE_PIXEL_ABGR
        }
        var raw: OpaquePointer?
        let status: zzt_qrcode_error_t
        if let region {
            var cRegion = zzt_qrcode_region_t(x: Int32(clamping: region.x), y: Int32(clamping: region.y),
                                              width: Int32(clamping: region.width),
                                              height: Int32(clamping: region.height))
            status = zzt_qrcode_detect_and_decode_pixels_roi(
                handle.rawValue, pixels, nativeFormat, width, height, stride,
                ZZT_QRCODE_ROW_ORDER_TOP_DOWN, &cRegion, &raw)
        } else {
            status = zzt_qrcode_detect_and_decode_pixels(handle.rawValue, pixels, nativeFormat,
                                                         width, height, stride, &raw)
        }
        return (Int32(status.rawValue), raw.map(NativeResultHandle.init))
    }

    func releaseResult(_ handle: NativeResultHandle) -> Int32 {
        Int32(zzt_qrcode_release_result(handle.rawValue).rawValue)
    }

    func getResultSize(_ handle: NativeResultHandle) -> (status: Int32, size: Int32) {
        var size: Int32 = 0
        let status = zzt_qrcode_get_result_size(handle.rawValue, &size)
        return (Int32(status.rawValue), size)
    }

    func getResultText(_ handle: NativeResultHandle, index: Int32,
                       buffer: UnsafeMutablePointer<UInt8>?, bufferSize: inout Int32) -> Int32 {
        guard let buffer else {
            return Int32(zzt_qrcode_get_result_text(handle.rawValue, index, nil, &bufferSize).rawValue)
        }
        return buffer.withMemoryRebound(to: CChar.self, capacity: Int(max(bufferSize, 0))) {
            Int32(zzt_qrcode_get_result_text(handle.rawValue, index, $0, &bufferSize).rawValue)
        }
    }

    func getResultPoints(_ handle: NativeResultHandle, index: Int32,
                         buffer: UnsafeMutablePointer<Float>?, bufferSize: inout Int32) -> Int32 {
        Int32(zzt_qrcode_get_result_points(handle.rawValue, index, buffer, &bufferSize).rawValue)
    }
}
