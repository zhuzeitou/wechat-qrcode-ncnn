using System;
using System.Collections.Generic;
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
        private static readonly List<WeakReference<QrcodeLogger>> Loggers = new();
        private static bool _shuttingDown;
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

        internal static bool Register(QrcodeLogger logger)
        {
            lock (Loggers)
            {
                if (_shuttingDown) return false;
                Loggers.RemoveAll(entry => !entry.TryGetTarget(out _));
                Loggers.Add(new WeakReference<QrcodeLogger>(logger));
                return true;
            }
        }

        internal static void Unregister(QrcodeLogger logger)
        {
            lock (Loggers)
                Loggers.RemoveAll(entry => !entry.TryGetTarget(out var target) || target == logger);
        }

#if UNITY_EDITOR
        [UnityEditor.InitializeOnLoadMethod]
        private static void InstallReloadHook()
        {
            UnityEditor.AssemblyReloadEvents.beforeAssemblyReload -= ClearLogCallbackState;
            UnityEditor.AssemblyReloadEvents.beforeAssemblyReload += ClearLogCallbackState;
        }
#endif

        [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.SubsystemRegistration)]
        private static void OnSubsystemRegistration()
        {
            ClearLogCallbackState();
            _runtime = new ManagedLogSink(RuntimeLogSinkAdapter.Instance);
            lock (Loggers) _shuttingDown = false;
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
            var live = new List<QrcodeLogger>();
            lock (Loggers)
            {
                _shuttingDown = true;
                foreach (var entry in Loggers)
                    if (entry.TryGetTarget(out var logger)) live.Add(logger);
                Loggers.Clear();
            }
            // Never hold the registry lock while waiting for a native callback.
            Interlocked.Increment(ref _epoch);
            _runtime.Close();
            foreach (var logger in live) logger.DisposeForShutdown();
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
