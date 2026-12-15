using System;
using System.Collections.Generic;
using System.Text;
using System.Threading;
using UnityEngine;
using ZZT.QRCode.Native;

namespace ZZT.QRCode.Tests
{
    internal static class QrcodeTestFixtures
    {
        internal static readonly string[] QrV1Hello =
        {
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
        };

        internal static readonly string[] QrV2Test =
        {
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
        };

        internal static byte[] RenderQrPixels(
            string[] matrix,
            QrcodeDetector.PixelFormat format,
            int moduleSize = 8,
            int quietZone = 4,
            int extraStride = 0,
            bool omitLastRowPadding = false,
            bool flipVertical = false)
        {
            if (matrix == null || matrix.Length == 0)
            {
                throw new ArgumentException("QR matrix must be non-empty.", nameof(matrix));
            }

            if (moduleSize <= 0)
            {
                throw new ArgumentOutOfRangeException(nameof(moduleSize));
            }

            if (quietZone < 0)
            {
                throw new ArgumentOutOfRangeException(nameof(quietZone));
            }

            if (extraStride < 0)
            {
                throw new ArgumentOutOfRangeException(nameof(extraStride));
            }

            int dim = matrix.Length;
            for (int i = 0; i < dim; i++)
            {
                if (matrix[i] == null || matrix[i].Length != dim)
                {
                    throw new ArgumentException("QR matrix must be square.", nameof(matrix));
                }
            }

            int bpp = GetBytesPerPixel(format);
            int totalModules = checked(dim + 2 * quietZone);
            int width = checked(totalModules * moduleSize);
            int height = width;
            int minRowBytes = checked(width * bpp);
            int stride = checked(minRowBytes + extraStride);
            int totalBytes = omitLastRowPadding
                ? checked((height - 1) * stride + minRowBytes)
                : checked(height * stride);

            byte[] buffer = new byte[totalBytes];
            for (int i = 0; i < buffer.Length; i++)
            {
                buffer[i] = 0xFF;
            }

            for (int y = 0; y < height; y++)
            {
                int my = y / moduleSize - quietZone;
                int destY = flipVertical ? (height - 1 - y) : y;
                int rowOffset = destY * stride;

                for (int x = 0; x < width; x++)
                {
                    int mx = x / moduleSize - quietZone;
                    bool black = mx >= 0 && mx < dim && my >= 0 && my < dim && matrix[my][mx] == '#';
                    byte v = black ? (byte)0 : (byte)255;
                    WritePixel(buffer, rowOffset + x * bpp, format, v);
                }
            }

            return buffer;
        }

        internal static byte[] RenderQrOnCanvas(
            string[] matrix,
            QrcodeDetector.PixelFormat format,
            int width,
            int height,
            int offsetX,
            int offsetY,
            int moduleSize = 8,
            int quietZone = 4,
            bool bottomUp = false)
        {
            if (matrix == null || matrix.Length == 0)
            {
                throw new ArgumentException("QR matrix must be non-empty.", nameof(matrix));
            }

            if (width <= 0) throw new ArgumentOutOfRangeException(nameof(width));
            if (height <= 0) throw new ArgumentOutOfRangeException(nameof(height));
            if (offsetX < 0) throw new ArgumentOutOfRangeException(nameof(offsetX));
            if (offsetY < 0) throw new ArgumentOutOfRangeException(nameof(offsetY));
            if (moduleSize <= 0) throw new ArgumentOutOfRangeException(nameof(moduleSize));
            if (quietZone < 0) throw new ArgumentOutOfRangeException(nameof(quietZone));

            int dim = matrix.Length;
            for (int i = 0; i < dim; i++)
            {
                if (matrix[i] == null || matrix[i].Length != dim)
                {
                    throw new ArgumentException("QR matrix must be square.", nameof(matrix));
                }
            }

            byte[] buffer = CreateWhiteCanvas(format, width, height);
            DrawQrOnCanvas(buffer, matrix, format, width, height, offsetX, offsetY, moduleSize, quietZone,
                bottomUp);
            return buffer;
        }

        internal static byte[] RenderQrPairOnCanvas(
            string[] first,
            int firstX,
            int firstY,
            string[] second,
            int secondX,
            int secondY,
            QrcodeDetector.PixelFormat format,
            int width,
            int height,
            int moduleSize = 8,
            int quietZone = 4,
            bool bottomUp = false)
        {
            byte[] buffer = CreateWhiteCanvas(format, width, height);
            DrawQrOnCanvas(buffer, first, format, width, height, firstX, firstY, moduleSize, quietZone, bottomUp);
            DrawQrOnCanvas(buffer, second, format, width, height, secondX, secondY, moduleSize, quietZone, bottomUp);
            return buffer;
        }

        internal static QrcodeResults.QrcodeResult FindByText(QrcodeResults results, string text)
        {
            if (results == null)
            {
                return null;
            }

            for (int i = 0; i < results.Results.Length; i++)
            {
                if (results.Results[i].Text == text)
                {
                    return results.Results[i];
                }
            }

            return null;
        }

        private static byte[] CreateWhiteCanvas(QrcodeDetector.PixelFormat format, int width, int height)
        {
            if (width <= 0)
            {
                throw new ArgumentOutOfRangeException(nameof(width));
            }

            if (height <= 0)
            {
                throw new ArgumentOutOfRangeException(nameof(height));
            }

            int bpp = GetBytesPerPixel(format);
            byte[] buffer = new byte[checked(width * height * bpp)];
            for (int i = 0; i < buffer.Length; i++)
            {
                buffer[i] = 0xFF;
            }

            return buffer;
        }

        private static void DrawQrOnCanvas(byte[] buffer, string[] matrix, QrcodeDetector.PixelFormat format,
            int width, int height, int offsetX, int offsetY, int moduleSize, int quietZone, bool bottomUp)
        {
            if (matrix == null || matrix.Length == 0)
            {
                throw new ArgumentException("QR matrix must be non-empty.", nameof(matrix));
            }

            if (moduleSize <= 0)
            {
                throw new ArgumentOutOfRangeException(nameof(moduleSize));
            }

            if (quietZone < 0)
            {
                throw new ArgumentOutOfRangeException(nameof(quietZone));
            }

            if (offsetX < 0)
            {
                throw new ArgumentOutOfRangeException(nameof(offsetX));
            }

            if (offsetY < 0)
            {
                throw new ArgumentOutOfRangeException(nameof(offsetY));
            }

            int dim = matrix.Length;
            for (int i = 0; i < dim; i++)
            {
                if (matrix[i] == null || matrix[i].Length != dim)
                {
                    throw new ArgumentException("QR matrix must be square.", nameof(matrix));
                }
            }

            int bpp = GetBytesPerPixel(format);
            int blockSize = checked((dim + 2 * quietZone) * moduleSize);
            if (offsetX + blockSize > width || offsetY + blockSize > height)
            {
                throw new ArgumentException("QR code does not fit on the canvas.", nameof(matrix));
            }

            for (int y = 0; y < blockSize; y++)
            {
                int my = y / moduleSize - quietZone;
                int logicalY = offsetY + y;
                int destY = bottomUp ? height - 1 - logicalY : logicalY;
                int rowOffset = destY * width * bpp;

                for (int x = 0; x < blockSize; x++)
                {
                    int mx = x / moduleSize - quietZone;
                    bool black = mx >= 0 && mx < dim && my >= 0 && my < dim && matrix[my][mx] == '#';
                    WritePixel(buffer, rowOffset + (offsetX + x) * bpp, format, black ? (byte)0 : (byte)255);
                }
            }
        }

        internal static Color32[] RenderQrColor32(
            string[] matrix,
            int width,
            int height,
            int offsetX,
            int offsetY,
            int moduleSize = 4,
            int quietZone = 4,
            bool bottomUp = true)
        {
            byte[] rgba = RenderQrOnCanvas(matrix, QrcodeDetector.PixelFormat.RGBA, width, height,
                offsetX, offsetY, moduleSize, quietZone, bottomUp);
            var colors = new Color32[checked(width * height)];
            for (int i = 0; i < colors.Length; i++)
            {
                int offset = i * 4;
                colors[i] = new Color32(rgba[offset], rgba[offset + 1], rgba[offset + 2], rgba[offset + 3]);
            }

            return colors;
        }

        internal static byte[] RenderQrPgmBytes(string[] matrix, int moduleSize = 8, int quietZone = 4)
        {
            byte[] pixels = RenderQrPixels(matrix, QrcodeDetector.PixelFormat.Gray, moduleSize, quietZone);
            int side = checked((matrix.Length + 2 * quietZone) * moduleSize);
            byte[] header = Encoding.ASCII.GetBytes($"P5\n{side} {side}\n255\n");
            byte[] pgm = new byte[checked(header.Length + pixels.Length)];
            Buffer.BlockCopy(header, 0, pgm, 0, header.Length);
            Buffer.BlockCopy(pixels, 0, pgm, header.Length, pixels.Length);
            return pgm;
        }

        internal static byte[] CreateBlankPgmBytes(int w, int h)
        {
            if (w <= 0)
            {
                throw new ArgumentOutOfRangeException(nameof(w));
            }

            if (h <= 0)
            {
                throw new ArgumentOutOfRangeException(nameof(h));
            }

            int pixelCount = checked(w * h);
            byte[] header = Encoding.ASCII.GetBytes($"P5\n{w} {h}\n255\n");
            byte[] pgm = new byte[checked(header.Length + pixelCount)];
            Buffer.BlockCopy(header, 0, pgm, 0, header.Length);
            for (int i = header.Length; i < pgm.Length; i++)
            {
                pgm[i] = 0xFF;
            }

            return pgm;
        }

        private static int GetBytesPerPixel(QrcodeDetector.PixelFormat format)
        {
            switch (format)
            {
                case QrcodeDetector.PixelFormat.Gray:
                    return 1;
                case QrcodeDetector.PixelFormat.RGB:
                case QrcodeDetector.PixelFormat.BGR:
                    return 3;
                case QrcodeDetector.PixelFormat.RGBA:
                case QrcodeDetector.PixelFormat.BGRA:
                case QrcodeDetector.PixelFormat.ARGB:
                case QrcodeDetector.PixelFormat.ABGR:
                    return 4;
                default:
                    throw new ArgumentOutOfRangeException(nameof(format), format, "Unsupported pixel format.");
            }
        }

        private static void WritePixel(byte[] buffer, int offset, QrcodeDetector.PixelFormat format, byte value)
        {
            switch (format)
            {
                case QrcodeDetector.PixelFormat.Gray:
                    buffer[offset] = value;
                    break;
                case QrcodeDetector.PixelFormat.RGB:
                case QrcodeDetector.PixelFormat.BGR:
                    buffer[offset] = value;
                    buffer[offset + 1] = value;
                    buffer[offset + 2] = value;
                    break;
                case QrcodeDetector.PixelFormat.ARGB:
                    buffer[offset] = 0xAA;
                    buffer[offset + 1] = value;
                    buffer[offset + 2] = value;
                    buffer[offset + 3] = value;
                    break;
                case QrcodeDetector.PixelFormat.ABGR:
                    buffer[offset] = 0x55;
                    buffer[offset + 1] = value;
                    buffer[offset + 2] = value;
                    buffer[offset + 3] = value;
                    break;
                case QrcodeDetector.PixelFormat.RGBA:
                case QrcodeDetector.PixelFormat.BGRA:
                    buffer[offset] = value;
                    buffer[offset + 1] = value;
                    buffer[offset + 2] = value;
                    buffer[offset + 3] = 0xFF;
                    break;
                default:
                    throw new ArgumentOutOfRangeException(nameof(format), format, "Unsupported pixel format.");
            }
        }
    }

    /// <summary>
    /// Reusable fake WebCamTexture frame source shared by detector and frame processor tests.
    /// </summary>
    internal sealed class FakeWebCamFrameSource : IWebCamFrameSource
    {
        public bool IsValid { get; set; } = true;
        public int Width { get; set; }
        public int Height { get; set; }
        public bool DidUpdateThisFrame { get; set; } = true;
        public bool VideoVerticallyMirrored { get; set; }
        public Color32[] Frame { get; set; } = Array.Empty<Color32>();

        public int GetPixels32CallCount { get; private set; }
        public Color32[] LastBuffer { get; private set; }
        public List<Color32[]> Buffers { get; } = new();

        public Color32[] GetPixels32(Color32[] colors)
        {
            GetPixels32CallCount++;
            LastBuffer = colors;
            if (colors == null)
            {
                return Frame == null ? Array.Empty<Color32>() : (Color32[])Frame.Clone();
            }

            Buffers.Add(colors);
            int count = Math.Min(Frame?.Length ?? 0, colors.Length);
            if (count > 0) Array.Copy(Frame, colors, count);
            return colors;
        }

        public void ResetTracking()
        {
            GetPixels32CallCount = 0;
            LastBuffer = null;
            Buffers.Clear();
        }
    }

    internal sealed class FakeNativeBridge : INativeBridge
    {
        internal Bridge.NativeDetector DetectorHandle = new Bridge.NativeDetector(new IntPtr(101));
        internal Bridge.NativeResult ResultHandle = new Bridge.NativeResult(new IntPtr(202));
        internal Bridge.NativeLogger LoggerHandle = new Bridge.NativeLogger(new IntPtr(303));

        internal int Size = 1;
        internal int SizeError;
        internal int TextError;
        internal int PointsError;
        internal string Text = string.Empty;
        internal float[] Points = Array.Empty<float>();

        internal int ReleasedResults;
        internal int ReleasedDetectors;
        internal int DecodeCalls;
        internal int CreatedDetectors;
        internal int CreatedLoggers;
        internal int ReleasedLoggers;
        internal int AddLoggerSinkCalls;
        internal int RemoveLoggerSinkCalls;
        internal int SetLoggerSinkLevelCalls;
        internal Bridge.NativeLogger LastCreateDetectorLogger;
        internal uint LastCreateDetectorLogFlags;
        internal bool UsedReleasedLogger;

        internal Action OnDecode { get; set; }
        internal Action<Bridge.NativeLogger, uint> OnCreateDetector { get; set; }
        internal Action<Bridge.NativeLogger> OnReleaseLogger { get; set; }
        internal byte[] LastData;
        internal byte[] LastPixels;
        internal int LastStride;
        internal int LastRowOrder;
        internal QrcodeRegion? LastRegion;

        internal int CreateError;
        internal int CreateLoggerError;
        internal int ReleaseLoggerError;
        internal int AddLoggerSinkError;
        internal int RemoveLoggerSinkError;
        internal int SetLoggerSinkLevelError;

        private readonly object _loggerGate = new();
        private readonly HashSet<IntPtr> _releasedLoggerHandles = new();
        private readonly Dictionary<(IntPtr Logger, ulong SinkId), Bridge.NativeLogSinkOptions> _loggerSinks = new();
        private ulong _nextLoggerSinkId = 1;

        public int CreateDetectorWithOptions(Bridge.NativeLogger logger, uint logFlags, out Bridge.NativeDetector detector)
        {
            bool IsLoggerReleased()
            {
                if (logger.IsNull) return false;
                lock (_loggerGate) return _releasedLoggerHandles.Contains(logger.RawHandle);
            }

            if (IsLoggerReleased()) UsedReleasedLogger = true;
            OnCreateDetector?.Invoke(logger, logFlags);
            if (IsLoggerReleased()) UsedReleasedLogger = true;

            Interlocked.Increment(ref CreatedDetectors);
            lock (_loggerGate)
            {
                LastCreateDetectorLogger = logger;
                LastCreateDetectorLogFlags = logFlags;
            }
            detector = DetectorHandle;
            return CreateError;
        }

        public int ReleaseDetector(Bridge.NativeDetector detector)
        {
            Interlocked.Increment(ref ReleasedDetectors);
            return 0;
        }

        public int CreateLogger(out Bridge.NativeLogger outLogger)
        {
            Interlocked.Increment(ref CreatedLoggers);
            lock (_loggerGate)
            {
                outLogger = LoggerHandle;
                if (CreateLoggerError == 0 && !outLogger.IsNull)
                    _releasedLoggerHandles.Remove(outLogger.RawHandle);
            }
            return CreateLoggerError;
        }

        public int ReleaseLogger(Bridge.NativeLogger logger)
        {
            OnReleaseLogger?.Invoke(logger);
            Interlocked.Increment(ref ReleasedLoggers);
            if (!logger.IsNull)
            {
                lock (_loggerGate) _releasedLoggerHandles.Add(logger.RawHandle);
            }
            return ReleaseLoggerError;
        }

        public int AddLoggerLogSink(Bridge.NativeLogger logger, ref Bridge.NativeLogSinkOptions options, out ulong sinkId)
        {
            Interlocked.Increment(ref AddLoggerSinkCalls);
            if (AddLoggerSinkError != 0)
            {
                sinkId = 0;
                return AddLoggerSinkError;
            }

            lock (_loggerGate)
            {
                if (logger.IsNull || _releasedLoggerHandles.Contains(logger.RawHandle))
                {
                    sinkId = 0;
                    return (int)QrcodeResults.ErrorCode.ErrorInvalidHandle;
                }

                sinkId = _nextLoggerSinkId++;
                _loggerSinks[(logger.RawHandle, sinkId)] = options;
            }
            return 0;
        }

        public int RemoveLoggerLogSink(Bridge.NativeLogger logger, ulong sinkId)
        {
            Interlocked.Increment(ref RemoveLoggerSinkCalls);
            if (RemoveLoggerSinkError != 0) return RemoveLoggerSinkError;

            Bridge.NativeLogSinkOptions options;
            lock (_loggerGate)
            {
                if (!_loggerSinks.TryGetValue((logger.RawHandle, sinkId), out options))
                    return (int)QrcodeResults.ErrorCode.ErrorInvalidHandle;
                _loggerSinks.Remove((logger.RawHandle, sinkId));
            }
            options.destroy_user_data?.Invoke(options.user_data);
            return 0;
        }

        public int SetLoggerLogSinkLevel(Bridge.NativeLogger logger, ulong sinkId, int minLevel)
        {
            Interlocked.Increment(ref SetLoggerSinkLevelCalls);
            if (SetLoggerSinkLevelError != 0) return SetLoggerSinkLevelError;

            lock (_loggerGate)
            {
                if (!_loggerSinks.TryGetValue((logger.RawHandle, sinkId), out var options))
                    return (int)QrcodeResults.ErrorCode.ErrorInvalidHandle;
                options.min_level = minLevel;
                _loggerSinks[(logger.RawHandle, sinkId)] = options;
            }
            return 0;
        }

        public int DetectAndDecodeData(Bridge.NativeDetector detector, ReadOnlySpan<byte> data,
            out Bridge.NativeResult result)
        {
            BeginDecode(out result);
            LastData = data.ToArray();
            return 0;
        }

        public int DetectAndDecodePath(Bridge.NativeDetector detector, string path, out Bridge.NativeResult result)
        {
            BeginDecode(out result);
            return 0;
        }

        public int DetectAndDecodePixels(Bridge.NativeDetector detector, ReadOnlySpan<byte> pixels, int format,
            int width, int height, int stride, int rowOrder, out Bridge.NativeResult result)
        {
            BeginDecode(out result);
            LastPixels = pixels.ToArray();
            LastStride = stride;
            LastRowOrder = rowOrder;
            LastRegion = null;
            return 0;
        }

        public int DetectAndDecodePixels(Bridge.NativeDetector detector, ReadOnlySpan<byte> pixels, int format,
            int width, int height, int stride, int rowOrder, in QrcodeRegion region,
            out Bridge.NativeResult result)
        {
            BeginDecode(out result);
            LastPixels = pixels.ToArray();
            LastStride = stride;
            LastRowOrder = rowOrder;
            LastRegion = region;
            return 0;
        }

        private void BeginDecode(out Bridge.NativeResult result)
        {
            Interlocked.Increment(ref DecodeCalls);
            OnDecode?.Invoke();
            result = ResultHandle;
        }

        public int ReleaseResult(Bridge.NativeResult result)
        {
            Interlocked.Increment(ref ReleasedResults);
            return 0;
        }

        public int GetResultSize(Bridge.NativeResult result, ref int size)
        {
            if (SizeError != 0)
            {
                size = 0;
                return SizeError;
            }

            size = Size;
            return 0;
        }

        public int GetResultText(Bridge.NativeResult result, int index, byte[] buf, ref int bufLen)
        {
            if (TextError != 0)
            {
                bufLen = 0;
                return TextError;
            }

            if (index < 0 || index >= Size)
            {
                bufLen = 0;
                return (int)QrcodeResults.ErrorCode.ErrorInvalidIndex;
            }

            byte[] utf8 = Encoding.UTF8.GetBytes(Text ?? string.Empty);
            int required = checked(utf8.Length + 1);
            if (buf != null)
            {
                if (bufLen < required || buf.Length < required)
                {
                    bufLen = required;
                    return (int)QrcodeResults.ErrorCode.ErrorBufferTooSmall;
                }

                Buffer.BlockCopy(utf8, 0, buf, 0, utf8.Length);
                buf[utf8.Length] = 0;
            }

            bufLen = required;
            return 0;
        }

        public int GetResultPoints(Bridge.NativeResult result, int index, float[] pts, ref int ptsLen)
        {
            if (PointsError != 0)
            {
                ptsLen = 0;
                return PointsError;
            }

            if (index < 0 || index >= Size)
            {
                ptsLen = 0;
                return (int)QrcodeResults.ErrorCode.ErrorInvalidIndex;
            }

            float[] source = Points ?? Array.Empty<float>();
            int required = source.Length;
            if (pts != null)
            {
                if (ptsLen < required || pts.Length < required)
                {
                    ptsLen = required;
                    return (int)QrcodeResults.ErrorCode.ErrorBufferTooSmall;
                }

                if (required > 0)
                {
                    Array.Copy(source, 0, pts, 0, required);
                }
            }

            ptsLen = required;
            return 0;
        }
    }
}
