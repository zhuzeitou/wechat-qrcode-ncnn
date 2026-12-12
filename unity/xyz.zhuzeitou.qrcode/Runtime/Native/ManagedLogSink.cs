using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Threading;
using Handler = ZZT.QRCode.QrcodeLog.LogEventHandler;
using Level = ZZT.QRCode.QrcodeLog.LogLevel;
using Error = ZZT.QRCode.QrcodeResults.ErrorCode;

namespace ZZT.QRCode.Native
{
    internal interface INativeLogSinkAdapter
    {
        int AddSink(IntPtr userData, int minLevel, out ulong sinkId);
        int RemoveSink(ulong sinkId);
        int SetSinkLevel(ulong sinkId, int minLevel);
    }

    internal sealed class RuntimeLogSinkAdapter : INativeLogSinkAdapter
    {
        internal static readonly RuntimeLogSinkAdapter Instance = new();

        public int AddSink(IntPtr userData, int minLevel, out ulong sinkId)
        {
            var options = Bridge.CreateLogSinkOptions(userData, minLevel);
            return Bridge.AddRuntimeLogSink(ref options, out sinkId);
        }

        public int RemoveSink(ulong sinkId) => Bridge.RemoveRuntimeLogSink(sinkId);
        public int SetSinkLevel(ulong sinkId, int minLevel) => Bridge.SetRuntimeLogSinkLevel(sinkId, minLevel);
    }

    internal sealed class ManagedLogSink
    {
        internal sealed class NativeSinkLifetime
        {
            internal readonly ManagedLogSink Owner;
            internal GCHandle Handle;
            internal bool Destroyed;
            internal bool HandleFreed;
            internal NativeSinkLifetime(ManagedLogSink owner) => Owner = owner;
        }

        private sealed class Subscription
        {
            internal readonly Handler Handler;
            internal volatile bool Active = true;
            internal Subscription(Handler handler) => Handler = handler;
        }

        private enum CompletionOwner { Initiator, DestroyCallback }
        private enum Change { Add, Update, Remove }
        [ThreadStatic] private static int _nativeLogCallbackDepth;
        [ThreadStatic] private static List<ManagedLogSink> _pending;
        [ThreadStatic] private static List<ManagedLogSink> _activeSinks;
        private readonly object _gate = new();
        private readonly INativeLogSinkAdapter _adapter;
        private readonly Action _onQuiesced;
        private Subscription[] _direct = Array.Empty<Subscription>();
        private Subscription[] _main = Array.Empty<Subscription>();
        private bool _closed;
        private bool _notifyOnIdle;
        private bool _transitioning;
        private ulong _transitionToken;
        private CompletionOwner _completionOwner;
        private int _desiredLevel;
        private int _actualLevel;
        private ulong _sinkId;
        private NativeSinkLifetime _lifetime;

        internal ManagedLogSink(INativeLogSinkAdapter adapter, Level minLevel = Level.Warn, Action onQuiesced = null)
        {
            _adapter = adapter;
            _desiredLevel = (int)minLevel;
            _onQuiesced = onQuiesced;
        }

        internal bool IsQuiesced { get { lock (_gate) return !_transitioning && _lifetime == null; } }
        internal bool IsClosedAndQuiesced { get { lock (_gate) return _closed && !_transitioning && _lifetime == null; } }

        internal Error SetMinimumLogLevel(Level level)
        {
            if ((uint)level > (uint)Level.Error) return Error.ErrorInvalidArgument;
            lock (_gate)
            {
                if (_closed) return Error.ErrorInvalidHandle;
                _desiredLevel = (int)level;
            }
            return Schedule();
        }

        internal void Add(Handler handler, bool mainThread = false) => Edit(handler, mainThread, true);
        internal void Remove(Handler handler, bool mainThread = false) => Edit(handler, mainThread, false);

        // Preserve multicast semantics: -= cancels the last matching subsequence.
        // Publish a new array only on edits; queued deliveries retain the old tokens.
        private void Edit(Handler handler, bool mainThread, bool add)
        {
            if (handler == null) return;
            var handlers = handler.GetInvocationList();
            lock (_gate)
            {
                if (_closed) return;
                var entries = mainThread ? _main : _direct;
                if (add)
                {
                    int first = entries.Length;
                    Array.Resize(ref entries, first + handlers.Length);
                    for (int i = 0; i < handlers.Length; ++i)
                        entries[first + i] = new Subscription((Handler)handlers[i]);
                }
                else
                {
                    int first = entries.Length - handlers.Length;
                    for (; first >= 0; --first)
                    {
                        int i = 0;
                        while (i < handlers.Length && entries[first + i].Handler == (Handler)handlers[i]) ++i;
                        if (i == handlers.Length) break;
                    }
                    if (first < 0) return;
                    var next = new Subscription[entries.Length - handlers.Length];
                    for (int i = 0; i < handlers.Length; ++i) entries[first + i].Active = false;
                    Array.Copy(entries, next, first);
                    Array.Copy(entries, first + handlers.Length, next, first, next.Length - first);
                    entries = next;
                }
                if (mainThread) _main = entries;
                else _direct = entries;
            }
            Schedule();
        }

        internal void Close()
        {
            lock (_gate)
            {
                if (!_closed) _notifyOnIdle = true;
                _closed = true;
                foreach (var entry in _main) entry.Active = false;
                foreach (var entry in _direct) entry.Active = false;
                _direct = _main = Array.Empty<Subscription>();
            }
            Schedule();
        }

        internal static void EnterNativeLogCallback() => ++_nativeLogCallbackDepth;

        internal static void ExitNativeLogCallback()
        {
            if (--_nativeLogCallbackDepth != 0 || _pending == null) return;
            while (_pending.Count != 0)
            {
                int last = _pending.Count - 1;
                var sink = _pending[last];
                _pending.RemoveAt(last);
                sink.Reconcile(true);
            }
        }

        private Error Schedule()
        {
            if (_nativeLogCallbackDepth == 0) return Reconcile(false);
            _pending ??= new List<ManagedLogSink>();
            if (!_pending.Contains(this)) _pending.Add(this);
            return Error.OK;
        }

        private Change? NextChange()
        {
            if (_main.Length == 0 && _direct.Length == 0) return _lifetime == null ? null : Change.Remove;
            if (_lifetime == null) return Change.Add;
            return _actualLevel != _desiredLevel ? Change.Update : null;
        }

        // Only one transition may run. Never wait inside native user code: an
        // external remover may already be waiting for that very callback.
        private Error Reconcile(bool callbackOrigin)
        {
            while (true)
            {
                Change? change;
                int level;
                ulong token, id;
                NativeSinkLifetime lifetime;
                lock (_gate)
                {
                    while (_transitioning)
                    {
                        if (callbackOrigin) return Error.OK;
                        Monitor.Wait(_gate);
                    }
                    change = NextChange();
                    if (change == null) break;
                    level = _desiredLevel;
                    id = _sinkId;
                    lifetime = _lifetime;
                    token = ++_transitionToken;
                    _transitioning = true;
                    _completionOwner = CompletionOwner.Initiator;
                }

                int error = (int)Error.ErrorInternal;
                try
                {
                    if (change == Change.Add)
                    {
                        lifetime = new NativeSinkLifetime(this);
                        lifetime.Handle = GCHandle.Alloc(lifetime);
                        error = _adapter.AddSink(GCHandle.ToIntPtr(lifetime.Handle), level, out id);
                    }
                    else if (change == Change.Update) error = _adapter.SetSinkLevel(id, level);
                    else error = _adapter.RemoveSink(id);
                }
                catch (OutOfMemoryException) { error = (int)Error.ErrorOutOfMemory; }
                finally
                {
                    if (change == Change.Add && error != 0 && lifetime != null && lifetime.Handle.IsAllocated)
                        lifetime.Handle.Free();
                    lock (_gate)
                    {
                        if (error == 0 && change == Change.Remove && !lifetime.Destroyed)
                        {
                            // Callback-origin removal may return before destroy_user_data.
                            _completionOwner = CompletionOwner.DestroyCallback;
                        }
                        else
                        {
                            if (error == 0)
                            {
                                _lifetime = change == Change.Remove ? null : lifetime;
                                if (change == Change.Add) _notifyOnIdle = true;
                                _sinkId = change == Change.Remove ? 0 : id;
                                _actualLevel = level;
                            }
                            FinishLocked(token);
                        }
                    }
                }
                if (error != 0)
                {
                    NotifyIfIdle();
                    return QrcodeResults.MapErrorCode(error);
                }
            }
            NotifyIfIdle();
            return Error.OK;
        }

        private void NotifyIfIdle()
        {
            if (_onQuiesced == null) return;
            lock (_gate)
            {
                if (!_notifyOnIdle || _transitioning || _lifetime != null) return;
                _notifyOnIdle = false;
            }
            _onQuiesced();
        }

        private void FinishLocked(ulong token)
        {
            if (_transitionToken != token) return;
            _transitioning = false;
            Monitor.PulseAll(_gate);
        }

        internal void OnNativeLogSinkDestroyed(NativeSinkLifetime lifetime)
        {
            lock (_gate)
            {
                lifetime.Destroyed = true;
                if (_lifetime != lifetime || _completionOwner != CompletionOwner.DestroyCallback) return;
                _lifetime = null;
                _sinkId = 0;
                FinishLocked(_transitionToken);
            }
            Reconcile(true);
        }

        internal static void FinalizeNativeLogSinkLifetime(IntPtr userData)
        {
            var handle = GCHandle.FromIntPtr(userData);
            var lifetime = (NativeSinkLifetime)handle.Target;
            lifetime.HandleFreed = true;
            lifetime.Handle.Free();
        }

        internal void DispatchFromNative(QrcodeLogEvent logEvent)
        {
            Subscription[] direct, main;
            int epoch;
            lock (_gate)
            {
                if (_closed || (int)logEvent.Level < _desiredLevel) return;
                direct = _direct;
                main = _main;
                epoch = QrcodeLog.Epoch;
            }
            Deliver(direct, main, logEvent, epoch);
        }

        private void Deliver(Subscription[] direct, Subscription[] main, QrcodeLogEvent logEvent, int epoch)
        {
            _activeSinks ??= new List<ManagedLogSink>();
            if (_activeSinks.Contains(this)) return;
            _activeSinks.Add(this);
            try
            {
                Invoke(direct, logEvent, epoch);
                if (main.Length == 0) return;
                if (Environment.CurrentManagedThreadId == QrcodeLog.MainThreadId)
                    Invoke(main, logEvent, epoch);
                else PostMain(main, logEvent, epoch);
            }
            finally { _activeSinks.RemoveAt(_activeSinks.Count - 1); }
        }

        private static void Invoke(Subscription[] entries, QrcodeLogEvent logEvent, int epoch)
        {
            foreach (var entry in entries)
            {
                if (!entry.Active || epoch != QrcodeLog.Epoch) continue;
                try { entry.Handler(logEvent); }
                catch { /* Isolate subscribers. */ }
            }
        }

        private void PostMain(Subscription[] main, QrcodeLogEvent logEvent, int epoch) =>
            QrcodeLog.MainThreadContext?.Post(_ => Deliver(main, Array.Empty<Subscription>(), logEvent, epoch), null);
    }
}
