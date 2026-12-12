using System;
using System.Threading;
using UnityEngine;
using ZZT.QRCode.Native;

namespace ZZT.QRCode
{
    public static class QrcodeLog
    {
        public enum LogLevel
        {
            Verbose = 0,
            Debug = 1,
            Info = 2,
            Warn = 3,
            Error = 4,
        }

        public delegate void LogEventHandler(QrcodeLogEvent logEvent);

        private static volatile ManagedLogSink _runtime = new(RuntimeLogSinkAdapter.Instance);
        private static int _epoch;
        internal static int Epoch => Volatile.Read(ref _epoch);
        internal static int MainThreadId { get; private set; }
        internal static SynchronizationContext MainThreadContext { get; private set; }

        public static QrcodeResults.ErrorCode SetMinimumLogLevel(LogLevel minLevel) =>
            _runtime.SetMinimumLogLevel(minLevel);

        public static event LogEventHandler OnLogEvent
        {
            add => _runtime.Add(value);
            remove => _runtime.Remove(value);
        }

        public static event LogEventHandler OnLogEventMainThread
        {
            add => _runtime.Add(value, true);
            remove => _runtime.Remove(value, true);
        }

        [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.SubsystemRegistration)]
        private static void OnSubsystemRegistration()
        {
            ClearLogCallbackState();
            _runtime = new ManagedLogSink(RuntimeLogSinkAdapter.Instance);
        }

        [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.AfterAssembliesLoaded)]
        private static void AfterAssembliesLoaded()
        {
            MainThreadId = Environment.CurrentManagedThreadId;
            MainThreadContext = SynchronizationContext.Current;
            Application.quitting -= ClearLogCallbackState;
            Application.quitting += ClearLogCallbackState;
        }

        private static void ClearLogCallbackState()
        {
            Interlocked.Increment(ref _epoch);
            _runtime.Close();
        }

        internal static void SimulateApplicationQuitting() => ClearLogCallbackState();
        internal static void SimulateSubsystemRegistration() => OnSubsystemRegistration();
        internal static void SetMainThreadForTesting(int threadId, SynchronizationContext context)
        {
            MainThreadId = threadId;
            MainThreadContext = context;
        }
    }
}
