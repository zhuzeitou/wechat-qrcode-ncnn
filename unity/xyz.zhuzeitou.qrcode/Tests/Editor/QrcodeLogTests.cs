using System;
using System.Collections.Generic;
using System.Threading;
using System.Threading.Tasks;
using NUnit.Framework;
using ZZT.QRCode.Native;
using static ZZT.QRCode.Tests.QrcodeTestFixtures;
using Error = ZZT.QRCode.QrcodeResults.ErrorCode;
using Format = ZZT.QRCode.QrcodeDetector.PixelFormat;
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
            QrcodeLog.SimulateSubsystemRegistration();
            QrcodeLog.SetMinimumLogLevel(Level.Warn);
            QrcodeLog.SetMainThreadForTesting(_savedMainThreadId, _savedMainThreadContext);
        }

        private static void AssertDecodedHello(QrcodeResults result)
        {
            Assert.AreEqual(Error.OK, result.Error);
            Assert.AreEqual(1, result.Results.Length);
            Assert.AreEqual("HELLO", result.Results[0].Text);
            Assert.AreEqual(3, result.Results[0].Points.Length);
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

        [Test]
        public void QrcodeLoggerRejectsInvalidLevelAndDisposesIdempotently()
        {
            Assert.Throws<ArgumentOutOfRangeException>(() => new QrcodeLogger((Level)99));
            Assert.Throws<ArgumentOutOfRangeException>(() => new QrcodeLogger((Level)(-1)));

            var defaultOptions = new QrcodeDetectorOptions();
            Assert.IsNull(defaultOptions.Logger);
            Assert.IsFalse(defaultOptions.PropagateToRuntime);

            using var logger = new QrcodeLogger();
            var options = new QrcodeDetectorOptions(logger, propagateToRuntime: true);
            Assert.AreEqual(logger, options.Logger);
            Assert.IsTrue(options.PropagateToRuntime);
            Assert.IsFalse(logger.IsDisposed);
            Assert.AreEqual(Error.ErrorInvalidArgument, logger.SetMinimumLogLevel((Level)99));
            Assert.AreEqual(Error.ErrorInvalidArgument, logger.SetMinimumLogLevel((Level)(-1)));
            Assert.AreEqual(Error.OK, logger.SetMinimumLogLevel(Level.Debug));

            logger.Dispose();
            logger.Dispose();
            Assert.IsTrue(logger.IsDisposed);
            Assert.AreEqual(Error.ErrorInvalidHandle, logger.SetMinimumLogLevel(Level.Info));
            Assert.AreEqual(Error.ErrorInvalidHandle,
                Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(new QrcodeDetectorOptions(logger))).ErrorCode);
        }

        [Test]
        public void CustomLoggersIsolateEventsFromEachOtherAndRuntime()
        {
            var gate = new object();
            var runtimeEvents = new List<QrcodeLogEvent>();
            var eventsA = new List<QrcodeLogEvent>();
            var eventsB = new List<QrcodeLogEvent>();
            QrcodeLog.LogEventHandler onRuntime = ev => { lock (gate) runtimeEvents.Add(ev); };
            QrcodeLog.LogEventHandler onA = ev => { lock (gate) eventsA.Add(ev); };
            QrcodeLog.LogEventHandler onB = ev => { lock (gate) eventsB.Add(ev); };

            Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(Level.Info));
            QrcodeLog.OnLogEvent += onRuntime;
            using var loggerA = new QrcodeLogger(Level.Debug);
            using var loggerB = new QrcodeLogger(Level.Info);
            loggerA.OnLogEvent += onA;
            loggerB.OnLogEvent += onB;
            try
            {
                byte[] qrPixels = RenderQrPixels(QrV1Hello, Format.Gray);
                byte[] invalidData = { 1, 2, 3 };
                using (var detDefault = new QrcodeDetector())
                using (var detA = new QrcodeDetector(new QrcodeDetectorOptions(loggerA)))
                using (var detB = new QrcodeDetector(new QrcodeDetectorOptions(loggerB)))
                {
                    AssertDecodedHello(detDefault.DetectAndDecodeSync(qrPixels, Format.Gray, 232, 232, 0));
                    Assert.AreEqual(Error.ErrorDecodeFailed, detDefault.DetectAndDecodeSync(invalidData).Error);

                    AssertDecodedHello(detA.DetectAndDecodeSync(qrPixels, Format.Gray, 232, 232, 0));
                    Assert.AreEqual(Error.ErrorDecodeFailed, detA.DetectAndDecodeSync(invalidData).Error);

                    AssertDecodedHello(detB.DetectAndDecodeSync(qrPixels, Format.Gray, 232, 232, 0));
                    Assert.AreEqual(Error.ErrorDecodeFailed, detB.DetectAndDecodeSync(invalidData).Error);
                }
            }
            finally
            {
                loggerB.OnLogEvent -= onB;
                loggerA.OnLogEvent -= onA;
                QrcodeLog.OnLogEvent -= onRuntime;
            }

            Assert.AreEqual(3, runtimeEvents.Count);
            Assert.AreEqual(4, eventsA.Count);
            Assert.AreEqual(3, eventsB.Count);

            ulong defaultId = runtimeEvents[0].DetectorId;
            ulong idA = eventsA[0].DetectorId;
            ulong idB = eventsB[0].DetectorId;
            Assert.AreNotEqual(0UL, defaultId);
            Assert.AreNotEqual(0UL, idA);
            Assert.AreNotEqual(0UL, idB);
            Assert.AreNotEqual(defaultId, idA);
            Assert.AreNotEqual(defaultId, idB);
            Assert.AreNotEqual(idA, idB);

            foreach (var ev in runtimeEvents)
            {
                Assert.AreEqual(defaultId, ev.DetectorId);
                Assert.AreEqual(0UL, ev.ResultId);
            }
            Assert.AreEqual(Level.Info, eventsA[0].Level);
            Assert.AreEqual(Level.Debug, eventsA[1].Level);
            Assert.AreEqual("zzt_qrcode_detect_and_decode_pixels", eventsA[1].Operation);
            Assert.AreEqual(Level.Warn, eventsA[2].Level);
            Assert.AreEqual(Error.ErrorDecodeFailed, eventsA[2].ErrorCode);
            Assert.AreEqual(Level.Info, eventsA[3].Level);
            foreach (var ev in eventsA)
            {
                Assert.AreEqual(idA, ev.DetectorId);
                Assert.AreEqual(0UL, ev.ResultId);
            }

            Assert.AreEqual(Level.Info, eventsB[0].Level);
            Assert.AreEqual(Level.Warn, eventsB[1].Level);
            Assert.AreEqual(Error.ErrorDecodeFailed, eventsB[1].ErrorCode);
            Assert.AreEqual(Level.Info, eventsB[2].Level);
            foreach (var ev in eventsB)
            {
                Assert.AreEqual(idB, ev.DetectorId);
                Assert.AreEqual(0UL, ev.ResultId);
            }
        }

        [Test]
        public void PropagateToRuntimeRespectsIndependentLevelsAndOrder()
        {
            var gate = new object();
            var ordered = new List<(string Sink, QrcodeLogEvent Event)>();
            QrcodeLog.LogEventHandler onRuntime = ev => { lock (gate) ordered.Add(("runtime", ev)); };
            QrcodeLog.LogEventHandler onCustom = ev => { lock (gate) ordered.Add(("custom", ev)); };

            Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(Level.Warn));
            QrcodeLog.OnLogEvent += onRuntime;
            using var logger = new QrcodeLogger(Level.Debug);
            logger.OnLogEvent += onCustom;
            try
            {
                using var detector = new QrcodeDetector(new QrcodeDetectorOptions(logger, propagateToRuntime: true));
                AssertDecodedHello(detector.DetectAndDecodeSync(RenderQrPixels(QrV1Hello, Format.Gray), Format.Gray, 232, 232, 0));
                Assert.AreEqual(Error.ErrorDecodeFailed, detector.DetectAndDecodeSync(new byte[] { 1, 2, 3 }).Error);
            }
            finally
            {
                logger.OnLogEvent -= onCustom;
                QrcodeLog.OnLogEvent -= onRuntime;
            }

            Assert.AreEqual(5, ordered.Count);
            ulong detectorId = ordered[0].Event.DetectorId;
            Assert.AreNotEqual(0UL, detectorId);
            foreach (var entry in ordered)
            {
                Assert.AreEqual(detectorId, entry.Event.DetectorId);
                Assert.AreEqual(0UL, entry.Event.ResultId);
            }
            Assert.AreEqual("custom", ordered[0].Sink);
            Assert.AreEqual(Level.Info, ordered[0].Event.Level);
            Assert.AreEqual("zzt_qrcode_create_detector_with_options", ordered[0].Event.Operation);

            Assert.AreEqual("custom", ordered[1].Sink);
            Assert.AreEqual(Level.Debug, ordered[1].Event.Level);
            Assert.AreEqual("zzt_qrcode_detect_and_decode_pixels", ordered[1].Event.Operation);

            Assert.AreEqual("custom", ordered[2].Sink);
            Assert.AreEqual(Level.Warn, ordered[2].Event.Level);
            Assert.AreEqual(Error.ErrorDecodeFailed, ordered[2].Event.ErrorCode);
            Assert.AreEqual("zzt_qrcode_detect_and_decode_data", ordered[2].Event.Operation);

            Assert.AreEqual("runtime", ordered[3].Sink);
            Assert.AreEqual(Level.Warn, ordered[3].Event.Level);
            Assert.AreEqual(Error.ErrorDecodeFailed, ordered[3].Event.ErrorCode);
            Assert.AreEqual("zzt_qrcode_detect_and_decode_data", ordered[3].Event.Operation);

            Assert.AreEqual("custom", ordered[4].Sink);
            Assert.AreEqual(Level.Info, ordered[4].Event.Level);
            Assert.AreEqual("zzt_qrcode_release_detector", ordered[4].Event.Operation);
        }

        [Test]
        public void SharedCustomLoggerDistinguishesDetectorsByDetectorId()
        {
            var gate = new object();
            var events = new List<QrcodeLogEvent>();
            QrcodeLog.LogEventHandler onCustom = ev => { lock (gate) events.Add(ev); };

            using var logger = new QrcodeLogger(Level.Debug);
            logger.OnLogEvent += onCustom;
            try
            {
                var options = new QrcodeDetectorOptions(logger);
                using (var det1 = new QrcodeDetector(options))
                using (var det2 = new QrcodeDetector(options))
                {
                    AssertDecodedHello(det1.DetectAndDecodeSync(RenderQrPixels(QrV1Hello, Format.Gray), Format.Gray, 232, 232, 0));
                    Assert.AreEqual(Error.ErrorDecodeFailed, det2.DetectAndDecodeSync(new byte[] { 1, 2, 3 }).Error);
                }
            }
            finally { logger.OnLogEvent -= onCustom; }

            Assert.AreEqual(6, events.Count);
            ulong id1 = events[0].DetectorId;
            ulong id2 = events[1].DetectorId;
            Assert.AreNotEqual(0UL, id1);
            Assert.AreNotEqual(0UL, id2);
            Assert.AreNotEqual(id1, id2);

            Assert.AreEqual(Level.Debug, events[2].Level);
            Assert.AreEqual("zzt_qrcode_detect_and_decode_pixels", events[2].Operation);
            Assert.AreEqual(id1, events[2].DetectorId);
            Assert.AreEqual(0UL, events[2].ResultId);

            Assert.AreEqual(Level.Warn, events[3].Level);
            Assert.AreEqual(Error.ErrorDecodeFailed, events[3].ErrorCode);
            Assert.AreEqual("zzt_qrcode_detect_and_decode_data", events[3].Operation);
            Assert.AreEqual(id2, events[3].DetectorId);
            Assert.AreEqual(0UL, events[3].ResultId);

            Assert.AreEqual(Level.Info, events[4].Level);
            Assert.AreEqual("zzt_qrcode_release_detector", events[4].Operation);
            Assert.AreEqual(id2, events[4].DetectorId);

            Assert.AreEqual(Level.Info, events[5].Level);
            Assert.AreEqual("zzt_qrcode_release_detector", events[5].Operation);
            Assert.AreEqual(id1, events[5].DetectorId);
        }

        [Test]
        public void DisposedCustomLoggerLeavesLiveDetectorSilentAndRejectsNewDetectors()
        {
            var gate = new object();
            var runtimeEvents = new List<QrcodeLogEvent>();
            var customEvents = new List<QrcodeLogEvent>();
            QrcodeLog.LogEventHandler onRuntime = ev => { lock (gate) runtimeEvents.Add(ev); };
            QrcodeLog.LogEventHandler onCustom = ev => { lock (gate) customEvents.Add(ev); };

            Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(Level.Verbose));
            QrcodeLog.OnLogEvent += onRuntime;
            using var logger = new QrcodeLogger(Level.Debug);
            logger.OnLogEvent += onCustom;
            try
            {
                using var detector = new QrcodeDetector(new QrcodeDetectorOptions(logger));
                Assert.AreEqual(1, customEvents.Count);
                Assert.AreEqual(0, runtimeEvents.Count);

                logger.Dispose();
                Assert.IsTrue(logger.IsDisposed);

                AssertDecodedHello(detector.DetectAndDecodeSync(RenderQrPixels(QrV1Hello, Format.Gray), Format.Gray, 232, 232, 0));
                Assert.AreEqual(Error.ErrorDecodeFailed, detector.DetectAndDecodeSync(new byte[] { 1, 2, 3 }).Error);
                Assert.AreEqual(Error.ErrorInvalidHandle,
                    Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(new QrcodeDetectorOptions(logger))).ErrorCode);
            }
            finally
            {
                logger.OnLogEvent -= onCustom;
                QrcodeLog.OnLogEvent -= onRuntime;
            }

            Assert.AreEqual(1, customEvents.Count);
            Assert.AreEqual(0, runtimeEvents.Count);
        }

        [Test]
        public void ReentrantDisposeInsideDetectorCreatedCallbackCompletesCleanly()
        {
            var gate = new object();
            var runtimeEvents = new List<QrcodeLogEvent>();
            var customEvents = new List<QrcodeLogEvent>();
            bool triggered = false;
            using var logger = new QrcodeLogger(Level.Info);
            QrcodeLog.LogEventHandler onRuntime = ev => { lock (gate) runtimeEvents.Add(ev); };
            QrcodeLog.LogEventHandler onCustom = ev =>
            {
                lock (gate) customEvents.Add(ev);
                if (ev.Level == Level.Info && ev.Operation == "zzt_qrcode_create_detector_with_options" && !triggered)
                {
                    triggered = true;
                    logger.Dispose();
                }
            };

            Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(Level.Verbose));
            QrcodeLog.OnLogEvent += onRuntime;
            logger.OnLogEvent += onCustom;
            try
            {
                using var detector = new QrcodeDetector(new QrcodeDetectorOptions(logger));
                Assert.IsTrue(triggered);
                Assert.IsTrue(logger.IsDisposed);
                AssertDecodedHello(detector.DetectAndDecodeSync(RenderQrPixels(QrV1Hello, Format.Gray), Format.Gray, 232, 232, 0));
            }
            finally
            {
                logger.OnLogEvent -= onCustom;
                QrcodeLog.OnLogEvent -= onRuntime;
            }

            Assert.AreEqual(1, customEvents.Count);
            Assert.AreEqual(0, runtimeEvents.Count);
            Assert.AreEqual(Error.ErrorInvalidHandle,
                Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(new QrcodeDetectorOptions(logger))).ErrorCode);
        }

        [Test]
        public void ConcurrentLoggerDisposeAndDetectorCreationRaceSafely()
        {
            for (int round = 0; round < 6; ++round)
            {
                using var logger = new QrcodeLogger(Level.Info);
                int callbacks = 0;
                QrcodeLog.LogEventHandler onLog = _ => Interlocked.Increment(ref callbacks);
                logger.OnLogEvent += onLog;

                using var start = new ManualResetEventSlim(false);
                using var firstAttempt = new ManualResetEventSlim(false);
                Exception unexpected = null;
                var options = new QrcodeDetectorOptions(logger);

                Task RunCreator() => Task.Run(() =>
                {
                    start.Wait();
                    for (int i = 0; i < 8; ++i)
                    {
                        firstAttempt.Set();
                        try
                        {
                            using (new QrcodeDetector(options)) { }
                        }
                        catch (QrcodeInitializationException ex) when (ex.ErrorCode == Error.ErrorInvalidHandle)
                        {
                            break;
                        }
                        catch (Exception ex)
                        {
                            Interlocked.CompareExchange(ref unexpected, ex, null);
                            break;
                        }
                    }
                });

                var tasks = new[]
                {
                    RunCreator(),
                    RunCreator(),
                    Task.Run(() =>
                    {
                        start.Wait();
                        firstAttempt.Wait(TimeSpan.FromSeconds(5));
                        Thread.Yield();
                        logger.Dispose();
                    })
                };

                try
                {
                    start.Set();
                    Assert.IsTrue(Task.WaitAll(tasks, TimeSpan.FromSeconds(10)));
                }
                finally
                {
                    start.Set();
                    firstAttempt.Set();
                    try { Task.WaitAll(tasks, TimeSpan.FromSeconds(5)); } catch (AggregateException) { }
                }

                Assert.IsNull(unexpected);
                Assert.IsTrue(logger.IsDisposed);
                Assert.AreEqual(Error.ErrorInvalidHandle,
                    Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(options)).ErrorCode);
            }
        }

        [Test]
        public void LifecycleCleanupDisposesCustomLoggersAndDropsQueuedMainThreadEvents()
        {
            var syncCtx = new ManualSynchronizationContext();
            QrcodeLog.SetMainThreadForTesting(Thread.CurrentThread.ManagedThreadId + 1000, syncCtx);
            var gate = new object();
            var customMain1 = new List<QrcodeLogEvent>();
            var runtimeMain = new List<QrcodeLogEvent>();
            QrcodeLog.LogEventHandler onRuntime = ev => { lock (gate) runtimeMain.Add(ev); };

            QrcodeLog.OnLogEventMainThread += onRuntime;
            using var logger1 = new QrcodeLogger(Level.Info);
            logger1.OnLogEventMainThread += ev => { lock (gate) customMain1.Add(ev); };
            using var liveDetector = new QrcodeDetector(new QrcodeDetectorOptions(logger1));
            Assert.IsTrue(syncCtx.Count > 0);
            Assert.IsFalse(logger1.IsDisposed);

            QrcodeLog.SimulateApplicationQuitting();
            Assert.IsTrue(logger1.IsDisposed);
            syncCtx.Drain();
            Assert.AreEqual(0, customMain1.Count);
            Assert.AreEqual(0, runtimeMain.Count);
            Assert.AreEqual(Error.ErrorInvalidHandle,
                Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(new QrcodeDetectorOptions(logger1))).ErrorCode);
            AssertDecodedHello(liveDetector.DetectAndDecodeSync(RenderQrPixels(QrV1Hello, Format.Gray), Format.Gray, 232, 232, 0));

            QrcodeLog.SimulateSubsystemRegistration();
            using var logger2 = new QrcodeLogger(Level.Info);
            var customMain2 = new List<QrcodeLogEvent>();
            logger2.OnLogEventMainThread += ev => { lock (gate) customMain2.Add(ev); };
            using (new QrcodeDetector(new QrcodeDetectorOptions(logger2))) { }
            syncCtx.Drain();
            Assert.AreEqual(2, customMain2.Count);

            using (new QrcodeDetector(new QrcodeDetectorOptions(logger2))) { }
            Assert.IsTrue(syncCtx.Count > 0);
            QrcodeLog.SimulateSubsystemRegistration();
            Assert.IsTrue(logger2.IsDisposed);
            syncCtx.Drain();
            Assert.AreEqual(2, customMain2.Count);
            Assert.AreEqual(Error.ErrorInvalidHandle,
                Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(new QrcodeDetectorOptions(logger2))).ErrorCode);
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
