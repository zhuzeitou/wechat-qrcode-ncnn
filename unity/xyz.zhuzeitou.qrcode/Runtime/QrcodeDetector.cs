using System;
using System.Buffers;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using Unity.Collections;
using Unity.Collections.LowLevel.Unsafe;
using UnityEngine;
using ZZT.QRCode.Native;

namespace ZZT.QRCode
{
    internal interface IWebCamFrameSource
    {
        bool IsValid { get; }
        int Width { get; }
        int Height { get; }
        bool DidUpdateThisFrame { get; }
        bool VideoVerticallyMirrored { get; }
        Color32[] GetPixels32(Color32[] colors);
    }

    internal readonly struct WebCamTextureSource : IWebCamFrameSource
    {
        private readonly WebCamTexture _texture;
        internal WebCamTextureSource(WebCamTexture texture) => _texture = texture;
        public bool IsValid => _texture;
        public int Width => _texture.width;
        public int Height => _texture.height;
        public bool DidUpdateThisFrame => _texture.didUpdateThisFrame;
        public bool VideoVerticallyMirrored => _texture.videoVerticallyMirrored;
        public Color32[] GetPixels32(Color32[] colors) => _texture.GetPixels32(colors);
    }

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

        /// <summary>Which row comes first in memory. Result coordinates always start at the top left.</summary>
        public enum RowOrder { TopDown = 0, BottomUp = 1 }

        /// <summary>Controls how asynchronous calls access array inputs.</summary>
        public enum InputOwnership
        {
            /// <summary>Keep the array unchanged until the task finishes.</summary>
            Borrow = 0,
            /// <summary>Copy the image before returning the task, excluding unused row padding.</summary>
            Copy = 1
        }

        internal static bool TryGetFormat(TextureFormat format, out PixelFormat pixels) =>
            FormatMap.TryGetValue(format, out pixels);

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

        internal bool IsDisposed => Volatile.Read(ref _detectorPtr) == IntPtr.Zero;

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

        private QrcodeResults ParseAndRelease(Bridge.NativeResult resultPtr, int err, int originX = 0,
            int originY = 0)
        {
            try
            {
                return QrcodeResults.Parse(resultPtr, err, _bridge, originX, originY);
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
        private Task<QrcodeResults> DecodeSnapshot(ReadOnlySpan<byte> source, int rowBytes, int step, int height,
            int width, PixelFormat format, RowOrder rowOrder = RowOrder.TopDown)
        {
            byte[] snapshot = RentSnapshot(source, rowBytes, step, height, out int length);
            return RunAsync(() => width == 0
                ? DetectAndDecodeDataInternal(snapshot.AsSpan(0, length))
                : DetectAndDecodeInternal(snapshot.AsSpan(0, length), format, width, height, 0, rowOrder), snapshot);
        }

        private Task<QrcodeResults> DecodeRegionSnapshot(ReadOnlySpan<byte> source, PixelFormat format, int step,
            int height, RowOrder rowOrder, QrcodeRegion region)
        {
            byte[] snapshot = RentRegionSnapshot(source, format, height, step, rowOrder, region, out int length);
            return RunAsync(() => DetectAndDecodeInternal(snapshot.AsSpan(0, length), format, region.Width,
                region.Height, 0, rowOrder, region: null, originX: region.X, originY: region.Y), snapshot);
        }

        internal static byte[] RentSnapshot(ReadOnlySpan<byte> source, int rowBytes, int step, int height, out int length)
        {
            length = checked(rowBytes * height);
            byte[] snapshot = ArrayPool<byte>.Shared.Rent(length);
            if (step == rowBytes)
                source.Slice(0, length).CopyTo(snapshot);
            else
                for (int y = 0; y < height; y++)
                    source.Slice(y * step, rowBytes).CopyTo(snapshot.AsSpan(y * rowBytes, rowBytes));
            return snapshot;
        }

        // Copies only the region rows, preserving row order so native can fuse the flip.
        internal static byte[] RentRegionSnapshot(ReadOnlySpan<byte> source, PixelFormat format, int imageHeight,
            int step, RowOrder rowOrder, QrcodeRegion region, out int length)
        {
            int bpp = GetBpp(format);
            int roiRowBytes = checked(region.Width * bpp);
            int columnOffset = checked(region.X * bpp);
            length = checked(roiRowBytes * region.Height);
            int firstRow = rowOrder == RowOrder.BottomUp
                ? imageHeight - region.Y - region.Height
                : region.Y;

            byte[] snapshot = ArrayPool<byte>.Shared.Rent(length);
            for (int y = 0; y < region.Height; y++)
                source.Slice((firstRow + y) * step + columnOffset, roiRowBytes)
                    .CopyTo(snapshot.AsSpan(y * roiRowBytes, roiRowBytes));
            return snapshot;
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

        internal static bool ValidOrder(RowOrder order) => order == RowOrder.TopDown || order == RowOrder.BottomUp;

        internal QrcodeResults DetectAndDecodeInternal(ReadOnlySpan<byte> pixels, PixelFormat format, int width,
            int height, int stride, RowOrder rowOrder = RowOrder.TopDown, QrcodeRegion? region = null,
            int originX = 0, int originY = 0)
        {
            if (!ValidOrder(rowOrder) ||
                !ValidatePixelBuffer(pixels.Length, format, width, height, stride, out _, out _) ||
                (region.HasValue && !region.Value.Fits(width, height)))
                return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument);
            if (!TryGetLiveDetector(out var detector))
                return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle);

            int err;
            Bridge.NativeResult result;
            if (region.HasValue)
            {
                err = _bridge.DetectAndDecodePixels(detector, pixels, (int)format, width, height, stride,
                    (int)rowOrder, region.Value, out result);
                return ParseAndRelease(result, err);
            }

            err = _bridge.DetectAndDecodePixels(detector, pixels, (int)format, width, height, stride,
                (int)rowOrder, out result);
            return ParseAndRelease(result, err, originX, originY);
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
            int stride) => DetectAndDecodeSync(pixels, format, width, height, stride, RowOrder.TopDown);

        public QrcodeResults DetectAndDecodeSync(byte[] pixels, PixelFormat format, int width, int height,
            int stride, RowOrder rowOrder) => DetectAndDecodeInternal(pixels, format, width, height, stride, rowOrder);

        /// <summary>
        /// Detects and decodes only the requested region synchronously. Points use full-image coordinates.
        /// </summary>
        public QrcodeResults DetectAndDecodeSync(byte[] pixels, PixelFormat format, int width, int height,
            int stride, QrcodeRegion region) =>
            DetectAndDecodeSync(pixels, format, width, height, stride, RowOrder.TopDown, region);

        public QrcodeResults DetectAndDecodeSync(byte[] pixels, PixelFormat format, int width, int height,
            int stride, RowOrder rowOrder, QrcodeRegion region) =>
            DetectAndDecodeInternal(pixels, format, width, height, stride, rowOrder, region);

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
            int stride, InputOwnership ownership) =>
            DetectAndDecode(pixels, format, width, height, stride, RowOrder.TopDown, ownership);

        public Task<QrcodeResults> DetectAndDecode(byte[] pixels, PixelFormat format, int width, int height,
            int stride, RowOrder rowOrder, InputOwnership ownership = InputOwnership.Borrow)
        {
            if (ownership == InputOwnership.Borrow)
                return RunAsync(() => DetectAndDecodeSync(pixels, format, width, height, stride, rowOrder));
            if (ownership != InputOwnership.Copy || pixels == null || !ValidOrder(rowOrder) ||
                !ValidatePixelBuffer(pixels.Length, format, width, height, stride, out int rowBytes, out int step))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            if (!TryGetLiveDetector(out _))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle));

            return DecodeSnapshot(pixels, rowBytes, step, height, width, format, rowOrder);
        }

        /// <summary>Decodes only the requested region asynchronously. Borrow keeps the array unchanged
        /// until the task finishes; Copy snapshots only the region before returning.</summary>
        public Task<QrcodeResults> DetectAndDecode(byte[] pixels, PixelFormat format, int width, int height,
            int stride, QrcodeRegion region, InputOwnership ownership = InputOwnership.Borrow) =>
            DetectAndDecode(pixels, format, width, height, stride, RowOrder.TopDown, region, ownership);

        public Task<QrcodeResults> DetectAndDecode(byte[] pixels, PixelFormat format, int width, int height,
            int stride, RowOrder rowOrder, QrcodeRegion region, InputOwnership ownership = InputOwnership.Borrow)
        {
            if (ownership == InputOwnership.Borrow)
                return RunAsync(() => DetectAndDecodeSync(pixels, format, width, height, stride, rowOrder, region));
            if (ownership != InputOwnership.Copy || pixels == null || !ValidOrder(rowOrder) ||
                !ValidatePixelBuffer(pixels.Length, format, width, height, stride, out _, out int step) ||
                !region.Fits(width, height))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            if (!TryGetLiveDetector(out _))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle));

            return DecodeRegionSnapshot(pixels, format, step, height, rowOrder, region);
        }

        // Only consume this view while its Unity owner is valid. Never capture the pointer in a Task.
        internal static unsafe ReadOnlySpan<byte> ReadPixels(NativeArray<byte> pixels)
        {
            if (!pixels.IsCreated || pixels.Length == 0) return default;
            void* ptr = NativeArrayUnsafeUtility.GetUnsafeReadOnlyPtr(pixels);
            return ptr == null ? default : new ReadOnlySpan<byte>(ptr, pixels.Length);
        }

        /// <summary>Reads the NativeArray in place, without taking ownership.</summary>
        public QrcodeResults DetectAndDecodeSync(NativeArray<byte> pixels, PixelFormat format, int width,
            int height, int stride = 0, RowOrder rowOrder = RowOrder.TopDown) =>
            DetectAndDecodeInternal(ReadPixels(pixels), format, width, height, stride, rowOrder);

        /// <summary>Borrows the NativeArray in place and decodes only the requested region.</summary>
        public QrcodeResults DetectAndDecodeSync(NativeArray<byte> pixels, PixelFormat format, int width,
            int height, QrcodeRegion region) =>
            DetectAndDecodeSync(pixels, format, width, height, 0, RowOrder.TopDown, region);

        public QrcodeResults DetectAndDecodeSync(NativeArray<byte> pixels, PixelFormat format, int width,
            int height, int stride, RowOrder rowOrder, QrcodeRegion region) =>
            DetectAndDecodeInternal(ReadPixels(pixels), format, width, height, stride, rowOrder, region);

        /// <summary>Copies active pixels before returning. Only borrow persistent, worker-readable memory
        /// that stays valid and unchanged until completion. Never borrow temporary or texture views.</summary>
        public Task<QrcodeResults> DetectAndDecode(NativeArray<byte> pixels, PixelFormat format, int width,
            int height, int stride = 0, RowOrder rowOrder = RowOrder.TopDown, InputOwnership ownership = InputOwnership.Copy)
        {
            if (!pixels.IsCreated || !ValidOrder(rowOrder) ||
                !ValidatePixelBuffer(pixels.Length, format, width, height, stride, out int row, out int step))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            if (IsDisposed) return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle));
            if (ownership == InputOwnership.Borrow)
                return RunAsync(() => DetectAndDecodeSync(pixels, format, width, height, stride, rowOrder));
            if (ownership != InputOwnership.Copy)
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            var bytes = ReadPixels(pixels);
            if (bytes.IsEmpty) return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            return DecodeSnapshot(bytes, row, step, height, width, format, rowOrder);
        }

        /// <summary>Borrows the NativeArray in place or copies only the region before returning.
        /// Only borrow persistent, worker-readable memory that stays valid until completion.</summary>
        public Task<QrcodeResults> DetectAndDecode(NativeArray<byte> pixels, PixelFormat format, int width,
            int height, QrcodeRegion region, int stride = 0, RowOrder rowOrder = RowOrder.TopDown,
            InputOwnership ownership = InputOwnership.Copy)
        {
            if (!pixels.IsCreated || !ValidOrder(rowOrder) ||
                !ValidatePixelBuffer(pixels.Length, format, width, height, stride, out _, out int step) ||
                !region.Fits(width, height))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            if (IsDisposed)
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidHandle));
            if (ownership == InputOwnership.Borrow)
                return RunAsync(() => DetectAndDecodeSync(pixels, format, width, height, stride, rowOrder, region));
            if (ownership != InputOwnership.Copy)
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));

            var bytes = ReadPixels(pixels);
            if (bytes.IsEmpty)
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            return DecodeRegionSnapshot(bytes, format, step, height, rowOrder, region);
        }

        internal static bool IsTextureAccessError(Exception error) =>
            error is UnityException || error is InvalidOperationException || error is ArgumentException;

        internal QrcodeResults.ErrorCode GetTextureData(Texture2D texture, out NativeArray<byte> raw,
            out Color32[] colors, out PixelFormat format)
        {
            raw = default;
            colors = null;
            format = default;
            if (!texture || !texture.isReadable) return QrcodeResults.ErrorCode.ErrorInvalidArgument;
            if (IsDisposed) return QrcodeResults.ErrorCode.ErrorInvalidHandle;
            try
            {
                if (TryGetFormat(texture.format, out format))
                    raw = texture.GetPixelData<byte>(0);
                else
                {
                    colors = texture.GetPixels32();
                    format = PixelFormat.RGBA;
                }
                return QrcodeResults.ErrorCode.OK;
            }
            catch (Exception e) when (IsTextureAccessError(e))
            {
                return QrcodeResults.ErrorCode.ErrorInvalidArgument;
            }
        }

        /// <summary>Call on the main thread. Borrows readable mip 0 for supported texture formats.</summary>
        public QrcodeResults DetectAndDecodeSync(Texture2D texture)
        {
            var error = GetTextureData(texture, out var raw, out var colors, out var format);
            if (error != QrcodeResults.ErrorCode.OK) return QrcodeResults.FromErrorCode(error);
            return colors == null
                ? DetectAndDecodeSync(raw, format, texture.width, texture.height, 0, RowOrder.BottomUp)
                : DetectAndDecodeInternal(MemoryMarshal.AsBytes(colors.AsSpan()), format, texture.width, texture.height,
                    0, RowOrder.BottomUp);
        }

        /// <summary>Call on the main thread. Snapshots readable mip 0 before scheduling the decode.</summary>
        public Task<QrcodeResults> DetectAndDecode(Texture2D texture)
        {
            var error = GetTextureData(texture, out var raw, out var colors, out var format);
            if (error != QrcodeResults.ErrorCode.OK) return Task.FromResult(QrcodeResults.FromErrorCode(error));
            return colors == null
                ? DetectAndDecode(raw, format, texture.width, texture.height, 0, RowOrder.BottomUp)
                : DecodeColors(colors, texture.width, texture.height, RowOrder.BottomUp);
        }

        /// <summary>Call on the main thread. Borrows readable mip 0 and decodes only the requested region.</summary>
        public QrcodeResults DetectAndDecodeSync(Texture2D texture, QrcodeRegion region)
        {
            if (!texture || !texture.isReadable || !region.Fits(texture.width, texture.height))
                return QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument);
            var error = GetTextureData(texture, out var raw, out var colors, out var format);
            if (error != QrcodeResults.ErrorCode.OK) return QrcodeResults.FromErrorCode(error);
            return colors == null
                ? DetectAndDecodeSync(raw, format, texture.width, texture.height, 0, RowOrder.BottomUp, region)
                : DetectAndDecodeInternal(MemoryMarshal.AsBytes(colors.AsSpan()), format, texture.width,
                    texture.height, 0, RowOrder.BottomUp, region);
        }

        /// <summary>Call on the main thread. Snapshots only the requested region before scheduling the decode.</summary>
        public Task<QrcodeResults> DetectAndDecode(Texture2D texture, QrcodeRegion region)
        {
            if (!texture || !texture.isReadable || !region.Fits(texture.width, texture.height))
                return Task.FromResult(QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInvalidArgument));
            var error = GetTextureData(texture, out var raw, out var colors, out var format);
            if (error != QrcodeResults.ErrorCode.OK) return Task.FromResult(QrcodeResults.FromErrorCode(error));
            return colors == null
                ? DetectAndDecode(raw, format, texture.width, texture.height, region, 0, RowOrder.BottomUp,
                    InputOwnership.Copy)
                : DecodeColors(colors, texture.width, texture.height, RowOrder.BottomUp, region);
        }

        private Task<QrcodeResults> DecodeColors(Color32[] colors, int width, int height, RowOrder order,
            QrcodeRegion? region = null, int originX = 0, int originY = 0) =>
            RunAsync(() => DetectAndDecodeInternal(MemoryMarshal.AsBytes(colors.AsSpan()), PixelFormat.RGBA,
                width, height, 0, order, region, originX, originY));

        internal static bool ValidCameraSize(int width, int height) =>
            width > 0 && height > 0 && (long)width * height <= int.MaxValue / 4;

        private QrcodeResults.ErrorCode ReadCamera(IWebCamFrameSource source, Color32[] buffer,
            out Color32[] pixels, out int width, out int height, out RowOrder order,
            QrcodeRegion? region = null)
        {
            pixels = null;
            width = height = 0;
            order = RowOrder.BottomUp;
            if (source == null || !source.IsValid) return QrcodeResults.ErrorCode.ErrorInvalidArgument;
            width = source.Width;
            height = source.Height;
            if (!ValidCameraSize(width, height) ||
                (region.HasValue && !region.Value.Fits(width, height)) ||
                (buffer != null && buffer.Length < width * height))
                return QrcodeResults.ErrorCode.ErrorInvalidArgument;
            if (IsDisposed) return QrcodeResults.ErrorCode.ErrorInvalidHandle;
            try
            {
                if (source.VideoVerticallyMirrored) order = RowOrder.TopDown;
                pixels = source.GetPixels32(buffer);
                return pixels != null && pixels.Length >= width * height
                    ? QrcodeResults.ErrorCode.OK : QrcodeResults.ErrorCode.ErrorInvalidArgument;
            }
            catch (Exception e) when (IsTextureAccessError(e))
            {
                return QrcodeResults.ErrorCode.ErrorInvalidArgument;
            }
        }

        /// <summary>Read on the main thread. Compensates for vertical mirroring, not preview rotation.</summary>
        public QrcodeResults DetectAndDecodeSync(WebCamTexture texture, Color32[] buffer = null) =>
            DetectAndDecodeSync(new WebCamTextureSource(texture), buffer);

        internal QrcodeResults DetectAndDecodeSync(IWebCamFrameSource source, Color32[] buffer)
        {
            var error = ReadCamera(source, buffer, out var pixels, out int w, out int h, out var order);
            if (error != QrcodeResults.ErrorCode.OK) return QrcodeResults.FromErrorCode(error);
            return DetectAndDecodeInternal(MemoryMarshal.AsBytes(pixels.AsSpan(0, w * h)), PixelFormat.RGBA, w, h, 0, order);
        }

        /// <summary>Read on the main thread and decode only the requested region.</summary>
        public QrcodeResults DetectAndDecodeSync(WebCamTexture texture, QrcodeRegion region, Color32[] buffer = null) =>
            DetectAndDecodeSync(new WebCamTextureSource(texture), region, buffer);

        internal QrcodeResults DetectAndDecodeSync(IWebCamFrameSource source, QrcodeRegion region,
            Color32[] buffer = null)
        {
            var error = ReadCamera(source, buffer, out var pixels, out int w, out int h, out var order, region);
            if (error != QrcodeResults.ErrorCode.OK) return QrcodeResults.FromErrorCode(error);
            return DetectAndDecodeInternal(MemoryMarshal.AsBytes(pixels.AsSpan(0, w * h)), PixelFormat.RGBA,
                w, h, 0, order, region);
        }

        /// <summary>Call on the main thread. The caller can reuse buffer immediately after return.</summary>
        public Task<QrcodeResults> DetectAndDecode(WebCamTexture texture, Color32[] buffer = null) =>
            DetectAndDecode(new WebCamTextureSource(texture), buffer);

        internal Task<QrcodeResults> DetectAndDecode(IWebCamFrameSource source, Color32[] buffer)
        {
            var error = ReadCamera(source, buffer, out var pixels, out int w, out int h, out var order);
            if (error != QrcodeResults.ErrorCode.OK) return Task.FromResult(QrcodeResults.FromErrorCode(error));
            return buffer == null ? DecodeColors(pixels, w, h, order)
                : DecodeSnapshot(MemoryMarshal.AsBytes(pixels.AsSpan(0, w * h)), w * 4, w * 4, h, w, PixelFormat.RGBA, order);
        }

        /// <summary>Read on the main thread and decode only the requested region. The caller can reuse
        /// the supplied buffer immediately after return; without one the frame is owned by the task.</summary>
        public Task<QrcodeResults> DetectAndDecode(WebCamTexture texture, QrcodeRegion region,
            Color32[] buffer = null) => DetectAndDecode(new WebCamTextureSource(texture), region, buffer);

        internal Task<QrcodeResults> DetectAndDecode(IWebCamFrameSource source, QrcodeRegion region,
            Color32[] buffer = null)
        {
            var error = ReadCamera(source, buffer, out var pixels, out int w, out int h, out var order, region);
            if (error != QrcodeResults.ErrorCode.OK) return Task.FromResult(QrcodeResults.FromErrorCode(error));
            return buffer == null
                ? DecodeColors(pixels, w, h, order, region)
                : DecodeRegionSnapshot(MemoryMarshal.AsBytes(pixels.AsSpan(0, w * h)), PixelFormat.RGBA,
                    w * 4, h, order, region);
        }
    }
}
