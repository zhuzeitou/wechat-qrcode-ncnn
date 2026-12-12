using System;
using System.Buffers;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using UnityEngine;
using ZZT.QRCode.Native;

namespace ZZT.QRCode
{
    /// <summary>
    /// QR Code Detector.
    /// <para>
    /// This class provides methods to detect and decode QR codes from image files, textures or raw pixel data.
    /// It wraps the native C++ implementation.
    /// </para>
    /// </summary>
    public class QrcodeDetector : IDisposable
    {
        /// <summary>
        /// Pixel format definition.
        /// </summary>
        public enum PixelFormat
        {
            /// <summary>Single channel Gray</summary>
            Gray = 0,
            /// <summary>3 channels RGB</summary>
            RGB = 1,
            /// <summary>3 channels BGR</summary>
            BGR = 2,
            /// <summary>4 channels RGBA</summary>
            RGBA = 3,
            /// <summary>4 channels BGRA</summary>
            BGRA = 4,
            /// <summary>4 channels ARGB</summary>
            ARGB = 5,
            /// <summary>4 channels ABGR</summary>
            ABGR = 6
        }

        /// <summary>Controls how asynchronous calls access array inputs.</summary>
        public enum InputOwnership
        {
            /// <summary>Keep the array unchanged until the task finishes.</summary>
            Borrow = 0,
            /// <summary>Copy the image before returning the task, excluding unused row padding.</summary>
            Copy = 1
        }

        private static readonly Dictionary<TextureFormat, PixelFormat> FormatMap = new()
        {
            { TextureFormat.Alpha8, PixelFormat.Gray },
            { TextureFormat.R8, PixelFormat.Gray },
            { TextureFormat.RGB24, PixelFormat.RGB },
            { TextureFormat.RGBA32, PixelFormat.RGBA },
            { TextureFormat.BGRA32, PixelFormat.BGRA },
            { TextureFormat.ARGB32, PixelFormat.ARGB }
        };

        private static int GetBpp(PixelFormat fmt)
        {
            switch (fmt)
            {
                case PixelFormat.Gray: return 1;
                case PixelFormat.RGB: return 3;
                case PixelFormat.BGR: return 3;
                case PixelFormat.RGBA: return 4;
                case PixelFormat.BGRA: return 4;
                case PixelFormat.ARGB: return 4;
                case PixelFormat.ABGR: return 4;
                default: return 0;
            }
        }

        private readonly INativeBridge _bridge;
        private readonly SemaphoreSlim _semaphore;
        private IntPtr _detectorPtr;

        private static readonly SemaphoreSlim GlobalSemaphore = new(Math.Max(1, Environment.ProcessorCount - 1));


        /// <summary>
        /// Creates a new QrcodeDetector instance.
        /// <para>
        /// Initializes the native detector.
        /// </para>
        /// </summary>
        /// <exception cref="QrcodeInitializationException">Native detector creation failed.</exception>
        public QrcodeDetector() : this(DefaultNativeBridge.Instance) { }

        /// <summary>
        /// Creates a new QrcodeDetector instance with logging options.
        /// </summary>
        /// <param name="options">Detector initialization options, or null for defaults.</param>
        /// <exception cref="QrcodeInitializationException">Native detector creation failed or the configured logger is disposed.</exception>
        public QrcodeDetector(QrcodeDetectorOptions options) : this(options, DefaultNativeBridge.Instance) { }

        internal QrcodeDetector(INativeBridge bridge, SemaphoreSlim semaphore = null)
            : this(null, bridge, semaphore) { }

        internal QrcodeDetector(QrcodeDetectorOptions options, INativeBridge bridge, SemaphoreSlim semaphore = null)
        {
            _bridge = bridge ?? throw new ArgumentNullException(nameof(bridge));
            _semaphore = semaphore ?? GlobalSemaphore;

            var logger = options?.Logger;
            var loggerHandle = Bridge.NativeLogger.Null;
            bool borrowed = false;
            if (logger != null)
            {
                if (!logger.TryBorrowNativeHandle(out loggerHandle))
                    throw new QrcodeInitializationException(QrcodeResults.ErrorCode.ErrorInvalidHandle);
                borrowed = true;
            }

            Bridge.NativeDetector detector;
            int error;
            try
            {
                uint logFlags = options != null && options.PropagateToRuntime
                    ? Bridge.DetectorLogFlagPropagateToRuntime
                    : Bridge.DetectorLogFlagNone;
                error = bridge.CreateDetectorWithOptions(loggerHandle, logFlags, out detector);
            }
            finally
            {
                if (borrowed) logger.EndBorrowNativeHandle();
            }

            if (error != 0 || detector.IsNull)
            {
                if (!detector.IsNull) bridge.ReleaseDetector(detector);
                throw new QrcodeInitializationException(error == 0
                    ? QrcodeResults.ErrorCode.ErrorInternal
                    : QrcodeResults.MapErrorCode(error));
            }
            _detectorPtr = detector.RawHandle;
        }

        /// <summary>
        /// Releases the handle once without waiting for tasks. Queued work returns ErrorInvalidHandle;
        /// a decode that acquired the native detector can still finish.
        /// </summary>
        public void Dispose()
        {
            IntPtr ptr = Interlocked.Exchange(ref _detectorPtr, IntPtr.Zero);
            if (ptr != IntPtr.Zero) _bridge.ReleaseDetector(new Bridge.NativeDetector(ptr));
        }

        private bool TryGetLiveDetector(out Bridge.NativeDetector detector)
        {
            detector = new Bridge.NativeDetector(Volatile.Read(ref _detectorPtr));
            return !detector.IsNull;
        }

        private async Task<QrcodeResults> RunAsync(Func<QrcodeResults> decode, byte[] snapshot = null)
        {
            try
            {
                await _semaphore.WaitAsync().ConfigureAwait(false);
                try
                {
                    return await Task.Run(decode).ConfigureAwait(false);
                }
                finally
                {
                    _semaphore.Release();
                }
            }
            finally
            {
                if (snapshot != null) ArrayPool<byte>.Shared.Return(snapshot);
            }
        }

        /// <summary>
        /// Detects and decodes a QR code from an image file path synchronously.
        /// </summary>
        /// <param name="path">The path to the image file.</param>
        /// <returns>The detection results.</returns>
        public QrcodeResults DetectAndDecodeSync(string path)
        {
            if (path == null) return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument);
            if (!TryGetLiveDetector(out var detector))
                return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle);

            int err = _bridge.DetectAndDecodePath(detector, path, out var result);
            return ParseAndRelease(result, err);
        }

        private QrcodeResults ParseAndRelease(Bridge.NativeResult resultPtr, int err)
        {
            try
            {
                return QrcodeResults.Parse(resultPtr, err, _bridge);
            }
            finally
            {
                if (!resultPtr.IsNull)
                {
                    _bridge.ReleaseResult(resultPtr);
                }
            }
        }

        /// <summary>
        /// Detects and decodes a QR code from an image file path asynchronously.
        /// </summary>
        /// <param name="path">The path to the image file.</param>
        /// <returns>A task that represents the asynchronous operation. The task result contains the detection results.</returns>
        public Task<QrcodeResults> DetectAndDecode(string path) => RunAsync(() => DetectAndDecodeSync(path));

        /// <summary>
        /// Detects and decodes a QR code from image file data (byte array) synchronously.
        /// </summary>
        /// <param name="data">The image file data (e.g., JPEG or PNG bytes).</param>
        /// <returns>The detection results.</returns>
        public QrcodeResults DetectAndDecodeSync(byte[] data) => DetectAndDecodeDataInternal(data);

        private QrcodeResults DetectAndDecodeDataInternal(ReadOnlySpan<byte> data)
        {
            if (data.IsEmpty) return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument);
            if (!TryGetLiveDetector(out var detector))
                return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle);

            int err = _bridge.DetectAndDecodeData(detector, data, out var result);
            return ParseAndRelease(result, err);
        }

        /// <summary>Decodes borrowed image data. Keep it unchanged until the task finishes.</summary>
        public Task<QrcodeResults> DetectAndDecode(byte[] data) => DetectAndDecode(data, InputOwnership.Borrow);

        /// <summary>Use Copy to reuse the encoded image buffer immediately after submission.</summary>
        public Task<QrcodeResults> DetectAndDecode(byte[] data, InputOwnership ownership)
        {
            if (ownership == InputOwnership.Borrow) return RunAsync(() => DetectAndDecodeSync(data));
            if (ownership != InputOwnership.Copy || data == null || data.Length == 0)
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            if (!TryGetLiveDetector(out _))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle));

            return DecodeSnapshot(data, data.Length, data.Length, 1, 0, default);
        }

        // A zero pixel width denotes an encoded image, copied as a single row.
        private Task<QrcodeResults> DecodeSnapshot(byte[] source, int rowBytes, int step, int height,
            int width, PixelFormat format)
        {
            int length = checked(rowBytes * height);
            byte[] snapshot = ArrayPool<byte>.Shared.Rent(length);
            if (step == rowBytes)
                Buffer.BlockCopy(source, 0, snapshot, 0, length);
            else
                for (int y = 0; y < height; y++)
                    Buffer.BlockCopy(source, y * step, snapshot, y * rowBytes, rowBytes);

            // The pool can return a larger array. Never pass its unused tail to the decoder.
            return RunAsync(() => width == 0
                ? DetectAndDecodeDataInternal(snapshot.AsSpan(0, length))
                : DetectAndDecodeInternal(snapshot.AsSpan(0, length), format, width, height, 0), snapshot);
        }

        internal static bool ValidatePixelBuffer(int pixelLength, PixelFormat format, int width, int height,
            int stride, out int rowBytes, out int exactStride)
        {
            rowBytes = exactStride = 0;
            if (pixelLength <= 0 || width <= 0 || height <= 0 || stride < 0) return false;

            int bpp = GetBpp(format);
            if (bpp <= 0) return false;

            ulong minRowBytes = (ulong)width * (ulong)bpp;
            if (stride > 0 && (ulong)stride < minRowBytes) return false;

            // The final row need not include padding. Check the full span before narrowing.
            ulong effectiveStride = stride == 0 ? minRowBytes : (ulong)stride;
            ulong expectedPixelBytes = effectiveStride * (ulong)(height - 1) + minRowBytes;
            if ((ulong)pixelLength < expectedPixelBytes) return false;

            rowBytes = (int)minRowBytes;
            exactStride = (int)effectiveStride;
            return true;
        }

        private QrcodeResults DetectAndDecodeInternal(Span<byte> pixels, PixelFormat format, int width,
            int height, int stride, bool flipVertical = false)
        {
            if (!ValidatePixelBuffer(pixels.Length, format, width, height, stride, out int rowBytes, out int exactStride))
            {
                return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument);
            }

            if (!TryGetLiveDetector(out var detector))
                return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle);

            if (flipVertical)
            {
                byte[] rowBuffer = ArrayPool<byte>.Shared.Rent(rowBytes);
                Span<byte> tempRow = rowBuffer.AsSpan(0, rowBytes);

                try
                {
                    for (int y = 0; y < height / 2; y++)
                    {
                        int srcOffset = (height - 1 - y) * exactStride;
                        int dstOffset = y * exactStride;

                        Span<byte> srcRow = pixels.Slice(srcOffset, rowBytes);
                        Span<byte> dstRow = pixels.Slice(dstOffset, rowBytes);

                        srcRow.CopyTo(tempRow);
                        dstRow.CopyTo(srcRow);
                        tempRow.CopyTo(dstRow);
                    }
                }
                finally
                {
                    ArrayPool<byte>.Shared.Return(rowBuffer);
                }
            }

            int err = _bridge.DetectAndDecodePixels(detector, pixels, (int)format, width, height, stride, out var result);
            return ParseAndRelease(result, err);
        }

        /// <summary>
        /// Detects and decodes a QR code from raw pixel data synchronously.
        /// </summary>
        /// <param name="pixels">The raw pixel data.</param>
        /// <param name="format">The pixel format.</param>
        /// <param name="width">The image width.</param>
        /// <param name="height">The image height.</param>
        /// <param name="stride">The image row stride (bytes). If 0, it is automatically calculated based on width and format.</param>
        /// <returns>The detection results.</returns>
        public QrcodeResults DetectAndDecodeSync(byte[] pixels, PixelFormat format, int width, int height,
            int stride)
        {
            if (pixels == null || pixels.Length == 0)
            {
                return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument);
            }

            return DetectAndDecodeInternal(pixels, format, width, height, stride);
        }

        /// <summary>
        /// Decodes borrowed pixels asynchronously. Keep them unchanged until the task finishes.
        /// </summary>
        /// <param name="pixels">The raw pixel data.</param>
        /// <param name="format">The pixel format.</param>
        /// <param name="width">The image width.</param>
        /// <param name="height">The image height.</param>
        /// <param name="stride">The image row stride (bytes). If 0, it is automatically calculated based on width and format.</param>
        /// <returns>A task that represents the asynchronous operation. The task result contains the detection results.</returns>
        public Task<QrcodeResults> DetectAndDecode(byte[] pixels, PixelFormat format, int width, int height,
            int stride) => DetectAndDecode(pixels, format, width, height, stride, InputOwnership.Borrow);

        /// <summary>Use Copy to snapshot active pixels before queueing, without copying row padding.</summary>
        public Task<QrcodeResults> DetectAndDecode(byte[] pixels, PixelFormat format, int width, int height,
            int stride, InputOwnership ownership)
        {
            if (ownership == InputOwnership.Borrow)
                return RunAsync(() => DetectAndDecodeSync(pixels, format, width, height, stride));
            if (ownership != InputOwnership.Copy || pixels == null ||
                !ValidatePixelBuffer(pixels.Length, format, width, height, stride, out int rowBytes, out int step))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            if (!TryGetLiveDetector(out _))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle));

            return DecodeSnapshot(pixels, rowBytes, step, height, width, format);
        }

        private QrcodeResults.ErrorCode GetTextureData(Texture2D texture, out byte[] raw, out Color32[] colors,
            out int width, out int height, out PixelFormat format)
        {
            width = 0;
            height = 0;
            raw = null;
            colors = null;
            format = default;

            if (!texture || !texture.isReadable) return QrcodeResults.ErrorCode.ErrorInvalidArgument;
            if (!TryGetLiveDetector(out _)) return QrcodeResults.ErrorCode.ErrorInvalidHandle;

            width = texture.width;
            height = texture.height;
            if (FormatMap.TryGetValue(texture.format, out format))
            {
                raw = texture.GetRawTextureData();
            }
            else
            {
                colors = texture.GetPixels32();
                format = PixelFormat.RGBA;
            }
            return QrcodeResults.ErrorCode.OK;
        }

        /// <summary>
        /// Detects and decodes a QR code from a Texture2D synchronously.
        /// <para>
        /// The texture must be readable.
        /// </para>
        /// <para>
        /// <b>Must be called from the main thread.</b>
        /// </para>
        /// </summary>
        /// <param name="texture">The Unity Texture2D.</param>
        /// <returns>The detection results.</returns>
        public QrcodeResults DetectAndDecodeSync(Texture2D texture)
        {
            var error = GetTextureData(texture, out var raw, out var colors, out int width, out int height, out var format);
            if (error != QrcodeResults.ErrorCode.OK) return QrcodeResults.FromErrorCode(error);
            return DetectAndDecodeInternal(raw != null ? raw.AsSpan() : MemoryMarshal.AsBytes(colors.AsSpan()),
                format, width, height, 0, true);
        }

        /// <summary>
        /// Call on the main thread. Snapshots the readable texture before scheduling the decode.
        /// </summary>
        public Task<QrcodeResults> DetectAndDecode(Texture2D texture)
        {
            var error = GetTextureData(texture, out var raw, out var colors, out int width, out int height, out var format);
            if (error != QrcodeResults.ErrorCode.OK) return Task.FromResult(QrcodeResults.FromErrorCode(error));
            return RunAsync(() => DetectAndDecodeInternal(raw != null ? raw.AsSpan() : MemoryMarshal.AsBytes(colors.AsSpan()),
                format, width, height, 0, true));
        }
    }
}
