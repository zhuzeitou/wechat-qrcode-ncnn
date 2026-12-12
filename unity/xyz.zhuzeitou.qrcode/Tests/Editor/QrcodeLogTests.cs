using System;
using System.Collections.Generic;
using System.Threading;
using System.Threading.Tasks;
using NUnit.Framework;
using ZZT.QRCode.Native;
using Error = ZZT.QRCode.QrcodeResults.ErrorCode;
using Level = ZZT.QRCode.QrcodeLog.LogLevel;

namespace ZZT.QRCode.Tests
{
    [TestFixture]
    public class QrcodeLogTests
    {
        private int _savedMainThreadId;
        private SynchronizationContext _savedMainThreadContext;

        [SetUp]
        public void SetUp()
        {
            _savedMainThreadId = QrcodeLog.MainThreadId;
            _savedMainThreadContext = QrcodeLog.MainThreadContext;
        }

        [TearDown]
        public void TearDown()
        {
            QrcodeLog.SetMinimumLogLevel(Level.Warn);
            QrcodeLog.SetMainThreadForTesting(_savedMainThreadId, _savedMainThreadContext);
        }

        private static QrcodeLogEvent MakeEvent(string message, Level level = Level.Warn) =>
            new QrcodeLogEvent(level, Error.OK, "test_op", message, 1UL, 0UL);

        [Test]
        public void LazyAddRemoveAndLevelUpdatesWork()
        {
            var adapter = new FakeLogSinkAdapter();
            int quiesced = 0;
            var sink = new ManagedLogSink(adapter, Level.Warn, () => quiesced++);
            QrcodeLog.LogEventHandler h1 = _ => { };
            QrcodeLog.LogEventHandler h2 = _ => { };

            Assert.IsTrue(sink.IsQuiesced);
            Assert.AreEqual(0, adapter.AddCalls);
            Assert.AreEqual(Error.OK, sink.SetMinimumLogLevel(Level.Debug));
            Assert.AreEqual(0, adapter.AddCalls);
            Assert.AreEqual(0, adapter.SetLevelCalls);
            Assert.AreEqual(Error.ErrorInvalidArgument, sink.SetMinimumLogLevel((Level)99));

            sink.Add(h1);
            Assert.IsFalse(sink.IsQuiesced);
            Assert.AreEqual(1, adapter.AddCalls);
            Assert.AreEqual((int)Level.Debug, adapter.LastMinLevel);

            sink.Add(h1);
            sink.Add(h2);
            Assert.AreEqual(1, adapter.AddCalls);

            Assert.AreEqual(Error.OK, sink.SetMinimumLogLevel(Level.Error));
            Assert.AreEqual(1, adapter.SetLevelCalls);
            Assert.AreEqual((int)Level.Error, adapter.LastMinLevel);

            sink.Remove(h1);
            Assert.AreEqual(0, adapter.RemoveCalls);
            Assert.IsFalse(sink.IsQuiesced);

            sink.Remove(h2);
            Assert.AreEqual(0, adapter.RemoveCalls);
            sink.Remove(h1);
            Assert.AreEqual(1, adapter.RemoveCalls);
            Assert.IsTrue(sink.IsQuiesced);
            Assert.AreEqual(1, quiesced);
        }

        [Test]
        public void AddSinkFailureAllowsCleanRecovery()
        {
            var adapter = new FakeLogSinkAdapter { AddError = (int)Error.ErrorInternal };
            int quiesced = 0;
            var sink = new ManagedLogSink(adapter, Level.Warn, () => quiesced++);
            QrcodeLog.LogEventHandler handler = _ => { };

            sink.Add(handler);
            Assert.AreEqual(1, adapter.AddCalls);
            Assert.AreEqual(0, adapter.RemoveCalls);
            Assert.IsTrue(sink.IsQuiesced);

            sink.Remove(handler);
            Assert.AreEqual(0, adapter.RemoveCalls);

            adapter.AddError = 0;
            sink.Add(handler);
            Assert.AreEqual(2, adapter.AddCalls);
            Assert.IsFalse(sink.IsQuiesced);

            sink.Remove(handler);
            Assert.AreEqual(1, adapter.RemoveCalls);
            Assert.IsTrue(sink.IsQuiesced);
            Assert.AreEqual(1, quiesced);
        }

        [Test]
        public void ReentrantUnsubscribeAndLevelChangeInsideCallback()
        {
            var adapter = new FakeLogSinkAdapter { DelayDestroyInCallback = true };
            int quiesced = 0;
            var sink1 = new ManagedLogSink(adapter, Level.Warn, () => quiesced++);
            QrcodeLog.LogEventHandler selfRemove = null;
            selfRemove = _ => { sink1.SetMinimumLogLevel(Level.Error); sink1.Remove(selfRemove); };
            sink1.Add(selfRemove);
            adapter.Dispatch(sink1, MakeEvent("self_remove"));

            Assert.AreEqual(1, adapter.RemoveCalls);
            Assert.IsTrue(sink1.IsQuiesced);
            Assert.AreEqual(1, quiesced);

            var sink2 = new ManagedLogSink(adapter, Level.Warn);
            var kept = new List<QrcodeLogEvent>();
            QrcodeLog.LogEventHandler dropFirst = null;
            QrcodeLog.LogEventHandler stay = ev => kept.Add(ev);
            dropFirst = _ => { sink2.SetMinimumLogLevel(Level.Info); sink2.Remove(dropFirst); };
            sink2.Add(dropFirst);
            sink2.Add(stay);
            adapter.Dispatch(sink2, MakeEvent("keep_second"));

            Assert.IsFalse(sink2.IsQuiesced);
            Assert.AreEqual(1, adapter.SetLevelCalls);
            Assert.AreEqual((int)Level.Info, adapter.LastMinLevel);
            Assert.AreEqual(1, kept.Count);
            sink2.Remove(stay);
            Assert.IsTrue(sink2.IsQuiesced);
        }

        [Test]
        public void ConcurrentExternalRemoveWaitsForInFlightCallback()
        {
            using var inCallback = new ManualResetEventSlim(false);
            using var allowCallbackExit = new ManualResetEventSlim(false);
            using var inRemove = new ManualResetEventSlim(false);
            using var allowRemoveFinish = new ManualResetEventSlim(false);
            var adapter = new FakeLogSinkAdapter
            {
                OnRemove = () => { inRemove.Set(); allowRemoveFinish.Wait(TimeSpan.FromSeconds(5)); }
            };
            int quiesced = 0;
            var sink = new ManagedLogSink(adapter, Level.Warn, () => Interlocked.Increment(ref quiesced));
            QrcodeLog.LogEventHandler handler = _ => { inCallback.Set(); allowCallbackExit.Wait(TimeSpan.FromSeconds(5)); };
            sink.Add(handler);

            Task dispatchTask = null;
            Task removeTask = null;
            try
            {
                dispatchTask = Task.Run(() =>
                {
                    try { adapter.Dispatch(sink, MakeEvent("inflight")); }
                    finally { allowRemoveFinish.Set(); }
                });
                Assert.IsTrue(inCallback.Wait(TimeSpan.FromSeconds(5)));
                removeTask = Task.Run(() => sink.Remove(handler));
                Assert.IsTrue(inRemove.Wait(TimeSpan.FromSeconds(5)));
                Assert.IsFalse(sink.IsQuiesced);

                allowCallbackExit.Set();
                Assert.IsTrue(dispatchTask.Wait(TimeSpan.FromSeconds(5)));
                Assert.IsTrue(removeTask.Wait(TimeSpan.FromSeconds(5)));
                Assert.IsTrue(sink.IsQuiesced);
                Assert.AreEqual(1, Volatile.Read(ref quiesced));
                Assert.AreEqual(1, adapter.RemoveCalls);
            }
            finally
            {
                allowCallbackExit.Set();
                allowRemoveFinish.Set();
                try { dispatchTask?.Wait(TimeSpan.FromSeconds(5)); } catch (AggregateException) { }
                try { removeTask?.Wait(TimeSpan.FromSeconds(5)); } catch (AggregateException) { }
            }
        }

        [Test]
        public void NestedCallbacksAcrossSinksWorkWhileSelfRecursionIsSuppressed()
        {
            var adapter = new FakeLogSinkAdapter { DelayDestroyInCallback = true };
            var sinkA = new ManagedLogSink(adapter);
            var sinkB = new ManagedLogSink(adapter);
            var listA = new List<string>();
            var listB = new List<string>();

            QrcodeLog.LogEventHandler handlerA = null;
            handlerA = ev =>
            {
                listA.Add(ev.Message);
                adapter.Dispatch(sinkB, MakeEvent("inner_b"));
                adapter.Dispatch(sinkA, MakeEvent("self_recurse"));
                sinkA.Remove(handlerA);
            };
            QrcodeLog.LogEventHandler handlerB = ev => listB.Add(ev.Message);

            sinkA.Add(handlerA);
            sinkB.Add(handlerB);
            adapter.Dispatch(sinkA, MakeEvent("outer_a"));

            Assert.AreEqual(1, listA.Count);
            Assert.AreEqual("outer_a", listA[0]);
            Assert.AreEqual(1, listB.Count);
            Assert.AreEqual("inner_b", listB[0]);
            Assert.IsTrue(sinkA.IsQuiesced);
            sinkB.Remove(handlerB);
            Assert.IsTrue(sinkB.IsQuiesced);
        }

        [Test]
        public void ListenerExceptionsDoNotPreventOtherListeners()
        {
            var adapter = new FakeLogSinkAdapter();
            var sink = new ManagedLogSink(adapter);
            QrcodeLog.SetMainThreadForTesting(Thread.CurrentThread.ManagedThreadId, new ManualSynchronizationContext());
            var seen = new List<string>();
            QrcodeLog.LogEventHandler throws = _ => throw new InvalidOperationException("boom");
            QrcodeLog.LogEventHandler ok = ev => seen.Add(ev.Message);

            sink.Add(throws);
            sink.Add(ok);
            sink.Add(throws, mainThread: true);
            sink.Add(ok, mainThread: true);

            adapter.Dispatch(sink, MakeEvent("isolated"));
            Assert.AreEqual(2, seen.Count);
            sink.Close();
            Assert.IsTrue(sink.IsQuiesced);
        }

        [Test]
        public void QueuedMainThreadCancellationAndCloseDropStaleEvents()
        {
            var adapter = new FakeLogSinkAdapter();
            int quiesced = 0;
            var sink = new ManagedLogSink(adapter, Level.Warn, () => quiesced++);
            var syncCtx = new ManualSynchronizationContext();
            QrcodeLog.SetMainThreadForTesting(Thread.CurrentThread.ManagedThreadId + 1000, syncCtx);

            var seen1 = new List<string>();
            var seen2 = new List<string>();
            QrcodeLog.LogEventHandler h1 = ev => seen1.Add(ev.Message);
            QrcodeLog.LogEventHandler h2 = ev => seen2.Add(ev.Message);

            sink.Add(h1, mainThread: true);
            adapter.Dispatch(sink, MakeEvent("m1"));
            sink.Remove(h1, mainThread: true);
            syncCtx.Drain();
            Assert.AreEqual(0, seen1.Count);

            sink.Add(h1, mainThread: true);
            sink.Add(h2, mainThread: true);
            adapter.Dispatch(sink, MakeEvent("m2"));
            sink.Remove(h1, mainThread: true);
            sink.Add(h1, mainThread: true);
            syncCtx.Drain();
            Assert.AreEqual(0, seen1.Count);
            Assert.AreEqual(1, seen2.Count);

            adapter.Dispatch(sink, MakeEvent("m3"));
            syncCtx.Drain();
            Assert.AreEqual(1, seen1.Count);
            Assert.AreEqual("m3", seen1[0]);
            Assert.AreEqual(2, seen2.Count);

            adapter.Dispatch(sink, MakeEvent("m4"));
            sink.Close();
            syncCtx.Drain();
            Assert.AreEqual(1, seen1.Count);
            Assert.AreEqual(2, seen2.Count);
            Assert.IsTrue(sink.IsQuiesced);
            Assert.AreEqual(2, quiesced);
        }

        [Test]
        public void QrcodeLogQuittingDropsQueuedAndSubsystemRegistrationRecovers()
        {
            var syncCtx = new ManualSynchronizationContext();
            QrcodeLog.SetMainThreadForTesting(Thread.CurrentThread.ManagedThreadId + 1000, syncCtx);
            var received = new List<QrcodeLogEvent>();
            QrcodeLog.LogEventHandler handler = ev => received.Add(ev);
            try
            {
                QrcodeLog.OnLogEventMainThread += handler;
                Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(Level.Info));
                using (new QrcodeDetector()) { }
                Assert.IsTrue(syncCtx.Count > 0);

                QrcodeLog.SimulateApplicationQuitting();
                syncCtx.Drain();
                Assert.AreEqual(0, received.Count);

                QrcodeLog.SimulateSubsystemRegistration();
                QrcodeLog.OnLogEventMainThread += handler;
                Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(Level.Info));
                using (new QrcodeDetector()) { }
                syncCtx.Drain();
                Assert.IsTrue(received.Count >= 2);
            }
            finally { QrcodeLog.OnLogEventMainThread -= handler; }
        }

        private sealed class ManualSynchronizationContext : SynchronizationContext
        {
            private readonly Queue<(SendOrPostCallback Callback, object State)> _queue = new();
            internal int Count { get { lock (_queue) return _queue.Count; } }
            public override void Post(SendOrPostCallback d, object state) { lock (_queue) _queue.Enqueue((d, state)); }

            internal void Drain()
            {
                while (true)
                {
                    (SendOrPostCallback Callback, object State) item;
                    lock (_queue) { if (_queue.Count == 0) return; item = _queue.Dequeue(); }
                    item.Callback(item.State);
                }
            }
        }

        private sealed class FakeLogSinkAdapter : INativeLogSinkAdapter
        {
            private readonly object _gate = new();
            private readonly Dictionary<ulong, (IntPtr UserData, int MinLevel)> _sinks = new();
            private readonly Queue<(IntPtr UserData, int MinLevel)> _pendingDestroy = new();
            private ulong _nextId = 1;
            private int _callbackDepth;

            internal int AddCalls, RemoveCalls, SetLevelCalls, LastMinLevel, AddError;
            internal bool DelayDestroyInCallback;
            internal Action OnRemove;

            public int AddSink(IntPtr userData, int minLevel, out ulong sinkId)
            {
                Interlocked.Increment(ref AddCalls);
                Volatile.Write(ref LastMinLevel, minLevel);
                if (AddError != 0) { sinkId = 0; return AddError; }
                lock (_gate) { sinkId = _nextId++; _sinks[sinkId] = (userData, minLevel); }
                return 0;
            }

            public int RemoveSink(ulong sinkId)
            {
                Interlocked.Increment(ref RemoveCalls);
                OnRemove?.Invoke();
                (IntPtr UserData, int MinLevel) entry;
                bool delay;
                lock (_gate)
                {
                    if (!_sinks.TryGetValue(sinkId, out entry)) return (int)Error.ErrorInvalidHandle;
                    _sinks.Remove(sinkId);
                    delay = DelayDestroyInCallback && _callbackDepth > 0;
                    if (delay) _pendingDestroy.Enqueue(entry);
                }
                if (!delay) Destroy(entry);
                return 0;
            }

            public int SetSinkLevel(ulong sinkId, int minLevel)
            {
                Interlocked.Increment(ref SetLevelCalls);
                lock (_gate)
                {
                    if (!_sinks.TryGetValue(sinkId, out var entry)) return (int)Error.ErrorInvalidHandle;
                    _sinks[sinkId] = (entry.UserData, minLevel);
                }
                Volatile.Write(ref LastMinLevel, minLevel);
                return 0;
            }

            internal void Dispatch(ManagedLogSink sink, QrcodeLogEvent logEvent)
            {
                lock (_gate) _callbackDepth++;
                ManagedLogSink.EnterNativeLogCallback();
                try { sink.DispatchFromNative(logEvent); }
                finally
                {
                    ManagedLogSink.ExitNativeLogCallback();
                    Queue<(IntPtr UserData, int MinLevel)> toDestroy = null;
                    lock (_gate)
                    {
                        if (--_callbackDepth == 0 && _pendingDestroy.Count > 0)
                        {
                            toDestroy = new Queue<(IntPtr, int)>(_pendingDestroy);
                            _pendingDestroy.Clear();
                        }
                    }
                    if (toDestroy != null) while (toDestroy.Count > 0) Destroy(toDestroy.Dequeue());
                }
            }

            private static void Destroy((IntPtr UserData, int MinLevel) entry) =>
                Bridge.CreateLogSinkOptions(entry.UserData, entry.MinLevel).destroy_user_data(entry.UserData);
        }
    }
}
