using System;
using System.Collections.Generic;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using NUnit.Framework;
using Unity.Collections;
using UnityEngine;
using static ZZT.QRCode.Tests.QrcodeTestFixtures;
using Error = ZZT.QRCode.QrcodeResults.ErrorCode;
using Format = ZZT.QRCode.QrcodeDetector.PixelFormat;
using Ownership = ZZT.QRCode.QrcodeDetector.InputOwnership;
using RowOrder = ZZT.QRCode.QrcodeDetector.RowOrder;

namespace ZZT.QRCode.Tests
{
    [TestFixture]
    public class QrcodeFrameProcessorTests
    {
        private const long ClockFrequency = 1_000_000L;
        private static readonly TimeSpan JoinTimeout = TimeSpan.FromSeconds(30);
        private static readonly TimeSpan EventTimeout = TimeSpan.FromSeconds(10);

        private static QrcodeFrameProcessor Create(
            QrcodeDetector detector,
            QrcodeFrameProcessorOptions options,
            Action<QrcodeResults> onResult,
            QueuedScheduler scheduler,
            Func<long> timestampProvider = null,
            SynchronizationContext mainThreadContext = null) =>
            new QrcodeFrameProcessor(detector, options, onResult,
                timestampProvider ?? (() => 0L), ClockFrequency, mainThreadContext, scheduler.Schedule);

        private static void CheckQr(QrcodeResults result, string text = "HELLO")
        {
            Assert.AreEqual(Error.OK, result.Error);
            Assert.AreEqual(1, result.Results.Length);
            Assert.AreEqual(text, result.Results[0].Text);
            Assert.AreEqual(3, result.Results[0].Points.Length);
        }

        private static void CheckBytes(byte[] expected, byte[] actual)
        {
            Assert.IsNotNull(actual);
            Assert.AreEqual(expected.Length, actual.Length);
            for (int i = 0; i < expected.Length; i++)
            {
                Assert.AreEqual(expected[i], actual[i], $"Byte {i} differs.");
            }
        }

        private static FakeNativeBridge HelloBridge() =>
            new FakeNativeBridge { Size = 1, Text = "HELLO", Points = new float[6] };

        private static void AssertPointsMatch(QrcodeResults.ResultPoint[] expected,
            QrcodeResults.ResultPoint[] actual, float tolerance)
        {
            Assert.AreEqual(expected.Length, actual.Length);
            for (int i = 0; i < expected.Length; i++)
            {
                Assert.IsTrue(Math.Abs(expected[i].X - actual[i].X) <= tolerance, $"Point {i} X differs.");
                Assert.IsTrue(Math.Abs(expected[i].Y - actual[i].Y) <= tolerance, $"Point {i} Y differs.");
            }
        }

        [Test]
        public void OptionsRejectInvalidMaxFpsAndStatsStartAtZero()
        {
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();

            using (var processor = Create(detector, new QrcodeFrameProcessorOptions(), _ => { }, scheduler))
            {
                var stats = processor.GetStats();
                Assert.AreEqual(0L, stats.SubmittedFrames);
                Assert.AreEqual(0L, stats.AcceptedFrames);
                Assert.AreEqual(0L, stats.ProcessedFrames);
                Assert.AreEqual(0L, stats.DroppedFrames);
                Assert.AreEqual(0L, stats.ReplacedFrames);
                Assert.AreEqual(0L, stats.FailedFrames);
                Assert.AreEqual(TimeSpan.Zero, stats.LastProcessingDuration);
                Assert.IsFalse(processor.IsDisposed);
            }

            foreach (double maxFps in new[] { -0.001, double.NaN, double.PositiveInfinity, double.NegativeInfinity })
            {
                Assert.Throws<ArgumentOutOfRangeException>(() =>
                    Create(detector, new QrcodeFrameProcessorOptions { MaxFps = maxFps }, _ => { }, scheduler));
            }

            Assert.IsFalse(detector.IsDisposed);
            Assert.AreEqual(0, scheduler.PendingCount);
        }

        [Test]
        public void DropIfBusyDropsBeforeReadingOrDecodingInputs()
        {
            using var entered = new ManualResetEventSlim(false);
            using var release = new ManualResetEventSlim(false);
            var bridge = HelloBridge();
            bridge.OnDecode = () =>
            {
                entered.Set();
                release.Wait(EventTimeout);
            };
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                BackpressureStrategy = QrcodeFrameBackpressureStrategy.DropIfBusy,
                SkipUnchangedWebCamFrames = false
            }, collector.Callback, scheduler);

            const int width = 96;
            const int height = 96;
            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                Frame = RenderQrColor32(QrV1Hello, width, height, 8, 8, 2, 4, true)
            };

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            var worker = scheduler.StartNext();
            Assert.IsTrue(entered.Wait(EventTimeout), "The in-flight decode never started.");

            Assert.AreEqual(QrcodeFrameSubmitResult.DroppedBusy, processor.Submit(source));
            int releasedBorrowed = 0;
            Assert.AreEqual(QrcodeFrameSubmitResult.DroppedBusy, processor.Submit(
                new byte[4], Format.Gray, 2, 2, 0, RowOrder.TopDown, Ownership.Borrow, () => releasedBorrowed++));

            var texture = new Texture2D(2, 2, TextureFormat.RGBA32, false);
            try
            {
                Assert.AreEqual(QrcodeFrameSubmitResult.DroppedBusy, processor.Submit(texture));
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(texture);
            }

            Assert.AreEqual(1, source.GetPixels32CallCount);
            Assert.AreEqual(0, releasedBorrowed);
            Assert.AreEqual(1, bridge.DecodeCalls);

            release.Set();
            scheduler.Join(worker);
            scheduler.RunAll();

            Assert.AreEqual(1, collector.Count);
            CheckQr(collector[0]);
            var stats = processor.GetStats();
            Assert.AreEqual(4L, stats.SubmittedFrames);
            Assert.AreEqual(1L, stats.AcceptedFrames);
            Assert.AreEqual(3L, stats.DroppedFrames);
            Assert.AreEqual(1L, stats.ProcessedFrames);
            Assert.AreEqual(0L, stats.ReplacedFrames);
        }

        [Test]
        public void KeepLatestReplacesPendingFrameAndReleasesResources()
        {
            using var entered = new ManualResetEventSlim(false);
            using var release = new ManualResetEventSlim(false);
            var bridge = HelloBridge();
            bridge.OnDecode = () =>
            {
                entered.Set();
                release.Wait(EventTimeout);
            };
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                BackpressureStrategy = QrcodeFrameBackpressureStrategy.KeepLatest
            }, collector.Callback, scheduler);

            int releasedA = 0;
            int releasedB = 0;
            int releasedC = 0;
            byte[] a = { 1, 1, 1, 1 };
            byte[] b = { 2, 2, 2, 2 };
            byte[] c = { 3, 3, 3, 3 };

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                a, Format.Gray, 2, 2, 0, RowOrder.TopDown, Ownership.Borrow, () => releasedA++));
            var worker = scheduler.StartNext();
            Assert.IsTrue(entered.Wait(EventTimeout), "The in-flight decode never started.");

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                b, Format.Gray, 2, 2, 0, RowOrder.TopDown, Ownership.Borrow, () => releasedB++));
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                c, Format.Gray, 2, 2, 0, RowOrder.TopDown, Ownership.Borrow, () => releasedC++));

            Assert.AreEqual(1, releasedB, "Replacing a pending frame must release it immediately.");
            Assert.AreEqual(0, releasedC);
            Assert.AreEqual(0, releasedA);

            release.Set();
            scheduler.Join(worker);
            scheduler.RunAll();

            Assert.AreEqual(1, releasedA);
            Assert.AreEqual(1, releasedC);
            Assert.AreEqual(2, bridge.DecodeCalls, "Only the first and latest frames should decode.");
            CheckBytes(c, bridge.LastPixels);
            Assert.AreEqual(2, collector.Count, "Both the in-flight frame and its latest successor deliver results.");

            var stats = processor.GetStats();
            Assert.AreEqual(3L, stats.SubmittedFrames);
            Assert.AreEqual(3L, stats.AcceptedFrames);
            Assert.AreEqual(0L, stats.DroppedFrames);
            Assert.AreEqual(1L, stats.ReplacedFrames);
            Assert.AreEqual(2L, stats.ProcessedFrames);
            Assert.IsTrue(stats.LastProcessingDuration >= TimeSpan.Zero);
        }

        [Test]
        public void MaxFpsThrottlesUsingMonotonicClock()
        {
            var bridge = HelloBridge();
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            var clock = new FakeClock();
            const int width = 96;
            const int height = 96;
            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                Frame = RenderQrColor32(QrV1Hello, width, height, 8, 8, 2, 4, true)
            };

            using var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                MaxFps = 10.0,
                SkipUnchangedWebCamFrames = false
            }, collector.Callback, scheduler, () => clock.Now);

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            scheduler.RunAll();
            Assert.AreEqual(1, collector.Count);

            clock.Now = 99_999L;
            Assert.AreEqual(QrcodeFrameSubmitResult.DroppedThrottled, processor.Submit(source));
            Assert.AreEqual(1, source.GetPixels32CallCount, "Throttled frames must not read pixels.");

            clock.Now = 100_000L;
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            scheduler.RunAll();
            Assert.AreEqual(2, collector.Count);

            var stats = processor.GetStats();
            Assert.AreEqual(3L, stats.SubmittedFrames);
            Assert.AreEqual(2L, stats.AcceptedFrames);
            Assert.AreEqual(1L, stats.DroppedFrames);
            Assert.AreEqual(2L, stats.ProcessedFrames);
        }

        [Test]
        public void WebCamReusesBuffersSkipsUnchangedAndHonorsMirroring()
        {
            var bridge = HelloBridge();
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            const int width = 96;
            const int height = 96;
            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                DidUpdateThisFrame = false,
                Frame = RenderQrColor32(QrV1Hello, width, height, 8, 8, 2, 4, true)
            };

            using var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                SkipUnchangedWebCamFrames = true
            }, collector.Callback, scheduler);

            Assert.AreEqual(QrcodeFrameSubmitResult.DroppedUnchanged, processor.Submit(source));
            Assert.AreEqual(0, source.GetPixels32CallCount);

            source.DidUpdateThisFrame = true;
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            Assert.AreEqual(1, source.GetPixels32CallCount);
            var firstBuffer = source.LastBuffer;
            Assert.IsNotNull(firstBuffer);
            scheduler.RunAll();
            Assert.AreEqual((int)RowOrder.BottomUp, bridge.LastRowOrder);

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            Assert.IsTrue(ReferenceEquals(firstBuffer, source.LastBuffer), "The reusable buffer was not recycled.");
            scheduler.RunAll();
            Assert.AreEqual((int)RowOrder.BottomUp, bridge.LastRowOrder);

            source.VideoVerticallyMirrored = true;
            source.Frame = RenderQrColor32(QrV1Hello, width, height, 8, 8, 2, 4, false);
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            scheduler.RunAll();
            Assert.AreEqual((int)RowOrder.TopDown, bridge.LastRowOrder);

            const int wide = 128;
            const int tall = 96;
            source.Width = wide;
            source.Height = tall;
            source.Frame = RenderQrColor32(QrV1Hello, wide, tall, 8, 8, 2, 4, false);
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            scheduler.RunAll();
            Assert.IsNotNull(source.LastBuffer);
            Assert.IsTrue(source.LastBuffer.Length >= wide * tall, "The buffer was not grown for the new resolution.");

            var stats = processor.GetStats();
            Assert.AreEqual(5L, stats.SubmittedFrames);
            Assert.AreEqual(4L, stats.AcceptedFrames);
            Assert.AreEqual(1L, stats.DroppedFrames);
            Assert.AreEqual(4L, stats.ProcessedFrames);
            Assert.AreEqual(4, collector.Count);
        }

        [Test]
        public void WebCamKeepLatestNeverOverwritesTheInFlightBuffer()
        {
            using var entered = new ManualResetEventSlim(false);
            using var release = new ManualResetEventSlim(false);
            var bridge = HelloBridge();
            bridge.OnDecode = () =>
            {
                entered.Set();
                release.Wait(EventTimeout);
            };
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            const int width = 96;
            const int height = 96;
            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                Frame = RenderQrColor32(QrV1Hello, width, height, 8, 8, 2, 4, true)
            };

            using var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                BackpressureStrategy = QrcodeFrameBackpressureStrategy.KeepLatest,
                SkipUnchangedWebCamFrames = false
            }, collector.Callback, scheduler);

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            var worker = scheduler.StartNext();
            Assert.IsTrue(entered.Wait(EventTimeout), "The in-flight decode never started.");
            var inFlightBuffer = source.LastBuffer;

            var secondFrame = RenderQrColor32(QrV1Hello, width, height, 12, 12, 2, 4, true);
            source.Frame = secondFrame;
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            var pendingBuffer = source.LastBuffer;
            Assert.IsFalse(ReferenceEquals(inFlightBuffer, pendingBuffer),
                "A pending frame reused the buffer that is still being decoded.");

            release.Set();
            scheduler.Join(worker);
            scheduler.RunAll();

            CheckBytes(MemoryMarshal.AsBytes(secondFrame.AsSpan()).ToArray(), bridge.LastPixels);

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source));
            var recycled = source.LastBuffer;
            Assert.IsTrue(ReferenceEquals(recycled, inFlightBuffer) || ReferenceEquals(recycled, pendingBuffer),
                "The processor did not recycle a double-buffer slot.");
            scheduler.RunAll();
        }

        [Test]
        public void InvalidInputsAreRejectedBeforeDecodingOrReadingPixels()
        {
            var bridge = HelloBridge();
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions(), collector.Callback, scheduler);

            var destroyedTexture = new Texture2D(2, 2, TextureFormat.RGBA32, false);
            UnityEngine.Object.DestroyImmediate(destroyedTexture);
            var unreadableTexture = new Texture2D(2, 2, TextureFormat.RGBA32, false);
            unreadableTexture.Apply(false, true);
            var disposedArray = new NativeArray<byte>(new byte[4], Allocator.Persistent);
            disposedArray.Dispose();
            var destroyedCamera = new WebCamTexture(2, 2);
            UnityEngine.Object.DestroyImmediate(destroyedCamera);
            var invalidSource = new FakeWebCamFrameSource { Width = 0, Height = 2, Frame = new Color32[0] };

            long expectedSubmitted = 0;
            void Reject(Func<QrcodeFrameSubmitResult> submit)
            {
                Assert.AreEqual(QrcodeFrameSubmitResult.RejectedInvalidArgument, submit());
                expectedSubmitted++;
            }

            try
            {
                Reject(() => processor.Submit((Texture2D)null));
                Reject(() => processor.Submit(destroyedTexture));
                Reject(() => processor.Submit(unreadableTexture));
                Reject(() => processor.Submit(default(NativeArray<byte>), Format.Gray, 2, 2));
                Reject(() => processor.Submit(disposedArray, Format.Gray, 2, 2));
                Reject(() => processor.Submit((byte[])null, Format.Gray, 2, 2));
                Reject(() => processor.Submit(new byte[4], Format.Gray, 0, 2));
                Reject(() => processor.Submit(new byte[4], Format.Gray, 2, 2, -1));
                Reject(() => processor.Submit(new byte[4], (Format)99, 2, 2));
                Reject(() => processor.Submit(invalidSource));
                Reject(() => processor.Submit((WebCamTexture)null));
                Reject(() => processor.Submit(destroyedCamera));

                Assert.AreEqual(0, invalidSource.GetPixels32CallCount);
                Assert.AreEqual(0, bridge.DecodeCalls);
                Assert.AreEqual(0, scheduler.PendingCount);
                Assert.AreEqual(0, collector.Count);
                var stats = processor.GetStats();
                Assert.AreEqual(expectedSubmitted, stats.SubmittedFrames);
                Assert.AreEqual(0L, stats.DroppedFrames);
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(unreadableTexture);
            }
        }

        [Test]
        public void CopyOwnershipReleasesImmediatelyAndDecodesASnapshot()
        {
            var bridge = HelloBridge();
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions(), collector.Callback, scheduler);

            byte[] pixels = { 10, 20, 30, 40 };
            var expected = (byte[])pixels.Clone();
            int released = 0;

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                pixels, Format.Gray, 2, 2, 0, RowOrder.TopDown, Ownership.Copy, () => released++));
            Assert.AreEqual(1, released, "Copy ownership must release the caller buffer immediately.");

            Array.Clear(pixels, 0, pixels.Length);
            scheduler.RunAll();

            CheckQr(collector[0]);
            CheckBytes(expected, bridge.LastPixels);
            Assert.AreEqual(1L, processor.GetStats().ProcessedFrames);
        }

        [Test]
        public void BorrowOwnershipKeepsTheFrameUntilDecodeCompletes()
        {
            using var entered = new ManualResetEventSlim(false);
            using var release = new ManualResetEventSlim(false);
            var bridge = HelloBridge();
            bridge.OnDecode = () =>
            {
                entered.Set();
                release.Wait(EventTimeout);
            };
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions(), collector.Callback, scheduler);

            int released = 0;
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                new byte[] { 1, 2, 3, 4 }, Format.Gray, 2, 2, 0, RowOrder.TopDown,
                Ownership.Borrow, () => released++));
            var worker = scheduler.StartNext();
            Assert.IsTrue(entered.Wait(EventTimeout), "The decode never started.");
            Assert.AreEqual(0, released, "Borrow ownership must not release the frame while it is decoding.");

            release.Set();
            scheduler.Join(worker);
            scheduler.RunAll();

            Assert.AreEqual(1, released);
            Assert.AreEqual(1, collector.Count);
        }

        [Test]
        public void DisposeReleasesPendingFrameSuppressesCallbacksAndKeepsDetectorUsable()
        {
            using var entered = new ManualResetEventSlim(false);
            using var release = new ManualResetEventSlim(false);
            var bridge = HelloBridge();
            bridge.OnDecode = () =>
            {
                entered.Set();
                release.Wait(EventTimeout);
            };
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                BackpressureStrategy = QrcodeFrameBackpressureStrategy.KeepLatest
            }, collector.Callback, scheduler);

            int releasedA = 0;
            int releasedB = 0;
            int releasedC = 0;
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                new byte[] { 1, 2, 3, 4 }, Format.Gray, 2, 2, 0, RowOrder.TopDown,
                Ownership.Borrow, () => releasedA++));
            var worker = scheduler.StartNext();
            Assert.IsTrue(entered.Wait(EventTimeout), "The decode never started.");

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                new byte[] { 5, 6, 7, 8 }, Format.Gray, 2, 2, 0, RowOrder.TopDown,
                Ownership.Borrow, () => releasedB++));

            Task disposeTask = Task.Run(() => processor.Dispose());
            Assert.IsTrue(disposeTask.Wait(EventTimeout), "Dispose blocked on the in-flight decode.");
            Assert.IsFalse(disposeTask.IsFaulted);
            Assert.IsTrue(processor.IsDisposed);
            Assert.AreEqual(1, releasedB, "Dispose must release the pending frame immediately.");
            Assert.AreEqual(0, releasedA);
            Assert.IsFalse(detector.IsDisposed);

            Assert.AreEqual(QrcodeFrameSubmitResult.DroppedClosed, processor.Submit(
                new byte[] { 9, 9, 9, 9 }, Format.Gray, 2, 2, 0, RowOrder.TopDown,
                Ownership.Borrow, () => releasedC++));
            Assert.AreEqual(0, releasedC);

            release.Set();
            scheduler.Join(worker);
            scheduler.RunAll();

            Assert.AreEqual(1, releasedA);
            Assert.AreEqual(0, collector.Count, "Callbacks queued before Dispose must be suppressed.");
            CheckQr(detector.DetectAndDecodeSync(new byte[] { 1, 2, 3, 4 }, Format.Gray, 2, 2, 0));
            processor.Dispose();
            Assert.IsTrue(processor.IsDisposed);
        }

        [Test]
        public void DecodeErrorsAreForwardedAndCallbackExceptionsAreIsolated()
        {
            var bridge = HelloBridge();
            bridge.SizeError = (int)Error.ErrorInternal;
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using (var processor = Create(detector, new QrcodeFrameProcessorOptions(), collector.Callback, scheduler))
            {
                Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                    new byte[4], Format.Gray, 2, 2));
                scheduler.RunAll();

                Assert.AreEqual(1, collector.Count);
                Assert.AreEqual(Error.ErrorInternal, collector[0].Error);
                var stats = processor.GetStats();
                Assert.AreEqual(1L, stats.ProcessedFrames);
                Assert.AreEqual(1L, stats.FailedFrames);
            }

            bridge.SizeError = 0;
            var throwingScheduler = new QueuedScheduler();
            using (var throwing = Create(detector, new QrcodeFrameProcessorOptions(),
                       _ => throw new InvalidOperationException("callback failed"), throwingScheduler))
            {
                Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, throwing.Submit(
                    new byte[4], Format.Gray, 2, 2));
                throwingScheduler.RunAll();
                Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, throwing.Submit(
                    new byte[4], Format.Gray, 2, 2));
                throwingScheduler.RunAll();

                var stats = throwing.GetStats();
                Assert.AreEqual(2L, stats.ProcessedFrames);
                Assert.AreEqual(0L, stats.FailedFrames);
            }
        }

        [Test]
        public void DeliverOnMainThreadPostsToTheInjectedContext()
        {
            int savedThreadId = QrcodeLog.MainThreadId;
            SynchronizationContext savedContext = QrcodeLog.MainThreadContext;
            var context = new ManualSynchronizationContext();
            var bridge = HelloBridge();
            using var detector = new QrcodeDetector(bridge);

            try
            {
                QrcodeLog.SetMainThreadForTesting(Thread.CurrentThread.ManagedThreadId, context);
                var scheduler = new QueuedScheduler();
                var collector = new ResultCollector();
                var texture = new Texture2D(2, 2, TextureFormat.RGBA32, false);
                try
                {
                    using var processor = Create(detector, new QrcodeFrameProcessorOptions
                    {
                        DeliverOnMainThread = true
                    }, collector.Callback, scheduler, mainThreadContext: context);

                    Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(texture));
                    scheduler.RunAll();

                    Assert.AreEqual(0, collector.Count, "The worker thread must not invoke the callback directly.");
                    Assert.AreEqual(1, context.Count);
                    context.Drain();
                    Assert.AreEqual(1, collector.Count);
                    CheckQr(collector[0]);
                }
                finally
                {
                    UnityEngine.Object.DestroyImmediate(texture);
                }

                var directScheduler = new QueuedScheduler();
                var directCollector = new ResultCollector();
                var directTexture = new Texture2D(2, 2, TextureFormat.RGBA32, false);
                try
                {
                    using var processor = Create(detector, new QrcodeFrameProcessorOptions
                    {
                        DeliverOnMainThread = true
                    }, directCollector.Callback, directScheduler, mainThreadContext: null);

                    Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(directTexture));
                    directScheduler.RunAll();

                    Assert.AreEqual(1, directCollector.Count, "A null context must fall back to direct delivery.");
                    CheckQr(directCollector[0]);
                }
                finally
                {
                    UnityEngine.Object.DestroyImmediate(directTexture);
                }
            }
            finally
            {
                QrcodeLog.SetMainThreadForTesting(savedThreadId, savedContext);
            }
        }

        [Test]
        public void RealNativeDecodesTextureAndNativeArray()
        {
            using var detector = new QrcodeDetector();
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions(), collector.Callback, scheduler);

            const int width = 320;
            const int height = 240;
            var texture = new Texture2D(width, height, TextureFormat.RGBA32, false);
            texture.LoadRawTextureData(RenderQrOnCanvas(QrV1Hello, Format.RGBA, width, height, 24, 20, 4, 4, true));
            texture.Apply(false, false);

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(texture));
            UnityEngine.Object.DestroyImmediate(texture);
            scheduler.RunAll();

            Assert.AreEqual(1, collector.Count);
            CheckQr(collector[0]);

            var pixels = new NativeArray<byte>(RenderQrPixels(QrV1Hello, Format.Gray), Allocator.Persistent);
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                pixels, Format.Gray, 232, 232));
            for (int i = 0; i < pixels.Length; i++)
            {
                pixels[i] = 0;
            }

            pixels.Dispose();
            scheduler.RunAll();

            Assert.AreEqual(2, collector.Count);
            CheckQr(collector[1]);

            processor.Dispose();
            Assert.IsFalse(detector.IsDisposed, "The processor must not dispose the borrowed detector.");
            CheckQr(detector.DetectAndDecodeSync(RenderQrPixels(QrV1Hello, Format.Gray), Format.Gray, 232, 232, 0));
        }

        [Test]
        public void RoiRejectionsAndDropsDoNotCopyOrRelease()
        {
            var bridge = HelloBridge();
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                SkipUnchangedWebCamFrames = false
            }, collector.Callback, scheduler);

            var invalid = new QrcodeRegion(3, 0, 2, 2);
            int released = 0;
            byte[] pixels = new byte[4];
            Assert.AreEqual(QrcodeFrameSubmitResult.RejectedInvalidArgument, processor.Submit(
                pixels, Format.Gray, 2, 2, 0, invalid, RowOrder.TopDown, Ownership.Borrow, () => released++));
            Assert.AreEqual(0, released);

            var source = new FakeWebCamFrameSource { Width = 2, Height = 2, Frame = new Color32[4] };
            Assert.AreEqual(QrcodeFrameSubmitResult.RejectedInvalidArgument, processor.Submit(source, invalid));
            Assert.AreEqual(0, source.GetPixels32CallCount);

            var array = new NativeArray<byte>(pixels, Allocator.Persistent);
            try
            {
                Assert.AreEqual(QrcodeFrameSubmitResult.RejectedInvalidArgument,
                    processor.Submit(array, Format.Gray, 2, 2, invalid));
            }
            finally
            {
                array.Dispose();
            }

            var texture = new Texture2D(2, 2, TextureFormat.RGBA32, false);
            try
            {
                Assert.AreEqual(QrcodeFrameSubmitResult.RejectedInvalidArgument, processor.Submit(texture, invalid));
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(texture);
            }

            Assert.AreEqual(0, bridge.DecodeCalls);
            Assert.AreEqual(0, scheduler.PendingCount);
            var stats = processor.GetStats();
            Assert.AreEqual(4L, stats.SubmittedFrames);
            Assert.AreEqual(0L, stats.DroppedFrames);

            using var entered = new ManualResetEventSlim(false);
            using var release = new ManualResetEventSlim(false);
            var busyBridge = HelloBridge();
            busyBridge.OnDecode = () =>
            {
                entered.Set();
                release.Wait(EventTimeout);
            };
            using var busyDetector = new QrcodeDetector(busyBridge);
            var busyScheduler = new QueuedScheduler();
            using var busyProcessor = Create(busyDetector, new QrcodeFrameProcessorOptions(), _ => { },
                busyScheduler);
            int busyReleased = 0;
            var busyPixels = new byte[16];
            var busyRegion = new QrcodeRegion(0, 0, 2, 2);
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, busyProcessor.Submit(
                busyPixels, Format.Gray, 4, 4, 0, busyRegion, RowOrder.TopDown, Ownership.Borrow,
                () => busyReleased++));
            var worker = busyScheduler.StartNext();
            Assert.IsTrue(entered.Wait(EventTimeout));
            Assert.AreEqual(QrcodeFrameSubmitResult.DroppedBusy, busyProcessor.Submit(
                busyPixels, Format.Gray, 4, 4, 0, busyRegion, RowOrder.TopDown, Ownership.Copy,
                () => busyReleased++));
            Assert.AreEqual(0, busyReleased);
            release.Set();
            busyScheduler.Join(worker);
            busyScheduler.RunAll();
            Assert.AreEqual(1, busyReleased);

            var clock = new FakeClock();
            var throttleBridge = HelloBridge();
            using var throttleDetector = new QrcodeDetector(throttleBridge);
            var throttleScheduler = new QueuedScheduler();
            using var throttleProcessor = Create(throttleDetector, new QrcodeFrameProcessorOptions
            {
                MaxFps = 10.0
            }, _ => { }, throttleScheduler, () => clock.Now);
            int throttleReleased = 0;
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, throttleProcessor.Submit(
                busyPixels, Format.Gray, 4, 4, 0, busyRegion, RowOrder.TopDown, Ownership.Borrow, () => { }));
            throttleScheduler.RunAll();
            clock.Now = 99_999L;
            Assert.AreEqual(QrcodeFrameSubmitResult.DroppedThrottled, throttleProcessor.Submit(
                busyPixels, Format.Gray, 4, 4, 0, busyRegion, RowOrder.TopDown, Ownership.Copy,
                () => throttleReleased++));
            Assert.AreEqual(0, throttleReleased);

            throttleProcessor.Dispose();
            int closedReleased = 0;
            Assert.AreEqual(QrcodeFrameSubmitResult.DroppedClosed, throttleProcessor.Submit(
                busyPixels, Format.Gray, 4, 4, 0, busyRegion, RowOrder.TopDown, Ownership.Copy,
                () => closedReleased++));
            Assert.AreEqual(0, closedReleased);
        }

        [Test]
        public void RoiCopySnapshotsOnlyRegionBytesAndReleaseContracts()
        {
            var bridge = HelloBridge();
            using var detector = new QrcodeDetector(bridge);
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions(), collector.Callback, scheduler);

            var pixels = new byte[22]; // 4x4 Gray8 with a 6-byte stride.
            for (int i = 0; i < pixels.Length; i++)
            {
                pixels[i] = (byte)i;
            }

            var region = new QrcodeRegion(1, 1, 2, 2);
            int copyReleased = 0;
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                pixels, Format.Gray, 4, 4, 6, region, RowOrder.TopDown, Ownership.Copy, () => copyReleased++));
            Assert.AreEqual(1, copyReleased, "Copy must release the caller buffer immediately.");
            Array.Clear(pixels, 0, pixels.Length);
            scheduler.RunAll();

            CheckQr(collector[0]);
            Assert.IsTrue(new byte[] { 7, 8, 13, 14 }.SequenceEqual(bridge.LastPixels));
            Assert.AreEqual(0, bridge.LastStride);

            int borrowReleased = 0;
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                pixels, Format.Gray, 4, 4, 6, region, RowOrder.TopDown, Ownership.Borrow,
                () => borrowReleased++));
            Assert.AreEqual(0, borrowReleased);
            scheduler.RunAll();
            Assert.AreEqual(1, borrowReleased);
            Assert.AreEqual(2, collector.Count);
        }

        [Test]
        public void KeepLatestSwitchesRoiAndDecodesTheLatestRealNativeFrame()
        {
            using var detector = new QrcodeDetector();
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                BackpressureStrategy = QrcodeFrameBackpressureStrategy.KeepLatest
            }, collector.Callback, scheduler);

            const int width = 640;
            const int height = 480;
            byte[] canvas = RenderQrPairOnCanvas(QrV1Hello, 24, 20, QrV2Test, 360, 180, Format.RGBA,
                width, height, 8, 4, false);
            var first = new QrcodeRegion(16, 12, 248, 248);
            var replaced = new QrcodeRegion(0, 0, 64, 64);
            var latest = new QrcodeRegion(352, 172, 280, 280);

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                canvas, Format.RGBA, width, height, 0, first, RowOrder.TopDown, Ownership.Copy));
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                canvas, Format.RGBA, width, height, 0, replaced, RowOrder.TopDown, Ownership.Copy));
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(
                canvas, Format.RGBA, width, height, 0, latest, RowOrder.TopDown, Ownership.Copy));

            var stats = processor.GetStats();
            Assert.AreEqual(1L, stats.ReplacedFrames);
            Assert.AreEqual(0L, stats.DroppedFrames);

            scheduler.RunAll();
            Assert.AreEqual(2, collector.Count);
            Assert.AreEqual(Error.OK, collector[0].Error);
            Assert.AreEqual("HELLO", collector[0].Results[0].Text);
            Assert.AreEqual(Error.OK, collector[1].Error);
            Assert.AreEqual("ZZT-QRCODE-V2-TEST-001", collector[1].Results[0].Text);
            foreach (var point in collector[1].Results[0].Points)
            {
                Assert.IsTrue(point.X >= 340f && point.Y >= 160f,
                    $"Point {point} is not in full-frame coordinates.");
            }
        }

        [Test]
        public void TextureAndCameraRoiSubmissionsDecodeFullFrameCoordinates()
        {
            using var detector = new QrcodeDetector();
            var scheduler = new QueuedScheduler();
            var collector = new ResultCollector();
            using var processor = Create(detector, new QrcodeFrameProcessorOptions
            {
                SkipUnchangedWebCamFrames = false
            }, collector.Callback, scheduler);

            const int width = 320;
            const int height = 240;
            const int offsetX = 24, offsetY = 20, block = 116;
            var region = new QrcodeRegion(offsetX - 4, offsetY - 4, block + 8, block + 8);
            byte[] bottomUp = RenderQrOnCanvas(QrV1Hello, Format.RGBA, width, height, offsetX, offsetY,
                4, 4, true);
            var reference = detector.DetectAndDecodeSync(bottomUp, Format.RGBA, width, height, 0,
                RowOrder.BottomUp);
            CheckQr(reference);

            var texture = new Texture2D(width, height, TextureFormat.RGBA32, false);
            try
            {
                texture.LoadRawTextureData(bottomUp);
                texture.Apply(false, false);
                byte[] before = texture.GetRawTextureData();
                Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(texture, region));
                scheduler.RunAll();
                Assert.AreEqual(1, collector.Count);
                CheckQr(collector[0]);
                AssertPointsMatch(reference.Results[0].Points, collector[0].Results[0].Points, 2f);
                Assert.IsTrue(before.SequenceEqual(texture.GetRawTextureData()));

                Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(texture, region));
                scheduler.RunAll();
                Assert.AreEqual(2, collector.Count);
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(texture);
            }

            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                VideoVerticallyMirrored = false,
                Frame = RenderQrColor32(QrV1Hello, width, height, offsetX, offsetY, 4, 4, true)
            };
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source, region));
            scheduler.RunAll();
            Assert.AreEqual(3, collector.Count);
            CheckQr(collector[2]);
            var firstBuffer = source.LastBuffer;

            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source, region));
            scheduler.RunAll();
            Assert.AreEqual(4, collector.Count);
            Assert.IsTrue(ReferenceEquals(firstBuffer, source.LastBuffer), "The camera buffer was not recycled.");

            source.VideoVerticallyMirrored = true;
            source.Frame = RenderQrColor32(QrV1Hello, width, height, offsetX, offsetY, 4, 4, false);
            Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(source, region));
            scheduler.RunAll();
            Assert.AreEqual(5, collector.Count);
            CheckQr(collector[4]);

            var camera = new WebCamTexture(width, height) { videoVerticallyMirrored = true };
            try
            {
                camera.SetPixels32(source.Frame);
                Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(camera, region));
                scheduler.RunAll();
                Assert.AreEqual(6, collector.Count);
                CheckQr(collector[5]);
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(camera);
            }
        }

        private sealed class ResultCollector
        {
            private readonly object _gate = new();
            private readonly List<QrcodeResults> _results = new();

            public ResultCollector()
            {
                Callback = result => { lock (_gate) _results.Add(result); };
            }

            public Action<QrcodeResults> Callback { get; }

            public int Count
            {
                get { lock (_gate) return _results.Count; }
            }

            public QrcodeResults this[int index]
            {
                get { lock (_gate) return _results[index]; }
            }
        }

        private sealed class QueuedScheduler
        {
            private readonly object _gate = new();
            private readonly Queue<Action> _queue = new();
            private readonly List<Exception> _errors = new();

            public int PendingCount
            {
                get { lock (_gate) return _queue.Count; }
            }

            public void Schedule(Action work)
            {
                if (work == null) throw new ArgumentNullException(nameof(work));
                lock (_gate) _queue.Enqueue(work);
            }

            public Thread StartNext()
            {
                Action work;
                lock (_gate)
                {
                    if (_queue.Count == 0) Assert.Fail("No worker action was scheduled.");
                    work = _queue.Dequeue();
                }

                var thread = new Thread(() =>
                {
                    try
                    {
                        work();
                    }
                    catch (Exception error)
                    {
                        lock (_gate) _errors.Add(error);
                    }
                })
                {
                    IsBackground = true,
                    Name = "QrcodeFrameProcessorTestWorker"
                };
                thread.Start();
                return thread;
            }

            public void Join(Thread thread)
            {
                Assert.IsTrue(thread.Join(JoinTimeout), "The frame processor worker timed out.");
                lock (_gate)
                {
                    if (_errors.Count == 0) return;
                    Exception error = _errors[0];
                    _errors.Clear();
                    throw new AssertionException("The frame processor worker threw: " + error);
                }
            }

            public void RunAll()
            {
                for (int i = 0; i < 100; i++)
                {
                    lock (_gate)
                    {
                        if (_queue.Count == 0) return;
                    }

                    Join(StartNext());
                }

                Assert.Fail("The frame processor scheduler never quiesced.");
            }
        }

        private sealed class FakeClock
        {
            public long Now;
        }

        private sealed class ManualSynchronizationContext : SynchronizationContext
        {
            private readonly Queue<(SendOrPostCallback Callback, object State)> _queue = new();

            public int Count
            {
                get { lock (_queue) return _queue.Count; }
            }

            public override void Post(SendOrPostCallback d, object state)
            {
                lock (_queue) _queue.Enqueue((d, state));
            }

            public void Drain()
            {
                while (true)
                {
                    (SendOrPostCallback Callback, object State) item;
                    lock (_queue)
                    {
                        if (_queue.Count == 0) return;
                        item = _queue.Dequeue();
                    }

                    item.Callback(item.State);
                }
            }
        }
    }
}
