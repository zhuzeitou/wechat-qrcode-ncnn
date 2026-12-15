using System;
using System.Buffers;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using Unity.Collections;
using UnityEngine;
using static ZZT.QRCode.QrcodeDetector;
using static ZZT.QRCode.QrcodeFrameSubmitResult;

namespace ZZT.QRCode
{
    public enum QrcodeFrameBackpressureStrategy { DropIfBusy, KeepLatest }

    public enum QrcodeFrameSubmitResult
    {
        Accepted, DroppedBusy, DroppedThrottled, DroppedClosed, DroppedUnchanged, RejectedInvalidArgument
    }

    public static class QrcodeFrameSubmitResultExtensions
    {
        public static bool IsAccepted(this QrcodeFrameSubmitResult result) => result == Accepted;
    }

    public sealed class QrcodeFrameProcessorOptions
    {
        public QrcodeFrameBackpressureStrategy BackpressureStrategy { get; set; }
        /// <summary>Maximum rate of accepted submissions; zero disables throttling.</summary>
        public double MaxFps { get; set; }
        public bool DeliverOnMainThread { get; set; }
        public bool SkipUnchangedWebCamFrames { get; set; } = true;
    }

    public readonly struct QrcodeFrameProcessorStats
    {
        public long SubmittedFrames { get; }
        public long AcceptedFrames { get; }
        public long ProcessedFrames { get; }
        public long DroppedFrames { get; }
        public long ReplacedFrames { get; }
        public long FailedFrames { get; }
        public TimeSpan LastProcessingDuration { get; }

        internal QrcodeFrameProcessorStats(long submitted, long accepted, long processed, long dropped,
            long replaced, long failed, TimeSpan duration)
        {
            SubmittedFrames = submitted;
            AcceptedFrames = accepted;
            ProcessedFrames = processed;
            DroppedFrames = dropped;
            ReplacedFrames = replaced;
            FailedFrames = failed;
            LastProcessingDuration = duration;
        }
    }

    /// <summary>
    /// Decodes one frame at a time, optionally retaining the latest waiting frame.
    /// Does not own the detector. Submit Unity textures on the main thread.
    /// Only Accepted transfers release responsibility. Copy calls onRelease before Submit returns;
    /// Borrow calls it after decoding or discard. Keep borrowed bytes unchanged until release.
    /// Release hooks may run on the submitting, decoding or disposing thread.
    /// </summary>
    public sealed class QrcodeFrameProcessor : IDisposable
    {
        private struct Frame
        {
            internal PixelFormat Format;
            internal int Width, Height, Stride;
            internal RowOrder Order;
            internal QrcodeRegion? Region;
            internal int OriginX, OriginY;
            internal byte[] Bytes;
            internal NativeArray<byte> Native;
            internal Color32[] Colors;
            internal int SnapshotLength;
            internal bool Camera;
            internal Action Release;

            internal QrcodeResults Decode(QrcodeDetector detector)
            {
                if (Native.IsCreated)
                    return Region.HasValue
                        ? detector.DetectAndDecodeSync(Native, Format, Width, Height, Stride, Order, Region.Value)
                        : detector.DetectAndDecodeSync(Native, Format, Width, Height, Stride, Order);
                ReadOnlySpan<byte> pixels = Colors != null
                    ? MemoryMarshal.AsBytes(Colors.AsSpan(0, Width * Height))
                    : SnapshotLength > 0 ? Bytes.AsSpan(0, SnapshotLength) : Bytes.AsSpan();
                return detector.DetectAndDecodeInternal(pixels, Format, Width, Height, Stride, Order, Region,
                    OriginX, OriginY);
            }
        }

        private readonly object _gate = new();
        private readonly QrcodeDetector _detector;
        private readonly Action<QrcodeResults> _callback;
        private readonly bool _keepLatest, _skipUnchanged;
        private readonly Func<long> _clock;
        private readonly long _frequency;
        private readonly double _interval;
        private readonly SynchronizationContext _context;
        private readonly Action<Action> _schedule;
        private readonly Action _drain;
        private readonly SendOrPostCallback _deliverPosted;
        private bool _disposed, _preparing, _busy;
        private Frame? _current, _pending;
        private Color32[] _spare, _secondSpare;
        private long _submitted, _accepted, _processed, _dropped, _replaced, _failed;
        private long _lastAdmission, _lastDuration;

        public QrcodeFrameProcessor(QrcodeDetector detector, Action<QrcodeResults> onResult)
            : this(detector, new QrcodeFrameProcessorOptions(), onResult) { }

        public QrcodeFrameProcessor(QrcodeDetector detector, QrcodeFrameProcessorOptions options,
            Action<QrcodeResults> onResult) : this(detector, options, onResult, Stopwatch.GetTimestamp,
            Stopwatch.Frequency, QrcodeLog.MainThreadContext, action => Task.Run(action)) { }

        internal QrcodeFrameProcessor(QrcodeDetector detector, QrcodeFrameProcessorOptions options,
            Action<QrcodeResults> onResult, Func<long> timestampProvider, long timestampFrequency,
            SynchronizationContext mainThreadContext, Action<Action> workerScheduler)
        {
            _detector = detector ?? throw new ArgumentNullException(nameof(detector));
            _callback = onResult ?? throw new ArgumentNullException(nameof(onResult));
            if (options == null) throw new ArgumentNullException(nameof(options));
            if (options.MaxFps < 0 || double.IsInfinity(options.MaxFps) || double.IsNaN(options.MaxFps))
                throw new ArgumentOutOfRangeException(nameof(options.MaxFps));
            _keepLatest = options.BackpressureStrategy == QrcodeFrameBackpressureStrategy.KeepLatest;
            if (!_keepLatest && options.BackpressureStrategy != QrcodeFrameBackpressureStrategy.DropIfBusy)
                throw new ArgumentOutOfRangeException(nameof(options.BackpressureStrategy));
            _skipUnchanged = options.SkipUnchangedWebCamFrames;
            _clock = timestampProvider;
            _frequency = timestampFrequency;
            _interval = options.MaxFps == 0 ? 0 : timestampFrequency / options.MaxFps;
            _context = options.DeliverOnMainThread ? mainThreadContext : null;
            _schedule = workerScheduler;
            _drain = Drain;
            _deliverPosted = result => Deliver((QrcodeResults)result);
        }

        public bool IsDisposed { get { lock (_gate) return _disposed; } }

        public QrcodeFrameProcessorStats GetStats()
        {
            lock (_gate) return new QrcodeFrameProcessorStats(_submitted, _accepted, _processed, _dropped,
                _replaced, _failed, TimeSpan.FromTicks((long)(_lastDuration * (double)TimeSpan.TicksPerSecond / _frequency)));
        }

        private QrcodeFrameSubmitResult Reject(QrcodeFrameSubmitResult reason = RejectedInvalidArgument)
        {
            lock (_gate)
            {
                _submitted++;
                if (reason != RejectedInvalidArgument) _dropped++;
            }
            return reason;
        }

        // Reserve before reading pixels. A concurrent or reentrant producer must not
        // race a snapshot, borrow the same slot, or install a stale frame last.
        private QrcodeFrameSubmitResult Reserve()
        {
            lock (_gate)
            {
                _submitted++;
                QrcodeFrameSubmitResult reason;
                if (_disposed || _detector.IsDisposed) reason = DroppedClosed;
                else if (_interval > 0 && _accepted != 0 && _clock() - _lastAdmission < _interval)
                    reason = DroppedThrottled;
                else if (_preparing || (_busy && !_keepLatest)) reason = DroppedBusy;
                else
                {
                    _preparing = true;
                    return Accepted;
                }
                _dropped++;
                return reason;
            }
        }

        public QrcodeFrameSubmitResult Submit(byte[] pixels, PixelFormat format, int width, int height,
            int stride = 0, RowOrder rowOrder = RowOrder.TopDown, InputOwnership ownership = InputOwnership.Borrow,
            Action onRelease = null) => SubmitPixels(pixels, default, format, width, height, stride, rowOrder, ownership, onRelease);

        /// <summary>Borrow only persistent, worker-readable storage. Texture views must be copied.</summary>
        public QrcodeFrameSubmitResult Submit(NativeArray<byte> pixels, PixelFormat format, int width, int height,
            int stride = 0, RowOrder rowOrder = RowOrder.TopDown, InputOwnership ownership = InputOwnership.Copy,
            Action onRelease = null) => SubmitPixels(null, pixels, format, width, height, stride, rowOrder, ownership, onRelease);

        public QrcodeFrameSubmitResult Submit(byte[] pixels, PixelFormat format, int width, int height,
            int stride, QrcodeRegion region, RowOrder rowOrder = RowOrder.TopDown,
            InputOwnership ownership = InputOwnership.Borrow, Action onRelease = null) =>
            SubmitPixels(pixels, default, format, width, height, stride, rowOrder, ownership, onRelease, region);

        public QrcodeFrameSubmitResult Submit(NativeArray<byte> pixels, PixelFormat format, int width, int height,
            QrcodeRegion region, int stride = 0, RowOrder rowOrder = RowOrder.TopDown,
            InputOwnership ownership = InputOwnership.Copy, Action onRelease = null) =>
            SubmitPixels(null, pixels, format, width, height, stride, rowOrder, ownership, onRelease, region);

        private QrcodeFrameSubmitResult SubmitPixels(byte[] bytes, NativeArray<byte> native, PixelFormat format,
            int width, int height, int stride, RowOrder order, InputOwnership ownership, Action release,
            QrcodeRegion? region = null)
        {
            int length = bytes?.Length ?? (native.IsCreated ? native.Length : 0);
            if (!ValidOrder(order) || (ownership != InputOwnership.Copy && ownership != InputOwnership.Borrow) ||
                !ValidatePixelBuffer(length, format, width, height, stride, out int row, out int step) ||
                (region.HasValue && !region.Value.Fits(width, height))) return Reject();
            var status = Reserve();
            if (status != Accepted) return status;
            var frame = new Frame { Width = width, Height = height, Format = format, Order = order };
            if (ownership == InputOwnership.Borrow)
            {
                frame.Bytes = bytes;
                frame.Native = native;
                frame.Stride = stride;
                frame.Region = region;
                frame.Release = release;
                return Install(frame);
            }
            try
            {
                ReadOnlySpan<byte> source = bytes == null ? ReadPixels(native) : bytes;
                if (source.IsEmpty) return Cancel();
                if (region.HasValue)
                {
                    frame.Bytes = RentRegionSnapshot(source, format, height, step, order, region.Value,
                        out frame.SnapshotLength);
                    frame.Width = region.Value.Width;
                    frame.Height = region.Value.Height;
                    frame.Stride = 0;
                    frame.OriginX = region.Value.X;
                    frame.OriginY = region.Value.Y;
                }
                else
                {
                    frame.Bytes = RentSnapshot(source, row, step, height, out frame.SnapshotLength);
                }
            }
            catch (Exception e) when (IsTextureAccessError(e)) { return Cancel(); }
            catch (OutOfMemoryException) { Cancel(); throw; }
            return Install(frame, release);
        }

        public QrcodeFrameSubmitResult Submit(Texture2D texture) => SubmitTexture(texture, null);

        public QrcodeFrameSubmitResult Submit(Texture2D texture, QrcodeRegion region) =>
            SubmitTexture(texture, region);

        private QrcodeFrameSubmitResult SubmitTexture(Texture2D texture, QrcodeRegion? region)
        {
            if (!texture || !texture.isReadable ||
                (region.HasValue && !region.Value.Fits(texture.width, texture.height))) return Reject();
            var status = Reserve();
            if (status != Accepted) return status;
            var frame = new Frame { Order = RowOrder.BottomUp };
            try
            {
                var error = _detector.GetTextureData(texture, out var raw, out frame.Colors, out frame.Format);
                if (error != QrcodeResults.ErrorCode.OK) return Cancel();
                frame.Width = texture.width;
                frame.Height = texture.height;
                bool usesColors = frame.Colors != null;
                ReadOnlySpan<byte> source = usesColors
                    ? MemoryMarshal.AsBytes(frame.Colors.AsSpan())
                    : ReadPixels(raw);
                if (!ValidatePixelBuffer(source.Length, frame.Format, frame.Width, frame.Height, 0,
                    out int row, out int step)) return Cancel();
                if (region.HasValue)
                {
                    frame.Bytes = RentRegionSnapshot(source, frame.Format, frame.Height, step,
                        RowOrder.BottomUp, region.Value, out frame.SnapshotLength);
                    frame.Colors = null;
                    frame.Width = region.Value.Width;
                    frame.Height = region.Value.Height;
                    frame.OriginX = region.Value.X;
                    frame.OriginY = region.Value.Y;
                }
                else if (!usesColors)
                {
                    frame.Bytes = RentSnapshot(source, row, step, frame.Height, out frame.SnapshotLength);
                }
            }
            catch (Exception e) when (IsTextureAccessError(e)) { return Cancel(); }
            catch (OutOfMemoryException) { Cancel(); throw; }
            return Install(frame);
        }

        public QrcodeFrameSubmitResult Submit(WebCamTexture texture) => SubmitCamera(new WebCamTextureSource(texture));
        internal QrcodeFrameSubmitResult Submit(IWebCamFrameSource source) => source == null ? Reject() : SubmitCamera(source);

        public QrcodeFrameSubmitResult Submit(WebCamTexture texture, QrcodeRegion region) =>
            SubmitCamera(new WebCamTextureSource(texture), region);

        internal QrcodeFrameSubmitResult Submit(IWebCamFrameSource source, QrcodeRegion region) =>
            source == null ? Reject() : SubmitCamera(source, region);

        private QrcodeFrameSubmitResult SubmitCamera<T>(T source, QrcodeRegion? region = null)
            where T : IWebCamFrameSource
        {
            if (!source.IsValid) return Reject();
            int width = source.Width, height = source.Height;
            if (!ValidCameraSize(width, height) ||
                (region.HasValue && !region.Value.Fits(width, height))) return Reject();
            if (_skipUnchanged && !source.DidUpdateThisFrame) return Reject(DroppedUnchanged);
            var status = Reserve();
            if (status != Accepted) return status;
            Color32[] slot;
            lock (_gate)
            {
                // When both slots are occupied, reclaim only the waiting one.
                // Never allow the drain loop to touch it during GetPixels32.
                if (_pending is Frame waiting && waiting.Camera)
                {
                    slot = waiting.Colors;
                    _pending = null;
                    _replaced++;
                }
                else
                {
                    slot = _spare;
                    _spare = _secondSpare;
                    _secondSpare = null;
                }
            }
            var frame = new Frame
            {
                Width = width,
                Height = height,
                Format = PixelFormat.RGBA,
                Camera = true,
                Region = region
            };
            try
            {
                int count = width * height;
                if (slot == null || slot.Length < count) slot = new Color32[count];
                frame.Order = source.VideoVerticallyMirrored ? RowOrder.TopDown : RowOrder.BottomUp;
                frame.Colors = source.GetPixels32(slot);
                if (frame.Colors == null || frame.Colors.Length < count) return Cancel(slot);
            }
            catch (Exception e) when (IsTextureAccessError(e)) { return Cancel(slot); }
            catch (OutOfMemoryException) { Cancel(slot); throw; }
            return Install(frame);
        }

        private QrcodeFrameSubmitResult Cancel(Color32[] slot = null)
        {
            lock (_gate)
            {
                _preparing = false;
                if (slot != null) RecycleLocked(slot);
                if (!_disposed && !_detector.IsDisposed) return RejectedInvalidArgument;
                _dropped++;
                return DroppedClosed;
            }
        }

        private QrcodeFrameSubmitResult Install(Frame frame, Action copied = null)
        {
            bool start = false, closed;
            Frame? replaced = null;
            lock (_gate)
            {
                _preparing = false;
                closed = _disposed || _detector.IsDisposed;
                if (closed) _dropped++;
                else
                {
                    _accepted++;
                    _lastAdmission = _clock();
                    if (_busy)
                    {
                        replaced = _pending;
                        if (replaced.HasValue) _replaced++;
                        _pending = frame;
                    }
                    else
                    {
                        _busy = start = true;
                        _current = frame;
                    }
                }
            }
            if (closed)
            {
                frame.Release = null; // Ownership never transferred.
                Release(frame);
                return DroppedClosed;
            }
            InvokeRelease(copied);
            if (replaced.HasValue) Release(replaced.Value);
            if (start) _schedule(_drain);
            return Accepted;
        }

        private void RecycleLocked(Color32[] colors)
        {
            if (_disposed) return;
            _secondSpare = _spare;
            _spare = colors;
        }

        private static void InvokeRelease(Action release)
        {
            try { release?.Invoke(); }
            catch (Exception) { /* A user hook must not strand the next frame. */ }
        }

        private void Release(Frame frame)
        {
            if (frame.SnapshotLength > 0) ArrayPool<byte>.Shared.Return(frame.Bytes);
            if (frame.Camera) lock (_gate) RecycleLocked(frame.Colors);
            InvokeRelease(frame.Release);
        }

        private void Drain()
        {
            while (true)
            {
                Frame frame;
                lock (_gate)
                {
                    if (!_current.HasValue) return;
                    frame = _current.Value;
                    _current = null;
                }
                long start = _clock();
                QrcodeResults result;
                long elapsed;
                try { result = frame.Decode(_detector); }
                catch (OutOfMemoryException) { result = QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorOutOfMemory); }
                catch (Exception) { result = QrcodeResults.FromErrorCode(QrcodeResults.ErrorCode.ErrorInternal); }
                finally
                {
                    elapsed = _clock() - start;
                    Release(frame);
                }
                bool more;
                lock (_gate)
                {
                    _processed++;
                    _lastDuration = elapsed;
                    if (result.Error != QrcodeResults.ErrorCode.OK) _failed++;
                    _current = _pending;
                    _pending = null;
                    _busy = more = _current.HasValue;
                    if (_disposed) return;
                }
                if (_context == null || Thread.CurrentThread.ManagedThreadId == QrcodeLog.MainThreadId) Deliver(result);
                else
                {
                    try { _context.Post(_deliverPosted, result); }
                    catch (Exception) { /* The Unity context may already be shutting down. */ }
                }
                if (!more) return;
            }
        }

        private void Deliver(QrcodeResults result)
        {
            if (IsDisposed) return;
            try { _callback(result); }
            catch (Exception) { /* Isolate application callbacks from the drain loop. */ }
        }

        /// <summary>Discards waiting frames without blocking or disposing the borrowed detector.</summary>
        public void Dispose()
        {
            Frame? current, pending;
            lock (_gate)
            {
                if (_disposed) return;
                _disposed = true;
                current = _current;
                pending = _pending;
                _current = _pending = null;
                _spare = _secondSpare = null;
            }
            if (current.HasValue) Release(current.Value);
            if (pending.HasValue) Release(pending.Value);
        }
    }
}
