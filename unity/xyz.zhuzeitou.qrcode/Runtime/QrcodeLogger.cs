using System;
using ZZT.QRCode.Native;
using Level = ZZT.QRCode.QrcodeLog.LogLevel;
using Handler = ZZT.QRCode.QrcodeLog.LogEventHandler;
using Error = ZZT.QRCode.QrcodeResults.ErrorCode;

namespace ZZT.QRCode
{
    /// <summary>Caller-owned log destination, shareable by multiple detectors.</summary>
    public sealed class QrcodeLogger : IDisposable
    {
        private sealed class Adapter : INativeLogSinkAdapter
        {
            private readonly INativeBridge _bridge;
            private readonly Bridge.NativeLogger _logger;

            internal Adapter(INativeBridge bridge, Bridge.NativeLogger logger)
            {
                _bridge = bridge;
                _logger = logger;
            }

            public int AddSink(IntPtr userData, int minLevel, out ulong sinkId)
            {
                var options = Bridge.CreateLogSinkOptions(userData, minLevel);
                return _bridge.AddLoggerLogSink(_logger, ref options, out sinkId);
            }

            public int RemoveSink(ulong sinkId) => _bridge.RemoveLoggerLogSink(_logger, sinkId);
            public int SetSinkLevel(ulong sinkId, int minLevel) => _bridge.SetLoggerLogSinkLevel(_logger, sinkId, minLevel);
        }

        private readonly object _gate = new();
        private readonly INativeBridge _bridge;
        private readonly ManagedLogSink _sink;
        private Bridge.NativeLogger _handle;
        private int _borrows;
        private bool _disposed;
        private bool _sinkClosed;

        public QrcodeLogger(Level minLevel = Level.Warn) : this(minLevel, DefaultNativeBridge.Instance) { }

        internal QrcodeLogger(Level minLevel, INativeBridge bridge)
        {
            if ((uint)minLevel > (uint)Level.Error) throw new ArgumentOutOfRangeException(nameof(minLevel));
            _bridge = bridge;
            int status = bridge.CreateLogger(out _handle);
            if (status != 0 || _handle.IsNull)
            {
                if (!_handle.IsNull) bridge.ReleaseLogger(_handle);
                var error = status == 0 ? Error.ErrorInternal : QrcodeResults.MapErrorCode(status);
                throw new QrcodeInitializationException(error, $"Failed to initialize QRCode logger: {error}");
            }

            try
            {
                _sink = new ManagedLogSink(new Adapter(bridge, _handle), minLevel, OnQuiesced);
                if (!QrcodeLog.Register(this)) throw new QrcodeInitializationException(
                    Error.ErrorInvalidHandle, "Cannot register logger during shutdown.");
            }
            catch
            {
                bridge.ReleaseLogger(_handle);
                throw;
            }
        }

        public bool IsDisposed { get { lock (_gate) return _disposed; } }
        public Error SetMinimumLogLevel(Level minLevel) => _sink.SetMinimumLogLevel(minLevel);

        public event Handler OnLogEvent
        {
            add => _sink.Add(value);
            remove => _sink.Remove(value);
        }

        public event Handler OnLogEventMainThread
        {
            add => _sink.Add(value, true);
            remove => _sink.Remove(value, true);
        }

        // Detector creation can synchronously log and dispose this logger. Pin the
        // handle without holding a managed lock across that native call.
        internal bool TryBorrowNativeHandle(out Bridge.NativeLogger loggerHandle)
        {
            lock (_gate)
            {
                loggerHandle = _disposed ? default : _handle;
                if (_disposed) return false;
                ++_borrows;
                return true;
            }
        }

        internal void EndBorrowNativeHandle()
        {
            lock (_gate) --_borrows;
            ReleaseNativeHandleIfReady();
        }

        private void OnQuiesced()
        {
            if (!_sink.IsClosedAndQuiesced) return;
            lock (_gate) _sinkClosed = true;
            ReleaseNativeHandleIfReady();
        }

        private void ReleaseNativeHandleIfReady()
        {
            Bridge.NativeLogger handle;
            lock (_gate)
            {
                if (!_sinkClosed || _borrows != 0 || _handle.IsNull) return;
                handle = _handle;
                _handle = default;
            }
            _bridge.ReleaseLogger(handle);
            QrcodeLog.Unregister(this);
        }

        /// <summary>Stops delivery. Outside a callback this may wait for in-flight native callbacks.</summary>
        public void Dispose()
        {
            lock (_gate)
            {
                if (_disposed) return;
                _disposed = true;
            }
            _sink.Close();
        }

        internal void DisposeForShutdown()
        {
            lock (_gate) _disposed = true;
            _sink.Close();
        }
    }
}
