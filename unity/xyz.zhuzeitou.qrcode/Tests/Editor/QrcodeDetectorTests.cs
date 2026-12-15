using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using NUnit.Framework;
using Unity.Collections;
using UnityEngine;
using ZZT.QRCode.Native;
using static ZZT.QRCode.Tests.QrcodeTestFixtures;
using Format = ZZT.QRCode.QrcodeDetector.PixelFormat;
using Error = ZZT.QRCode.QrcodeResults.ErrorCode;
using Ownership = ZZT.QRCode.QrcodeDetector.InputOwnership;
using RowOrder = ZZT.QRCode.QrcodeDetector.RowOrder;

namespace ZZT.QRCode.Tests
{
    [TestFixture]
    public class QrcodeDetectorTests
    {
        private static void CheckQr(QrcodeResults result, string text = "HELLO", int points = 3)
        {
            Assert.AreEqual(Error.OK, result.Error);
            Assert.AreEqual(1, result.Results.Length);
            Assert.AreEqual(text, result.Results[0].Text);
            Assert.AreEqual(points, result.Results[0].Points.Length);
        }

        private static T WaitResult<T>(Task<T> task)
        {
            Assert.IsTrue(task.Wait(TimeSpan.FromSeconds(5)), "Async task timed out.");
            return task.GetAwaiter().GetResult();
        }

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

        private static void AssertPointsNormalizedTopDown(QrcodeResults.ResultPoint[] points, float maxY)
        {
            foreach (var point in points)
            {
                Assert.IsTrue(point.Y < maxY, $"Point {point} was not normalized to top-down coordinates.");
            }
        }

        private static byte[] PackRgbaToRgb565(byte[] rgba)
        {
            var packed = new byte[checked(rgba.Length / 4 * 2)];
            for (int i = 0; i < packed.Length; i += 2)
            {
                // Monochrome module bytes are 0x00 or 0xFF, which map to 0x0000 and 0xFFFF in RGB565.
                packed[i] = packed[i + 1] = rgba[i * 2];
            }

            return packed;
        }

        [Test]
        public void ConstructionReportsNativeFailuresAndReleasesOnlyLiveHandles()
        {
            foreach (var (code, expected) in new[] { (-6, Error.ErrorOutOfMemory), (-7, Error.ErrorInternal),
                         (-999, Error.ErrorUnknown), (0, Error.ErrorInternal) })
            {
                var bridge = new FakeNativeBridge { DetectorHandle = default, CreateError = code };
                var failure = Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(bridge));
                Assert.AreEqual(expected, failure.ErrorCode);
                Assert.AreEqual(0, bridge.ReleasedDetectors);
            }

            var leaked = new FakeNativeBridge { CreateError = -6 };
            Assert.AreEqual(Error.ErrorOutOfMemory,
                Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(leaked)).ErrorCode);
            Assert.AreEqual(1, leaked.ReleasedDetectors);
            Assert.AreEqual(Error.ErrorUnknown, QrcodeResults.Parse(default, -999).Error);
        }

        [Test]
        public void PixelBoundsIncludeOnlyUsefulBytesOnTheLastRow()
        {
            static bool Valid(int length, Format format, int width, int height, int stride) =>
                QrcodeDetector.ValidatePixelBuffer(length, format, width, height, stride, out _, out _);

            Assert.IsTrue(QrcodeDetector.ValidatePixelBuffer(12, Format.RGB, 2, 2, 0, out int row, out int step));
            Assert.AreEqual(6, row);
            Assert.AreEqual(6, step);
            Assert.IsTrue(QrcodeDetector.ValidatePixelBuffer(14, Format.RGB, 2, 2, 8, out row, out step));
            Assert.AreEqual(6, row);
            Assert.AreEqual(8, step);
            Assert.IsTrue(Valid(16, Format.RGB, 2, 2, 8));
            Assert.IsFalse(Valid(13, Format.RGB, 2, 2, 8));
            Assert.IsFalse(Valid(16, Format.RGB, 2, 2, 5));
            Assert.IsFalse(Valid(16, Format.Gray, 2, 2, -1));
            foreach (int n in new[] { 0, -1 })
            {
                Assert.IsFalse(Valid(n, Format.Gray, 1, 1, 0));
                Assert.IsFalse(Valid(16, Format.Gray, n, 1, 0));
                Assert.IsFalse(Valid(16, Format.Gray, 1, n, 0));
            }
            Assert.IsFalse(Valid(16, (Format)99, 1, 1, 0));
            Assert.IsFalse(Valid(16, (Format)(-1), 1, 1, 0));
            Assert.IsFalse(Valid(int.MaxValue, Format.RGBA, 30000, 30000, 0));
            Assert.IsFalse(Valid(int.MaxValue, Format.RGBA, int.MaxValue / 2, 1, 0));
            Assert.IsFalse(Valid(int.MaxValue, Format.RGBA, int.MaxValue, int.MaxValue, 0));
        }

        [Test]
        public void NativeCallsUseTheCAbiOnWin32()
        {
            var entryPoints = new List<string>();
            foreach (var method in typeof(Bridge).GetMethods(BindingFlags.Static | BindingFlags.NonPublic | BindingFlags.Public))
            {
                var import = method.GetCustomAttribute<DllImportAttribute>();
                if (import != null)
                {
                    Assert.AreEqual(CallingConvention.Cdecl, import.CallingConvention, import.EntryPoint);
                    entryPoints.Add(import.EntryPoint);
                }
            }
            foreach (var nested in typeof(Bridge).GetNestedTypes(BindingFlags.NonPublic | BindingFlags.Public))
            {
                var ptr = nested.GetCustomAttribute<UnmanagedFunctionPointerAttribute>();
                if (ptr != null) Assert.AreEqual(CallingConvention.Cdecl, ptr.CallingConvention, nested.Name);
            }
            foreach (string required in new[] {
                         "zzt_qrcode_create_logger", "zzt_qrcode_release_logger",
                         "zzt_qrcode_logger_add_sink", "zzt_qrcode_logger_remove_sink",
                         "zzt_qrcode_logger_set_sink_level", "zzt_qrcode_detect_and_decode_pixels_roi" })
                Assert.IsTrue(entryPoints.Contains(required), required);
            Assert.AreEqual(2, entryPoints.Count(e => e == "zzt_qrcode_create_detector_with_options"));
        }

        [Test]
        public void NativeStructAbiLayoutMatchesCAbi()
        {
            Assert.AreEqual(IntPtr.Size, Marshal.SizeOf<Bridge.NativeLogger>());

            Assert.AreEqual(IntPtr.Size == 8 ? 24 : 12, Marshal.SizeOf<Bridge.NativeDetectorOptions>());
            Assert.AreEqual(IntPtr.Zero, Marshal.OffsetOf<Bridge.NativeDetectorOptions>(nameof(Bridge.NativeDetectorOptions.struct_size)));
            Assert.AreEqual((IntPtr)IntPtr.Size, Marshal.OffsetOf<Bridge.NativeDetectorOptions>(nameof(Bridge.NativeDetectorOptions.logger)));
            Assert.AreEqual((IntPtr)(IntPtr.Size * 2), Marshal.OffsetOf<Bridge.NativeDetectorOptions>(nameof(Bridge.NativeDetectorOptions.log_flags)));

            Assert.AreEqual(16, Marshal.SizeOf<Bridge.NativeRegion>());
            Assert.AreEqual((IntPtr)0, Marshal.OffsetOf<Bridge.NativeRegion>(nameof(Bridge.NativeRegion.x)));
            Assert.AreEqual((IntPtr)4, Marshal.OffsetOf<Bridge.NativeRegion>(nameof(Bridge.NativeRegion.y)));
            Assert.AreEqual((IntPtr)8, Marshal.OffsetOf<Bridge.NativeRegion>(nameof(Bridge.NativeRegion.width)));
            Assert.AreEqual((IntPtr)12, Marshal.OffsetOf<Bridge.NativeRegion>(nameof(Bridge.NativeRegion.height)));

            Assert.AreEqual(IntPtr.Size == 8 ? 40 : 20, Marshal.SizeOf<Bridge.NativeLogSinkOptions>());
            Assert.AreEqual(IntPtr.Zero, Marshal.OffsetOf<Bridge.NativeLogSinkOptions>(nameof(Bridge.NativeLogSinkOptions.struct_size)));
            Assert.AreEqual((IntPtr)IntPtr.Size, Marshal.OffsetOf<Bridge.NativeLogSinkOptions>(nameof(Bridge.NativeLogSinkOptions.callback)));
            Assert.AreEqual((IntPtr)(IntPtr.Size * 2), Marshal.OffsetOf<Bridge.NativeLogSinkOptions>(nameof(Bridge.NativeLogSinkOptions.user_data)));
            Assert.AreEqual((IntPtr)(IntPtr.Size * 3), Marshal.OffsetOf<Bridge.NativeLogSinkOptions>(nameof(Bridge.NativeLogSinkOptions.destroy_user_data)));
            Assert.AreEqual((IntPtr)(IntPtr.Size * 4), Marshal.OffsetOf<Bridge.NativeLogSinkOptions>(nameof(Bridge.NativeLogSinkOptions.min_level)));

            Assert.AreEqual(IntPtr.Size == 8 ? 64 : 48, Marshal.SizeOf<Bridge.NativeLogEvent>());
            Assert.AreEqual(IntPtr.Zero, Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.struct_size)));
            Assert.AreEqual((IntPtr)4, Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.level)));
            Assert.AreEqual((IntPtr)8, Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.error_code)));
            Assert.AreEqual((IntPtr)16, Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.detector_id)));
            Assert.AreEqual((IntPtr)24, Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.result_id)));
            Assert.AreEqual((IntPtr)32, Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.operation)));
            Assert.AreEqual((IntPtr)(32 + IntPtr.Size), Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.operation_len)));
            Assert.AreEqual((IntPtr)(IntPtr.Size == 8 ? 48 : 40), Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.message)));
            Assert.AreEqual((IntPtr)(IntPtr.Size == 8 ? 56 : 44), Marshal.OffsetOf<Bridge.NativeLogEvent>(nameof(Bridge.NativeLogEvent.message_len)));
        }

        [Test]
        public void RoiSyncValidatesAndRoutesTheFullParentLayout()
        {
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge);
            var pixels = new byte[22]; // 4x4 Gray8 with a 6-byte stride.
            var region = new QrcodeRegion(1, 1, 2, 2);

            var result = detector.DetectAndDecodeSync(pixels, Format.Gray, 4, 4, 6, region);
            Assert.AreEqual(Error.OK, result.Error);
            Assert.AreEqual(1, bridge.DecodeCalls);
            Assert.AreEqual(region, bridge.LastRegion);
            Assert.AreEqual(22, bridge.LastPixels.Length);
            Assert.AreEqual(6, bridge.LastStride);
            Assert.AreEqual((int)RowOrder.TopDown, bridge.LastRowOrder);

            var array = new NativeArray<byte>(pixels, Allocator.Persistent);
            try
            {
                Assert.AreEqual(Error.OK,
                    detector.DetectAndDecodeSync(array, Format.Gray, 4, 4, 6, RowOrder.BottomUp, region).Error);
                Assert.AreEqual(2, bridge.DecodeCalls);
                Assert.AreEqual(region, bridge.LastRegion);
                Assert.AreEqual((int)RowOrder.BottomUp, bridge.LastRowOrder);
            }
            finally
            {
                array.Dispose();
            }

            foreach (var invalid in new[] {
                         new QrcodeRegion(-1, 0, 2, 2), new QrcodeRegion(0, 0, 0, 2),
                         new QrcodeRegion(3, 0, 2, 2), new QrcodeRegion(0, 3, 2, 2),
                         new QrcodeRegion(0, 0, 4, 5) })
                Assert.AreEqual(Error.ErrorInvalidArgument,
                    detector.DetectAndDecodeSync(pixels, Format.Gray, 4, 4, 6, invalid).Error);
            Assert.AreEqual(Error.ErrorInvalidArgument,
                detector.DetectAndDecodeSync(new byte[4], Format.Gray, 4, 4, 0,
                    new QrcodeRegion(0, 0, 2, 2)).Error);
            Assert.AreEqual(2, bridge.DecodeCalls);

            detector.Dispose();
            Assert.AreEqual(Error.ErrorInvalidHandle,
                detector.DetectAndDecodeSync(pixels, Format.Gray, 4, 4, 6, region).Error);
        }

        [Test]
        public void NativeRoiSyncDecodesOnlyTheRequestedRegionInFullFrameCoordinates()
        {
            using var detector = new QrcodeDetector();
            const int width = 640;
            const int height = 480;
            const int firstX = 24, firstY = 20;
            const int secondX = 360, secondY = 180;
            var firstRegion = new QrcodeRegion(firstX - 8, firstY - 8, 232 + 16, 232 + 16);
            var secondRegion = new QrcodeRegion(secondX - 8, secondY - 8, 264 + 16, 264 + 16);

            foreach (bool bottomUp in new[] { false, true })
            {
                var order = bottomUp ? RowOrder.BottomUp : RowOrder.TopDown;
                byte[] canvas = RenderQrPairOnCanvas(QrV1Hello, firstX, firstY, QrV2Test, secondX, secondY,
                    Format.RGBA, width, height, 8, 4, bottomUp);
                var reference = detector.DetectAndDecodeSync(canvas, Format.RGBA, width, height, 0, order);
                Assert.AreEqual(Error.OK, reference.Error);
                Assert.AreEqual(2, reference.Results.Length);
                var referenceHello = FindByText(reference, "HELLO");
                var referenceV2 = FindByText(reference, "ZZT-QRCODE-V2-TEST-001");
                Assert.IsNotNull(referenceHello);
                Assert.IsNotNull(referenceV2);

                foreach (var target in new (QrcodeRegion Region, string Text, int Points)[] {
                             (firstRegion, "HELLO", 3), (secondRegion, "ZZT-QRCODE-V2-TEST-001", 4) })
                {
                    var expected = target.Points == 3 ? referenceHello : referenceV2;
                    var roi = detector.DetectAndDecodeSync(canvas, Format.RGBA, width, height, 0, order,
                        target.Region);
                    Assert.AreEqual(Error.OK, roi.Error, $"{target.Region} {order}");
                    Assert.AreEqual(1, roi.Results.Length, $"{target.Region} {order}");
                    Assert.AreEqual(target.Text, roi.Results[0].Text);
                    Assert.AreEqual(target.Points, roi.Results[0].Points.Length);
                    AssertPointsMatch(expected.Points, roi.Results[0].Points, 2f);
                }

                var native = new NativeArray<byte>(canvas, Allocator.Persistent);
                try
                {
                    var roi = detector.DetectAndDecodeSync(native, Format.RGBA, width, height, 0, order,
                        secondRegion);
                    Assert.AreEqual(Error.OK, roi.Error);
                    Assert.AreEqual(1, roi.Results.Length);
                    Assert.AreEqual("ZZT-QRCODE-V2-TEST-001", roi.Results[0].Text);
                    AssertPointsMatch(referenceV2.Points, roi.Results[0].Points, 2f);
                }
                finally
                {
                    native.Dispose();
                }
            }
        }

        [Test]
        public void RoiCopySnapshotsOnlyRegionBytesAndPreservesRowOrder()
        {
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge);
            var pixels = new byte[22]; // 4x4 Gray8 with a 6-byte stride.
            for (int i = 0; i < pixels.Length; i++)
            {
                pixels[i] = (byte)i;
            }

            var topDown = detector.DetectAndDecode(pixels, Format.Gray, 4, 4, 6,
                new QrcodeRegion(1, 1, 2, 2), Ownership.Copy);
            Array.Clear(pixels, 0, pixels.Length);

            Assert.AreEqual(Error.OK, WaitResult(topDown).Error);
            Assert.IsTrue(new byte[] { 7, 8, 13, 14 }.SequenceEqual(bridge.LastPixels));
            Assert.AreEqual(0, bridge.LastStride);
            Assert.AreEqual((int)RowOrder.TopDown, bridge.LastRowOrder);
            Assert.IsNull(bridge.LastRegion);
            Assert.IsTrue(bridge.LastPixels.Length < 22);

            for (int i = 0; i < pixels.Length; i++)
            {
                pixels[i] = (byte)i;
            }

            var bottomUp = detector.DetectAndDecode(pixels, Format.Gray, 4, 4, 6, RowOrder.BottomUp,
                new QrcodeRegion(1, 0, 2, 2), Ownership.Copy);
            Array.Clear(pixels, 0, pixels.Length);

            Assert.AreEqual(Error.OK, WaitResult(bottomUp).Error);
            Assert.IsTrue(new byte[] { 13, 14, 19, 20 }.SequenceEqual(bridge.LastPixels));
            Assert.AreEqual((int)RowOrder.BottomUp, bridge.LastRowOrder);
        }

        [Test]
        public void NativeRoiBorrowAndCopyMatchFullFrameCoordinates()
        {
            using var detector = new QrcodeDetector();
            const int width = 640;
            const int height = 480;
            const int secondX = 360, secondY = 180;
            var region = new QrcodeRegion(secondX - 8, secondY - 8, 264 + 16, 264 + 16);

            foreach (bool bottomUp in new[] { false, true })
            {
                var order = bottomUp ? RowOrder.BottomUp : RowOrder.TopDown;
                byte[] canvas = RenderQrPairOnCanvas(QrV1Hello, 24, 20, QrV2Test, secondX, secondY,
                    Format.RGBA, width, height, 8, 4, bottomUp);
                var reference = detector.DetectAndDecodeSync(canvas, Format.RGBA, width, height, 0, order);
                var referenceV2 = FindByText(reference, "ZZT-QRCODE-V2-TEST-001");
                Assert.IsNotNull(referenceV2);

                var borrow = WaitResult(detector.DetectAndDecode(canvas, Format.RGBA, width, height, 0, order,
                    region, Ownership.Borrow));
                Assert.AreEqual(Error.OK, borrow.Error);
                Assert.AreEqual(1, borrow.Results.Length);
                AssertPointsMatch(referenceV2.Points, borrow.Results[0].Points, 2f);

                var native = new NativeArray<byte>(canvas, Allocator.Persistent);
                try
                {
                    var nativeBorrow = WaitResult(detector.DetectAndDecode(native, Format.RGBA, width, height,
                        region, 0, order, Ownership.Borrow));
                    Assert.AreEqual(Error.OK, nativeBorrow.Error);
                    AssertPointsMatch(referenceV2.Points, nativeBorrow.Results[0].Points, 2f);

                    var nativeCopy = detector.DetectAndDecode(native, Format.RGBA, width, height, region, 0,
                        order, Ownership.Copy);
                    for (int i = 0; i < native.Length; i++)
                    {
                        native[i] = 0;
                    }

                    var nativeCopyResult = WaitResult(nativeCopy);
                    Assert.AreEqual(Error.OK, nativeCopyResult.Error);
                    Assert.AreEqual("ZZT-QRCODE-V2-TEST-001", nativeCopyResult.Results[0].Text);
                    AssertPointsMatch(referenceV2.Points, nativeCopyResult.Results[0].Points, 2f);
                }
                finally
                {
                    native.Dispose();
                }

                var copy = detector.DetectAndDecode(canvas, Format.RGBA, width, height, 0, order, region,
                    Ownership.Copy);
                Array.Clear(canvas, 0, canvas.Length);
                var copyResult = WaitResult(copy);
                Assert.AreEqual(Error.OK, copyResult.Error);
                Assert.AreEqual(1, copyResult.Results.Length);
                Assert.AreEqual("ZZT-QRCODE-V2-TEST-001", copyResult.Results[0].Text);
                AssertPointsMatch(referenceV2.Points, copyResult.Results[0].Points, 2f);
            }
        }

        [Test]
        public void RoiCopyRejectsInvalidAndDisposedInputsBeforeSnapshot()
        {
            var bridge = new FakeNativeBridge();
            var detector = new QrcodeDetector(bridge);
            var pixels = new byte[4];
            try
            {
                Assert.AreEqual(Error.ErrorInvalidArgument,
                    WaitResult(detector.DetectAndDecode(pixels, Format.Gray, 2, 2, 0,
                        new QrcodeRegion(3, 0, 1, 1), Ownership.Copy)).Error);
                Assert.AreEqual(Error.ErrorInvalidArgument,
                    WaitResult(detector.DetectAndDecode((byte[])null, Format.Gray, 2, 2, 0,
                        new QrcodeRegion(0, 0, 1, 1), Ownership.Copy)).Error);
                Assert.AreEqual(Error.ErrorInvalidArgument,
                    WaitResult(detector.DetectAndDecode(pixels, Format.Gray, 2, 2, 0,
                        new QrcodeRegion(0, 0, 1, 1), (Ownership)99)).Error);
                Assert.AreEqual(0, bridge.DecodeCalls);

                detector.Dispose();
                Assert.AreEqual(Error.ErrorInvalidHandle,
                    WaitResult(detector.DetectAndDecode(pixels, Format.Gray, 2, 2, 0,
                        new QrcodeRegion(0, 0, 1, 1), Ownership.Copy)).Error);

                var array = new NativeArray<byte>(pixels, Allocator.Persistent);
                try
                {
                    Assert.AreEqual(Error.ErrorInvalidHandle,
                        WaitResult(detector.DetectAndDecode(array, Format.Gray, 2, 2,
                            new QrcodeRegion(0, 0, 1, 1), 0, RowOrder.TopDown, Ownership.Copy)).Error);
                }
                finally
                {
                    array.Dispose();
                }

                Assert.AreEqual(0, bridge.DecodeCalls);
            }
            finally
            {
                detector.Dispose();
            }
        }

        [Test]
        public void NativeTextureRoiDecodesSupportedAndFallbackFormats()
        {
            using var detector = new QrcodeDetector();
            const int width = 320;
            const int height = 240;
            const int offsetX = 24, offsetY = 20;
            const int block = 116; // (21 + 2 * 4) * 4
            var region = new QrcodeRegion(offsetX - 4, offsetY - 4, block + 8, block + 8);
            byte[] bottomUp = RenderQrOnCanvas(QrV1Hello, Format.RGBA, width, height, offsetX, offsetY,
                4, 4, true);
            var reference = detector.DetectAndDecodeSync(bottomUp, Format.RGBA, width, height, 0,
                RowOrder.BottomUp);
            CheckQr(reference);
            AssertPointsNormalizedTopDown(reference.Results[0].Points, 140f);

            foreach (var format in new[] { TextureFormat.RGBA32, TextureFormat.RGB565 })
            {
                var texture = new Texture2D(width, height, format, false);
                try
                {
                    texture.LoadRawTextureData(format == TextureFormat.RGB565
                        ? PackRgbaToRgb565(bottomUp)
                        : bottomUp);
                    texture.Apply(false, false);
                    byte[] before = texture.GetRawTextureData();

                    var sync = detector.DetectAndDecodeSync(texture, region);
                    CheckQr(sync);
                    AssertPointsMatch(reference.Results[0].Points, sync.Results[0].Points, 2f);
                    Assert.IsTrue(before.SequenceEqual(texture.GetRawTextureData()));

                    var async = detector.DetectAndDecode(texture, region);
                    UnityEngine.Object.DestroyImmediate(texture);
                    var asyncResult = WaitResult(async);
                    CheckQr(asyncResult);
                    AssertPointsMatch(reference.Results[0].Points, asyncResult.Results[0].Points, 2f);
                }
                finally
                {
                    if (texture) UnityEngine.Object.DestroyImmediate(texture);
                }
            }
        }

        [Test]
        public void RoiValidationRejectsBeforeReadingTexturesOrCameras()
        {
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge);
            var texture = new Texture2D(4, 2, TextureFormat.RGBA32, false);
            try
            {
                var invalid = new QrcodeRegion(3, 0, 2, 2);
                var source = new FakeWebCamFrameSource { Width = 4, Height = 2, Frame = new Color32[8] };

                Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync(texture, invalid).Error);
                Assert.AreEqual(Error.ErrorInvalidArgument,
                    WaitResult(detector.DetectAndDecode(texture, invalid)).Error);
                Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync(source, invalid).Error);
                Assert.AreEqual(Error.ErrorInvalidArgument,
                    WaitResult(detector.DetectAndDecode(source, invalid)).Error);
                Assert.AreEqual(0, source.GetPixels32CallCount);
                Assert.AreEqual(0, bridge.DecodeCalls);
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(texture);
            }

            var unreadable = new Texture2D(4, 2, TextureFormat.RGBA32, false);
            unreadable.Apply(false, true);
            try
            {
                Assert.AreEqual(Error.ErrorInvalidArgument,
                    detector.DetectAndDecodeSync(unreadable, new QrcodeRegion(0, 0, 2, 2)).Error);
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(unreadable);
            }

            var disposed = new QrcodeDetector(new FakeNativeBridge());
            disposed.Dispose();
            var aliveSource = new FakeWebCamFrameSource { Width = 4, Height = 2, Frame = new Color32[8] };
            Assert.AreEqual(Error.ErrorInvalidHandle,
                disposed.DetectAndDecodeSync(aliveSource, new QrcodeRegion(0, 0, 2, 2)).Error);
            Assert.AreEqual(Error.ErrorInvalidHandle,
                WaitResult(disposed.DetectAndDecode(aliveSource, new QrcodeRegion(0, 0, 2, 2))).Error);
            Assert.AreEqual(0, aliveSource.GetPixels32CallCount);
        }

        [Test]
        public void NativeWebCamRoiHonorsMirroringBufferReuseAndPublicOverloads()
        {
            using var detector = new QrcodeDetector();
            const int width = 320;
            const int height = 240;
            const int offsetX = 24, offsetY = 20;
            const int block = 116;
            var region = new QrcodeRegion(offsetX - 4, offsetY - 4, block + 8, block + 8);
            int count = checked(width * height);

            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                VideoVerticallyMirrored = false,
                Frame = RenderQrColor32(QrV1Hello, width, height, offsetX, offsetY, 4, 4, true)
            };
            var reference = detector.DetectAndDecodeSync(source, new Color32[count]);
            CheckQr(reference);

            var sync = detector.DetectAndDecodeSync(source, region, new Color32[count]);
            CheckQr(sync);
            AssertPointsMatch(reference.Results[0].Points, sync.Results[0].Points, 2f);

            source.VideoVerticallyMirrored = true;
            source.Frame = RenderQrColor32(QrV1Hello, width, height, offsetX, offsetY, 4, 4, false);
            var mirrorReference = detector.DetectAndDecodeSync(source, new Color32[count]);
            CheckQr(mirrorReference);

            var mirrorBuffer = new Color32[count];
            var mirrorSync = detector.DetectAndDecodeSync(source, region, mirrorBuffer);
            CheckQr(mirrorSync);
            AssertPointsMatch(mirrorReference.Results[0].Points, mirrorSync.Results[0].Points, 2f);

            var asyncBuffer = new Color32[count];
            var asyncTask = detector.DetectAndDecode(source, region, asyncBuffer);
            Array.Clear(asyncBuffer, 0, asyncBuffer.Length);
            var asyncResult = WaitResult(asyncTask);
            CheckQr(asyncResult);
            AssertPointsMatch(mirrorReference.Results[0].Points, asyncResult.Results[0].Points, 2f);

            var ownedResult = WaitResult(detector.DetectAndDecode(source, region));
            CheckQr(ownedResult);
            AssertPointsMatch(mirrorReference.Results[0].Points, ownedResult.Results[0].Points, 2f);

            var camera = new WebCamTexture(width, height) { videoVerticallyMirrored = true };
            try
            {
                camera.SetPixels32(source.Frame);
                var cameraSync = detector.DetectAndDecodeSync(camera, region);
                CheckQr(cameraSync);
                AssertPointsMatch(mirrorReference.Results[0].Points, cameraSync.Results[0].Points, 2f);

                var cameraAsync = detector.DetectAndDecode(camera, region, new Color32[count]);
                CheckQr(WaitResult(cameraAsync));
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(camera);
            }
        }

        [Test]
        public void AsyncCameraRoiSnapshotsOnlyRegionBeforeReturn()
        {
            var bridge = new FakeNativeBridge { Size = 1, Text = "HELLO", Points = new float[6] };
            using var detector = new QrcodeDetector(bridge);
            const int width = 4;
            const int height = 4;
            var frame = new Color32[checked(width * height)];
            for (int i = 0; i < frame.Length; i++)
            {
                frame[i] = new Color32((byte)i, (byte)i, (byte)i, 255);
            }

            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                VideoVerticallyMirrored = false,
                Frame = frame
            };
            var region = new QrcodeRegion(1, 1, 2, 2);
            var buffer = new Color32[frame.Length];
            var task = detector.DetectAndDecode(source, region, buffer);
            Array.Clear(buffer, 0, buffer.Length);

            CheckQr(WaitResult(task));
            Assert.AreEqual(1, source.GetPixels32CallCount);
            Assert.IsTrue(ReferenceEquals(buffer, source.LastBuffer));
            Assert.AreEqual((int)RowOrder.BottomUp, bridge.LastRowOrder);
            Assert.IsNull(bridge.LastRegion);
            Assert.AreEqual(0, bridge.LastStride);

            byte[] frameBytes = MemoryMarshal.AsBytes(frame.AsSpan()).ToArray();
            var expected = new byte[checked(region.Width * region.Height * 4)];
            int firstRow = height - region.Y - region.Height;
            int rowBytes = region.Width * 4;
            for (int y = 0; y < region.Height; y++)
            {
                Buffer.BlockCopy(frameBytes, (firstRow + y) * width * 4 + region.X * 4, expected, y * rowBytes,
                    rowBytes);
            }

            Assert.IsTrue(expected.SequenceEqual(bridge.LastPixels));

            var ownedResult = WaitResult(detector.DetectAndDecode(source, region));
            CheckQr(ownedResult);
            Assert.AreEqual(region, bridge.LastRegion);
            Assert.AreEqual((int)RowOrder.BottomUp, bridge.LastRowOrder);
            Assert.AreEqual(checked(width * height * 4), bridge.LastPixels.Length);
        }

        [Test]
        public void ResultParsingPreservesEmbeddedNullAndAllPointPairs()
        {
            var bridge = new FakeNativeBridge { Text = "A\0B你好\U0001F389" };
            foreach (int n in new[] { 3, 4 })
            {
                bridge.Points = new float[n * 2];
                bridge.Points[n * 2 - 2] = 12.5f;
                bridge.Points[n * 2 - 1] = 7f;
                var value = QrcodeResults.Parse(new Bridge.NativeResult((IntPtr)1), 0, bridge);
                CheckQr(value, bridge.Text, n);
                Assert.AreEqual(12.5f, value.Results[0].Points[n - 1].X);
                Assert.AreEqual(7f, value.Results[0].Points[n - 1].Y);
            }
        }

        [Test]
        public void ResultErrorsDoNotReturnPartialResults()
        {
            var handle = new Bridge.NativeResult((IntPtr)1);
            var empty = QrcodeResults.Parse(handle, 0, new FakeNativeBridge { Size = 0 });
            Assert.AreEqual(Error.OK, empty.Error);
            Assert.AreEqual(0, empty.Results.Length);
            Assert.AreEqual(Error.ErrorDecodeFailed, QrcodeResults.Parse(handle, -4, new FakeNativeBridge()).Error);
            foreach (var bridge in new[] { new FakeNativeBridge { SizeError = -2 },
                         new FakeNativeBridge { TextError = -2 }, new FakeNativeBridge { PointsError = -2 } })
            {
                using var detector = new QrcodeDetector(bridge);
                var value = detector.DetectAndDecodeSync(new byte[] { 1 });
                Assert.AreEqual(Error.ErrorInvalidIndex, value.Error);
                Assert.AreEqual(0, value.Results.Length);
                Assert.AreEqual(1, bridge.ReleasedResults);
            }
        }

        [Test]
        public void NativeDecodesAllFormatsPaddedRowsAndAlignmentPoint()
        {
            using var detector = new QrcodeDetector();
            foreach (Format format in Enum.GetValues(typeof(Format)))
                CheckQr(detector.DetectAndDecodeSync(RenderQrPixels(QrV1Hello, format), format, 232, 232, 0));
            var padded = RenderQrPixels(QrV1Hello, Format.RGB, 8, 4, 5, true);
            CheckQr(detector.DetectAndDecodeSync(padded, Format.RGB, 232, 232, 232 * 3 + 5));
            CheckQr(detector.DetectAndDecodeSync(RenderQrPixels(QrV2Test, Format.Gray), Format.Gray, 264, 264, 0),
                "ZZT-QRCODE-V2-TEST-001", 4);
        }

        [Test]
        public void EncodedImagesDistinguishBlankCorruptAndMissingInputs()
        {
            using var detector = new QrcodeDetector();
            CheckQr(detector.DetectAndDecodeSync(RenderQrPgmBytes(QrV1Hello)));
            var blank = detector.DetectAndDecodeSync(CreateBlankPgmBytes(24, 24));
            Assert.AreEqual(Error.OK, blank.Error);
            Assert.AreEqual(0, blank.Results.Length);
            Assert.AreEqual(Error.ErrorDecodeFailed, detector.DetectAndDecodeSync(new byte[] { 1, 2, 3 }).Error);
            Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync((byte[])null).Error);
            Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync(Array.Empty<byte>()).Error);
        }

        [Test]
        public void NativeDecodesUnicodeFilePath()
        {
            using var detector = new QrcodeDetector();
            var dir = Directory.CreateDirectory(Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N")));
            string path = Path.Combine(dir.FullName, "你好_qr_测试.pgm");
            try
            {
                Assert.AreEqual(Error.ErrorDecodeFailed, detector.DetectAndDecodeSync(path).Error);
                File.WriteAllBytes(path, RenderQrPgmBytes(QrV1Hello));
                CheckQr(detector.DetectAndDecodeSync(path));
            }
            finally
            {
                File.Delete(path);
                dir.Delete();
            }
        }

        [Test]
        public void TextureDecodeUsesBottomUpZeroCopyWithoutMutatingTexture()
        {
            using var detector = new QrcodeDetector();
            Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync((Texture2D)null).Error);

            const int width = 320;
            const int height = 240;
            byte[] topDown = RenderQrOnCanvas(QrV1Hello, Format.RGBA, width, height, 24, 20, 4, 4, false);
            var reference = detector.DetectAndDecodeSync(topDown, Format.RGBA, width, height, 0);
            CheckQr(reference);
            AssertPointsNormalizedTopDown(reference.Results[0].Points, 140f);

            byte[] bottomUp = RenderQrOnCanvas(QrV1Hello, Format.RGBA, width, height, 24, 20, 4, 4, true);
            foreach (var format in new[] { TextureFormat.RGBA32, TextureFormat.RGB565 })
            {
                var texture = new Texture2D(width, height, format, false);
                try
                {
                    texture.LoadRawTextureData(format == TextureFormat.RGB565
                        ? PackRgbaToRgb565(bottomUp)
                        : bottomUp);
                    texture.Apply(false, false);
                    byte[] before = texture.GetRawTextureData();

                    var result = detector.DetectAndDecodeSync(texture);
                    CheckQr(result);
                    Assert.IsTrue(before.SequenceEqual(texture.GetRawTextureData()));
                    AssertPointsMatch(reference.Results[0].Points, result.Results[0].Points, 2f);

                    texture.Apply(false, true);
                    Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync(texture).Error);
                }
                finally { UnityEngine.Object.DestroyImmediate(texture); }
            }
        }

        [Test]
        public void ByteArrayRowOrderOverloadsNormalizeBottomUpPoints()
        {
            using var detector = new QrcodeDetector();
            const int width = 320;
            const int height = 240;
            byte[] topDown = RenderQrOnCanvas(QrV1Hello, Format.RGBA, width, height, 24, 20, 4, 4, false);
            byte[] bottomUp = RenderQrOnCanvas(QrV1Hello, Format.RGBA, width, height, 24, 20, 4, 4, true);

            var reference = detector.DetectAndDecodeSync(topDown, Format.RGBA, width, height, 0, RowOrder.TopDown);
            var syncResult = detector.DetectAndDecodeSync(bottomUp, Format.RGBA, width, height, 0, RowOrder.BottomUp);
            CheckQr(reference);
            CheckQr(syncResult);
            AssertPointsMatch(reference.Results[0].Points, syncResult.Results[0].Points, 2f);

            var asyncResult = WaitResult(
                detector.DetectAndDecode(bottomUp, Format.RGBA, width, height, 0, RowOrder.BottomUp));
            CheckQr(asyncResult);
            AssertPointsMatch(reference.Results[0].Points, asyncResult.Results[0].Points, 2f);
        }

        [Test]
        public void AsyncTextureSnapshotSurvivesImmediateDestruction()
        {
            using var detector = new QrcodeDetector();
            const int width = 320;
            const int height = 240;
            var texture = new Texture2D(width, height, TextureFormat.RGBA32, false);
            texture.LoadRawTextureData(RenderQrOnCanvas(QrV1Hello, Format.RGBA, width, height, 24, 20, 4, 4, true));
            texture.Apply(false, false);

            var task = detector.DetectAndDecode(texture);
            UnityEngine.Object.DestroyImmediate(texture);
            CheckQr(WaitResult(task));
        }

        [Test]
        public void NativeArraySyncSupportsRowOrderAndPaddedRows()
        {
            using var detector = new QrcodeDetector();

            var topDown = new NativeArray<byte>(RenderQrPixels(QrV1Hello, Format.RGBA), Allocator.Persistent);
            try
            {
                CheckQr(detector.DetectAndDecodeSync(topDown, Format.RGBA, 232, 232));
            }
            finally
            {
                topDown.Dispose();
            }

            var bottomUp = new NativeArray<byte>(
                RenderQrPixels(QrV1Hello, Format.RGBA, 8, 4, 0, false, true), Allocator.Persistent);
            try
            {
                CheckQr(detector.DetectAndDecodeSync(bottomUp, Format.RGBA, 232, 232, 0, RowOrder.BottomUp));
            }
            finally
            {
                bottomUp.Dispose();
            }

            var padded = new NativeArray<byte>(
                RenderQrPixels(QrV1Hello, Format.Gray, 8, 4, 32, false, true), Allocator.Persistent);
            try
            {
                CheckQr(detector.DetectAndDecodeSync(padded, Format.Gray, 232, 232, 264, RowOrder.BottomUp));
            }
            finally
            {
                padded.Dispose();
            }
        }

        [Test]
        public void NativeArrayRejectsUncreatedAndDisposedBuffers()
        {
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge);
            var uncreated = default(NativeArray<byte>);
            Assert.AreEqual(Error.ErrorInvalidArgument,
                detector.DetectAndDecodeSync(uncreated, Format.Gray, 2, 2).Error);
            Assert.AreEqual(Error.ErrorInvalidArgument,
                WaitResult(detector.DetectAndDecode(uncreated, Format.Gray, 2, 2)).Error);

            var disposed = new NativeArray<byte>(new byte[4], Allocator.Persistent);
            disposed.Dispose();
            Assert.AreEqual(Error.ErrorInvalidArgument,
                detector.DetectAndDecodeSync(disposed, Format.Gray, 2, 2).Error);
            Assert.AreEqual(Error.ErrorInvalidArgument,
                WaitResult(detector.DetectAndDecode(disposed, Format.Gray, 2, 2)).Error);

            var live = new NativeArray<byte>(new byte[4], Allocator.Persistent);
            try
            {
                using var disposedDetector = new QrcodeDetector(new FakeNativeBridge());
                disposedDetector.Dispose();
                Assert.AreEqual(Error.ErrorInvalidHandle,
                    disposedDetector.DetectAndDecodeSync(live, Format.Gray, 2, 2).Error);
                Assert.AreEqual(Error.ErrorInvalidHandle,
                    WaitResult(disposedDetector.DetectAndDecode(live, Format.Gray, 2, 2)).Error);
            }
            finally
            {
                live.Dispose();
            }

            Assert.AreEqual(0, bridge.DecodeCalls);
        }

        [Test]
        public void NativeArrayAsyncCopySnapshotsBeforeCallerDisposal()
        {
            using var detector = new QrcodeDetector();
            var array = new NativeArray<byte>(
                RenderQrPixels(QrV1Hello, Format.Gray, 8, 4, 32, false, true), Allocator.Persistent);
            var task = detector.DetectAndDecode(array, Format.Gray, 232, 232, 264,
                RowOrder.BottomUp, Ownership.Copy);
            for (int i = 0; i < array.Length; i++)
            {
                array[i] = 0;
            }

            array.Dispose();
            CheckQr(WaitResult(task));
        }

        [Test]
        public void NativeArrayAsyncBorrowReadsTheLivePersistentBuffer()
        {
            using var gate = new SemaphoreSlim(0, 1);
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge, gate);
            var array = new NativeArray<byte>(new byte[4], Allocator.Persistent);
            try
            {
                var task = detector.DetectAndDecode(array, Format.Gray, 2, 2, 0,
                    RowOrder.TopDown, Ownership.Borrow);
                for (int i = 0; i < array.Length; i++)
                {
                    array[i] = 10;
                }

                gate.Release();
                Assert.AreEqual(Error.OK, WaitResult(task).Error);
                Assert.IsTrue(bridge.LastPixels.All(value => value == 10));
            }
            finally
            {
                array.Dispose();
            }
        }

        [Test]
        public void WebCamFrameSourceReusesBufferAndHonorsMirroring()
        {
            const int width = 320;
            const int height = 240;
            int count = checked(width * height);
            var bridge = new FakeNativeBridge { Size = 1, Text = "HELLO", Points = new float[6] };
            using var detector = new QrcodeDetector(bridge);

            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                VideoVerticallyMirrored = false,
                Frame = RenderQrColor32(QrV1Hello, width, height, 24, 20, 4, 4, true)
            };
            var buffer = new Color32[count];
            CheckQr(detector.DetectAndDecodeSync(source, buffer));
            Assert.AreEqual(1, source.GetPixels32CallCount);
            Assert.IsTrue(ReferenceEquals(buffer, source.LastBuffer));
            Assert.AreEqual((int)RowOrder.BottomUp, bridge.LastRowOrder);
            Assert.IsTrue(MemoryMarshal.AsBytes(source.Frame.AsSpan(0, count)).SequenceEqual(bridge.LastPixels));

            source.VideoVerticallyMirrored = true;
            source.Frame = RenderQrColor32(QrV1Hello, width, height, 24, 20, 4, 4, false);
            var mirrorBuffer = new Color32[count];
            CheckQr(detector.DetectAndDecodeSync(source, mirrorBuffer));
            Assert.AreEqual(2, source.GetPixels32CallCount);
            Assert.IsTrue(ReferenceEquals(mirrorBuffer, source.LastBuffer));
            Assert.AreEqual((int)RowOrder.TopDown, bridge.LastRowOrder);
            Assert.IsTrue(MemoryMarshal.AsBytes(source.Frame.AsSpan(0, count)).SequenceEqual(bridge.LastPixels));

            var undersized = new Color32[count - 1];
            Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync(source, undersized).Error);
            Assert.AreEqual(2, source.GetPixels32CallCount);

            source.IsValid = false;
            Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync(source, buffer).Error);
            Assert.AreEqual(2, source.GetPixels32CallCount);

            source.IsValid = true;
            source.Width = 0;
            Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync(source, buffer).Error);
            Assert.AreEqual(2, source.GetPixels32CallCount);
        }

        [Test]
        public void WebCamFrameSourceDecodesBottomUpQrWithNativeDetector()
        {
            using var detector = new QrcodeDetector();
            const int width = 320;
            const int height = 240;
            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                VideoVerticallyMirrored = false,
                Frame = RenderQrColor32(QrV1Hello, width, height, 24, 20, 4, 4, true)
            };
            var result = detector.DetectAndDecodeSync(source, new Color32[checked(width * height)]);
            CheckQr(result);
            AssertPointsNormalizedTopDown(result.Results[0].Points, 140f);
        }

        [Test]
        public void WebCamAsyncSnapshotsCallerBufferBeforeReturn()
        {
            const int width = 320;
            const int height = 240;
            int count = checked(width * height);
            using var gate = new SemaphoreSlim(0, 1);
            var bridge = new FakeNativeBridge { Size = 1, Text = "HELLO", Points = new float[6] };
            using var detector = new QrcodeDetector(bridge, gate);

            var source = new FakeWebCamFrameSource
            {
                Width = width,
                Height = height,
                VideoVerticallyMirrored = false,
                Frame = RenderQrColor32(QrV1Hello, width, height, 24, 20, 4, 4, true)
            };
            var buffer = new Color32[count];
            byte[] expected = MemoryMarshal.AsBytes(source.Frame.AsSpan(0, count)).ToArray();

            var task = detector.DetectAndDecode(source, buffer);
            Array.Clear(buffer, 0, buffer.Length);
            gate.Release();

            CheckQr(WaitResult(task));
            Assert.AreEqual(1, source.GetPixels32CallCount);
            Assert.IsTrue(ReferenceEquals(buffer, source.LastBuffer));
            Assert.AreEqual((int)RowOrder.BottomUp, bridge.LastRowOrder);
            Assert.IsTrue(expected.SequenceEqual(bridge.LastPixels));
        }

        [Test]
        public void WebCamValidationRejectsNullsInvalidSourcesAndDisposedDetectors()
        {
            using var detector = new QrcodeDetector(new FakeNativeBridge());
            Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync((WebCamTexture)null).Error);
            Assert.AreEqual(Error.ErrorInvalidArgument, WaitResult(detector.DetectAndDecode((WebCamTexture)null)).Error);

            var source = new FakeWebCamFrameSource { Width = 2, Height = 2, Frame = new Color32[4] };
            var disposed = new QrcodeDetector(new FakeNativeBridge());
            disposed.Dispose();
            Assert.AreEqual(Error.ErrorInvalidHandle, disposed.DetectAndDecodeSync(source, new Color32[4]).Error);
            Assert.AreEqual(Error.ErrorInvalidHandle, WaitResult(disposed.DetectAndDecode(source, new Color32[4])).Error);
            Assert.AreEqual(0, source.GetPixels32CallCount);
        }

        [Test]
        public void RuntimeSinkCanUnsubscribeDuringDelivery()
        {
            var events = new List<QrcodeLogEvent>();
            var gate = new object();
            QrcodeLog.LogEventHandler record = logEvent =>
            {
                if (logEvent.Level == QrcodeLog.LogLevel.Info)
                {
                    lock (gate) events.Add(logEvent);
                }
            };
            QrcodeLog.LogEventHandler once = null;
            once = logEvent =>
            {
                record(logEvent);
                QrcodeLog.OnLogEvent -= once;
            };
            Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(QrcodeLog.LogLevel.Info));
            try
            {
                QrcodeLog.OnLogEvent += record;
                new QrcodeDetector().Dispose();
                QrcodeLog.OnLogEvent -= record;
                new QrcodeDetector().Dispose();

                Assert.AreEqual(2, events.Count);
                Assert.AreEqual(QrcodeLog.LogLevel.Info, events[0].Level);
                Assert.AreEqual(Error.OK, events[0].ErrorCode);
                Assert.AreEqual("zzt_qrcode_create_detector_with_options", events[0].Operation);
                Assert.AreNotEqual(0UL, events[0].DetectorId);
                Assert.AreEqual(0UL, events[0].ResultId);
                Assert.IsTrue(events[0].Message.Contains("detector created"));

                Assert.AreEqual(QrcodeLog.LogLevel.Info, events[1].Level);
                Assert.AreEqual(Error.OK, events[1].ErrorCode);
                Assert.AreEqual("zzt_qrcode_release_detector", events[1].Operation);
                Assert.AreEqual(events[0].DetectorId, events[1].DetectorId);
                Assert.AreEqual(0UL, events[1].ResultId);
                Assert.IsTrue(events[1].Message.Contains("detector released"));

                QrcodeLog.OnLogEvent += once;
                var task = Task.Run(() => new QrcodeDetector().Dispose());
                Assert.IsTrue(task.Wait(TimeSpan.FromSeconds(5)));

                Assert.AreEqual(3, events.Count);
                Assert.AreEqual(QrcodeLog.LogLevel.Info, events[2].Level);
                Assert.AreEqual(Error.OK, events[2].ErrorCode);
                Assert.AreEqual("zzt_qrcode_create_detector_with_options", events[2].Operation);
                Assert.AreNotEqual(0UL, events[2].DetectorId);
                Assert.AreNotEqual(events[0].DetectorId, events[2].DetectorId);
                Assert.AreEqual(0UL, events[2].ResultId);
                Assert.IsTrue(events[2].Message.Contains("detector created"));
            }
            finally
            {
                QrcodeLog.OnLogEvent -= record;
                QrcodeLog.OnLogEvent -= once;
                QrcodeLog.SetMinimumLogLevel(QrcodeLog.LogLevel.Warn);
            }
        }

        [Test]
        public void RuntimeSinkDeliversStructuredDecodeCompletionAndFailureEvents()
        {
            var events = new List<QrcodeLogEvent>();
            var gate = new object();
            QrcodeLog.LogEventHandler record = logEvent =>
            {
                lock (gate) events.Add(logEvent);
            };
            Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(QrcodeLog.LogLevel.Debug));
            try
            {
                QrcodeLog.OnLogEvent += record;
                using (var detector = new QrcodeDetector())
                {
                    CheckQr(detector.DetectAndDecodeSync(RenderQrPixels(QrV1Hello, Format.Gray), Format.Gray, 232, 232, 0));
                    Assert.AreEqual(Error.ErrorDecodeFailed, detector.DetectAndDecodeSync(new byte[] { 1, 2, 3 }).Error);
                }
                QrcodeLog.OnLogEvent -= record;

                Assert.AreEqual(4, events.Count);

                var created = events[0];
                Assert.AreEqual(QrcodeLog.LogLevel.Info, created.Level);
                Assert.AreEqual(Error.OK, created.ErrorCode);
                Assert.AreEqual("zzt_qrcode_create_detector_with_options", created.Operation);
                Assert.AreNotEqual(0UL, created.DetectorId);
                Assert.AreEqual(0UL, created.ResultId);
                Assert.IsTrue(created.Message.Contains("detector created"));

                var decoded = events[1];
                Assert.AreEqual(QrcodeLog.LogLevel.Debug, decoded.Level);
                Assert.AreEqual(Error.OK, decoded.ErrorCode);
                Assert.AreEqual("zzt_qrcode_detect_and_decode_pixels", decoded.Operation);
                Assert.AreEqual(created.DetectorId, decoded.DetectorId);
                Assert.AreEqual(0UL, decoded.ResultId);
                Assert.IsTrue(decoded.Message.Contains("completed"));

                var failed = events[2];
                Assert.AreEqual(QrcodeLog.LogLevel.Warn, failed.Level);
                Assert.AreEqual(Error.ErrorDecodeFailed, failed.ErrorCode);
                Assert.AreEqual("zzt_qrcode_detect_and_decode_data", failed.Operation);
                Assert.AreEqual(created.DetectorId, failed.DetectorId);
                Assert.AreEqual(0UL, failed.ResultId);
                Assert.IsTrue(failed.Message.Contains("encoded image decode failed"));

                var released = events[3];
                Assert.AreEqual(QrcodeLog.LogLevel.Info, released.Level);
                Assert.AreEqual(Error.OK, released.ErrorCode);
                Assert.AreEqual("zzt_qrcode_release_detector", released.Operation);
                Assert.AreEqual(created.DetectorId, released.DetectorId);
                Assert.AreEqual(0UL, released.ResultId);
                Assert.IsTrue(released.Message.Contains("detector released"));
            }
            finally
            {
                QrcodeLog.OnLogEvent -= record;
                QrcodeLog.SetMinimumLogLevel(QrcodeLog.LogLevel.Warn);
            }
        }

        [Test]
        public void TryMarshalLogEventHandlesStructuredFieldsUtf8AndInvalidInputs()
        {
            Assert.IsFalse(Bridge.TryMarshalLogEvent(IntPtr.Zero, out _));

            const string expectedOperation = "op:A\0B你好\U0001F389";
            const string expectedMessage = "msg:A\0B你好\U0001F389";
            byte[] opBytes = Encoding.UTF8.GetBytes(expectedOperation);
            byte[] msgBytes = Encoding.UTF8.GetBytes(expectedMessage);

            uint structSize = (uint)Marshal.SizeOf<Bridge.NativeLogEvent>();
            IntPtr opPtr = Marshal.AllocHGlobal(opBytes.Length + 1);
            IntPtr msgPtr = Marshal.AllocHGlobal(msgBytes.Length + 1);
            IntPtr eventPtr = Marshal.AllocHGlobal((int)structSize + 16);
            try
            {
                Marshal.Copy(opBytes, 0, opPtr, opBytes.Length);
                Marshal.WriteByte(opPtr, opBytes.Length, (byte)'X');
                Marshal.Copy(msgBytes, 0, msgPtr, msgBytes.Length);
                Marshal.WriteByte(msgPtr, msgBytes.Length, (byte)'Y');

                var nativeEvent = new Bridge.NativeLogEvent
                {
                    struct_size = structSize,
                    level = (int)QrcodeLog.LogLevel.Warn,
                    error_code = -999,
                    detector_id = ulong.MaxValue,
                    result_id = ulong.MaxValue,
                    operation = opPtr,
                    operation_len = (uint)opBytes.Length,
                    message = msgPtr,
                    message_len = (uint)msgBytes.Length
                };
                Marshal.StructureToPtr(nativeEvent, eventPtr, false);

                Assert.IsTrue(Bridge.TryMarshalLogEvent(eventPtr, out var logEvent));
                Assert.AreEqual(QrcodeLog.LogLevel.Warn, logEvent.Level);
                Assert.AreEqual(Error.ErrorUnknown, logEvent.ErrorCode);
                Assert.AreEqual(ulong.MaxValue, logEvent.DetectorId);
                Assert.AreEqual(ulong.MaxValue, logEvent.ResultId);
                Assert.AreEqual(expectedOperation, logEvent.Operation);
                Assert.AreEqual(expectedMessage, logEvent.Message);

                nativeEvent.struct_size = structSize + 16;
                nativeEvent.level = (int)QrcodeLog.LogLevel.Verbose;
                nativeEvent.error_code = (int)Error.OK;
                nativeEvent.detector_id = 0UL;
                nativeEvent.result_id = 42UL;
                nativeEvent.operation = IntPtr.Zero;
                nativeEvent.operation_len = 12;
                nativeEvent.message = msgPtr;
                nativeEvent.message_len = 0;
                Marshal.StructureToPtr(nativeEvent, eventPtr, false);

                Assert.IsTrue(Bridge.TryMarshalLogEvent(eventPtr, out var emptyFieldsEvent));
                Assert.AreEqual(QrcodeLog.LogLevel.Verbose, emptyFieldsEvent.Level);
                Assert.AreEqual(Error.OK, emptyFieldsEvent.ErrorCode);
                Assert.AreEqual(0UL, emptyFieldsEvent.DetectorId);
                Assert.AreEqual(42UL, emptyFieldsEvent.ResultId);
                Assert.AreEqual(string.Empty, emptyFieldsEvent.Operation);
                Assert.AreEqual(string.Empty, emptyFieldsEvent.Message);

                nativeEvent.operation = opPtr;
                nativeEvent.operation_len = (uint)int.MaxValue + 1;
                nativeEvent.message = IntPtr.Zero;
                nativeEvent.message_len = 0;
                Marshal.StructureToPtr(nativeEvent, eventPtr, false);

                Assert.IsTrue(Bridge.TryMarshalLogEvent(eventPtr, out var oversizedLenEvent));
                Assert.AreEqual(string.Empty, oversizedLenEvent.Operation);
                Assert.AreEqual(string.Empty, oversizedLenEvent.Message);

                foreach (uint badSize in new[] { 0u, structSize - 1 })
                {
                    nativeEvent.struct_size = badSize;
                    nativeEvent.level = (int)QrcodeLog.LogLevel.Error;
                    Marshal.StructureToPtr(nativeEvent, eventPtr, false);
                    Assert.IsFalse(Bridge.TryMarshalLogEvent(eventPtr, out _));
                }

                nativeEvent.struct_size = structSize;
                foreach (int badLevel in new[] { -1, (int)QrcodeLog.LogLevel.Error + 1 })
                {
                    nativeEvent.level = badLevel;
                    Marshal.StructureToPtr(nativeEvent, eventPtr, false);
                    Assert.IsFalse(Bridge.TryMarshalLogEvent(eventPtr, out _));
                }
            }
            finally
            {
                Marshal.FreeHGlobal(eventPtr);
                Marshal.FreeHGlobal(msgPtr);
                Marshal.FreeHGlobal(opPtr);
            }
        }

        [Test]
        public void ConcurrentDisposeReleasesOnceAndRejectsLaterWork()
        {
            var bridge = new FakeNativeBridge();
            var detector = new QrcodeDetector(bridge);
            using var ready = new CountdownEvent(16);
            using var start = new ManualResetEventSlim(false);
            var threads = new Thread[16];
            for (int i = 0; i < threads.Length; i++)
            {
                threads[i] = new Thread(() =>
                {
                    ready.Signal();
                    if (start.Wait(TimeSpan.FromSeconds(5))) detector.Dispose();
                });
                threads[i].Start();
            }
            bool timedOut = false;
            try
            {
                Assert.IsTrue(ready.Wait(TimeSpan.FromSeconds(5)));
            }
            finally
            {
                start.Set();
                foreach (var thread in threads) timedOut |= !thread.Join(TimeSpan.FromSeconds(5));
            }
            Assert.IsFalse(timedOut);
            Assert.AreEqual(1, bridge.ReleasedDetectors);

            var texture = new Texture2D(2, 2, TextureFormat.RGBA32, false);
            try
            {
                foreach (var result in new[] {
                             detector.DetectAndDecodeSync("a.png"), detector.DetectAndDecodeSync(new byte[] { 1 }),
                             detector.DetectAndDecodeSync(new byte[4], Format.Gray, 2, 2, 0), detector.DetectAndDecodeSync(texture),
                             WaitResult(detector.DetectAndDecode("a.png")), WaitResult(detector.DetectAndDecode(new byte[] { 1 })),
                             WaitResult(detector.DetectAndDecode(new byte[] { 1 }, Ownership.Copy)),
                             WaitResult(detector.DetectAndDecode(new byte[4], Format.Gray, 2, 2, 0)),
                             WaitResult(detector.DetectAndDecode(new byte[4], Format.Gray, 2, 2, 0, Ownership.Copy)),
                             WaitResult(detector.DetectAndDecode(texture)) })
                    Assert.AreEqual(Error.ErrorInvalidHandle, result.Error);
            }
            finally { UnityEngine.Object.DestroyImmediate(texture); }

            foreach (var result in new[] {
                         detector.DetectAndDecodeSync((string)null), detector.DetectAndDecodeSync((byte[])null),
                         detector.DetectAndDecodeSync(Array.Empty<byte>()),
                         detector.DetectAndDecodeSync(null, Format.Gray, 1, 1, 0),
                         detector.DetectAndDecodeSync((Texture2D)null), WaitResult(detector.DetectAndDecode((string)null)),
                         WaitResult(detector.DetectAndDecode((byte[])null)), WaitResult(detector.DetectAndDecode((byte[])null, Ownership.Copy)),
                         WaitResult(detector.DetectAndDecode(null, Format.Gray, 1, 1, 0, Ownership.Copy)),
                         WaitResult(detector.DetectAndDecode((Texture2D)null)) })
                Assert.AreEqual(Error.ErrorInvalidArgument, result.Error);
            Assert.AreEqual(0, bridge.DecodeCalls);
        }

        [Test]
        public void DisposeDoesNotBlockOnInFlightDecodeAndCompletesCleanly()
        {
            using var entered = new ManualResetEventSlim(false);
            using var release = new ManualResetEventSlim(false);
            var bridge = new FakeNativeBridge { OnDecode = () => { entered.Set(); Assert.IsTrue(release.Wait(TimeSpan.FromSeconds(5))); } };
            using var detector = new QrcodeDetector(bridge);
            Task<QrcodeResults> inFlight = null;
            try
            {
                inFlight = detector.DetectAndDecode(new byte[] { 7, 8 });
                Assert.IsTrue(entered.Wait(TimeSpan.FromSeconds(5)));
                detector.Dispose();
                Assert.AreEqual(1, bridge.ReleasedDetectors);
                Assert.IsFalse(inFlight.IsCompleted);
                release.Set();
                Assert.AreEqual(Error.OK, WaitResult(inFlight).Error);
                Assert.AreEqual(1, bridge.ReleasedResults);
            }
            finally
            {
                release.Set();
                try { inFlight?.Wait(TimeSpan.FromSeconds(5)); }
                catch (AggregateException) { }
            }
        }

        [Test]
        public void QueuedCopyDecodeObservesDisposeBeforeExecution()
        {
            using var gate = new SemaphoreSlim(0, 1);
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge, gate);
            var bytesTask = detector.DetectAndDecode(new byte[] { 1, 2, 3 }, Ownership.Copy);
            var pixelsTask = detector.DetectAndDecode(new byte[4], Format.Gray, 2, 2, 0, Ownership.Copy);
            detector.Dispose();
            gate.Release();
            try
            {
                Assert.AreEqual(Error.ErrorInvalidHandle, WaitResult(bytesTask).Error);
                Assert.AreEqual(Error.ErrorInvalidHandle, WaitResult(pixelsTask).Error);
                Assert.AreEqual(0, bridge.DecodeCalls);
                Assert.AreEqual(1, bridge.ReleasedDetectors);
            }
            finally { try { Task.WhenAll(bytesTask, pixelsTask).Wait(TimeSpan.FromSeconds(5)); } catch (AggregateException) { } }
        }

        [Test]
        public void AsyncOwnershipControlsMutationVisibilityAndCompactsStride()
        {
            using var gate = new SemaphoreSlim(0, 1);
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge, gate);

            byte[] encoded = { 1, 2, 3, 4 };
            byte[] expectedEncoded = { 1, 2, 3, 4 };
            var copyEncoded = detector.DetectAndDecode(encoded, Ownership.Copy);
            Array.Clear(encoded, 0, encoded.Length);
            gate.Release();
            Assert.AreEqual(Error.OK, WaitResult(copyEncoded).Error);
            Assert.IsTrue(expectedEncoded.SequenceEqual(bridge.LastData));

            Assert.IsTrue(gate.Wait(TimeSpan.FromSeconds(5)));
            byte[] borrowedEncoded = { 5, 6, 7, 8 };
            var borrowEncoded = detector.DetectAndDecode(borrowedEncoded, Ownership.Borrow);
            borrowedEncoded[0] = 99;
            gate.Release();
            Assert.AreEqual(Error.OK, WaitResult(borrowEncoded).Error);
            Assert.IsTrue(borrowedEncoded.SequenceEqual(bridge.LastData));

            Assert.IsTrue(gate.Wait(TimeSpan.FromSeconds(5)));
            byte[] padded = { 10, 11, 200, 201, 20, 21 };
            byte[] expectedPacked = { 10, 11, 20, 21 };
            var copyPixels = detector.DetectAndDecode(padded, Format.Gray, 2, 2, 4, Ownership.Copy);
            Array.Clear(padded, 0, padded.Length);
            gate.Release();
            Assert.AreEqual(Error.OK, WaitResult(copyPixels).Error);
            Assert.AreEqual(0, bridge.LastStride);
            Assert.IsTrue(expectedPacked.SequenceEqual(bridge.LastPixels));

            Assert.IsTrue(gate.Wait(TimeSpan.FromSeconds(5)));
            byte[] borrowedPixels = { 30, 31, 200, 201, 40, 41 };
            var borrowPixels = detector.DetectAndDecode(borrowedPixels, Format.Gray, 2, 2, 4, Ownership.Borrow);
            borrowedPixels[0] = 88;
            gate.Release();
            Assert.AreEqual(Error.OK, WaitResult(borrowPixels).Error);
            Assert.AreEqual(4, bridge.LastStride);
            Assert.IsTrue(borrowedPixels.SequenceEqual(bridge.LastPixels));
        }

        [Test]
        public void NativeAsyncCopyDecodesAfterCallerMutation()
        {
            using var detector = new QrcodeDetector();
            byte[] pgm = RenderQrPgmBytes(QrV1Hello);
            var encodedTask = detector.DetectAndDecode(pgm, Ownership.Copy);
            Array.Clear(pgm, 0, pgm.Length);
            CheckQr(WaitResult(encodedTask));

            byte[] padded = RenderQrPixels(QrV1Hello, Format.RGB, 8, 4, 5, true);
            var pixelTask = detector.DetectAndDecode(padded, Format.RGB, 232, 232, 232 * 3 + 5, Ownership.Copy);
            Array.Clear(padded, 0, padded.Length);
            CheckQr(WaitResult(pixelTask));
        }

        [Test]
        public void CopyRejectsInvalidArgumentsWithoutNativeCalls()
        {
            var bridge = new FakeNativeBridge();
            using var detector = new QrcodeDetector(bridge);
            foreach (var task in new[] {
                         detector.DetectAndDecode((byte[])null, Ownership.Copy),
                         detector.DetectAndDecode(Array.Empty<byte>(), Ownership.Copy),
                         detector.DetectAndDecode(new byte[] { 1 }, (Ownership)99),
                         detector.DetectAndDecode(null, Format.Gray, 1, 1, 0, Ownership.Copy),
                         detector.DetectAndDecode(Array.Empty<byte>(), Format.Gray, 1, 1, 0, Ownership.Copy),
                         detector.DetectAndDecode(new byte[4], Format.Gray, 2, 2, 1, Ownership.Copy),
                         detector.DetectAndDecode(new byte[3], Format.Gray, 2, 2, 0, Ownership.Copy),
                         detector.DetectAndDecode(new byte[16], Format.RGBA, 30000, 30000, 0, Ownership.Copy),
                         detector.DetectAndDecode(new byte[16], (Format)99, 1, 1, 0, Ownership.Copy),
                         detector.DetectAndDecode(new byte[16], Format.Gray, 2, 2, 0, (Ownership)99) })
                Assert.AreEqual(Error.ErrorInvalidArgument, WaitResult(task).Error);
            Assert.AreEqual(0, bridge.DecodeCalls);
        }

        [Test]
        public void LoggerCreationReportsErrorsAndSkipsSinkRegistrationWithoutListeners()
        {
            var invalidBridge = new FakeNativeBridge();
            Assert.Throws<ArgumentOutOfRangeException>(() => new QrcodeLogger((QrcodeLog.LogLevel)(-1), invalidBridge));
            Assert.Throws<ArgumentOutOfRangeException>(() => new QrcodeLogger((QrcodeLog.LogLevel)99, invalidBridge));
            Assert.AreEqual(0, invalidBridge.CreatedLoggers);

            foreach (var (code, expected) in new[] { (-6, Error.ErrorOutOfMemory), (-7, Error.ErrorInternal),
                         (-999, Error.ErrorUnknown), (0, Error.ErrorInternal) })
            {
                var failBridge = new FakeNativeBridge { LoggerHandle = default, CreateLoggerError = code };
                var failure = Assert.Throws<QrcodeInitializationException>(() =>
                    new QrcodeLogger(QrcodeLog.LogLevel.Warn, failBridge));
                Assert.AreEqual(expected, failure.ErrorCode);
                Assert.AreEqual(0, failBridge.ReleasedLoggers);
            }

            var leakedBridge = new FakeNativeBridge { CreateLoggerError = -6 };
            Assert.AreEqual(Error.ErrorOutOfMemory,
                Assert.Throws<QrcodeInitializationException>(() =>
                    new QrcodeLogger(QrcodeLog.LogLevel.Warn, leakedBridge)).ErrorCode);
            Assert.AreEqual(1, leakedBridge.ReleasedLoggers);

            var lazyBridge = new FakeNativeBridge();
            var logger = new QrcodeLogger(QrcodeLog.LogLevel.Verbose, lazyBridge);
            Assert.AreEqual(Error.OK, logger.SetMinimumLogLevel(QrcodeLog.LogLevel.Debug));
            using (new QrcodeDetector(new QrcodeDetectorOptions(logger), lazyBridge))
            {
                Assert.AreEqual(lazyBridge.LoggerHandle.RawHandle, lazyBridge.LastCreateDetectorLogger.RawHandle);
                Assert.AreEqual(Bridge.DetectorLogFlagNone, lazyBridge.LastCreateDetectorLogFlags);
            }
            Assert.AreEqual(1, lazyBridge.CreatedLoggers);
            Assert.AreEqual(0, lazyBridge.AddLoggerSinkCalls);
            Assert.AreEqual(0, lazyBridge.RemoveLoggerSinkCalls);
            Assert.AreEqual(0, lazyBridge.SetLoggerSinkLevelCalls);
            Assert.AreEqual(1, lazyBridge.ReleasedDetectors);
            Assert.AreEqual(0, lazyBridge.ReleasedLoggers);

            logger.Dispose();
            logger.Dispose();
            Assert.IsTrue(logger.IsDisposed);
            Assert.AreEqual(1, lazyBridge.ReleasedLoggers);
            Assert.AreEqual(Error.ErrorInvalidHandle, logger.SetMinimumLogLevel(QrcodeLog.LogLevel.Info));
        }

        [Test]
        public void DetectorOptionsForwardFlagsCleanUpFailuresAndRejectDisposedLogger()
        {
            var bridge = new FakeNativeBridge();
            using (new QrcodeDetector((QrcodeDetectorOptions)null, bridge))
            {
                Assert.IsTrue(bridge.LastCreateDetectorLogger.IsNull);
                Assert.AreEqual(Bridge.DetectorLogFlagNone, bridge.LastCreateDetectorLogFlags);
            }

            using (new QrcodeDetector(new QrcodeDetectorOptions(null, true), bridge))
            {
                Assert.IsTrue(bridge.LastCreateDetectorLogger.IsNull);
                Assert.AreEqual(Bridge.DetectorLogFlagPropagateToRuntime, bridge.LastCreateDetectorLogFlags);
            }

            using (var logger = new QrcodeLogger(QrcodeLog.LogLevel.Warn, bridge))
            {
                bridge.CreateError = -6;
                var failure = Assert.Throws<QrcodeInitializationException>(() =>
                    new QrcodeDetector(new QrcodeDetectorOptions(logger, true), bridge));
                Assert.AreEqual(Error.ErrorOutOfMemory, failure.ErrorCode);
                Assert.AreEqual(bridge.LoggerHandle.RawHandle, bridge.LastCreateDetectorLogger.RawHandle);
                Assert.AreEqual(Bridge.DetectorLogFlagPropagateToRuntime, bridge.LastCreateDetectorLogFlags);
                Assert.AreEqual(3, bridge.ReleasedDetectors);
            }
            Assert.AreEqual(1, bridge.ReleasedLoggers);

            var disposedLogger = new QrcodeLogger(QrcodeLog.LogLevel.Warn, bridge);
            disposedLogger.Dispose();
            int createdBefore = bridge.CreatedDetectors;
            Assert.AreEqual(Error.ErrorInvalidHandle,
                Assert.Throws<QrcodeInitializationException>(() =>
                    new QrcodeDetector(new QrcodeDetectorOptions(disposedLogger), bridge)).ErrorCode);
            Assert.AreEqual(createdBefore, bridge.CreatedDetectors);
        }

        [Test]
        public void ConcurrentDetectorConstructorVsLoggerDisposeUsesDeterministicBarriers()
        {
            using var enteredCreate = new ManualResetEventSlim(false);
            using var allowCreateExit = new ManualResetEventSlim(false);
            var bridge = new FakeNativeBridge
            {
                OnCreateDetector = (_, _) =>
                {
                    enteredCreate.Set();
                    Assert.IsTrue(allowCreateExit.Wait(TimeSpan.FromSeconds(5)));
                }
            };
            var logger = new QrcodeLogger(QrcodeLog.LogLevel.Warn, bridge);
            var options = new QrcodeDetectorOptions(logger);

            Task<QrcodeDetector> createTask = null;
            Task disposeTask = null;
            try
            {
                createTask = Task.Run(() => new QrcodeDetector(options, bridge));
                Assert.IsTrue(enteredCreate.Wait(TimeSpan.FromSeconds(5)));

                disposeTask = Task.Run(() => logger.Dispose());
                Assert.IsTrue(SpinWait.SpinUntil(() => logger.IsDisposed, TimeSpan.FromSeconds(5)));
                Assert.AreEqual(0, bridge.ReleasedLoggers);
                Assert.AreEqual(Error.ErrorInvalidHandle,
                    Assert.Throws<QrcodeInitializationException>(() => new QrcodeDetector(options, bridge)).ErrorCode);
            }
            finally
            {
                allowCreateExit.Set();
            }

            using (WaitResult(createTask)) { }
            Assert.IsTrue(disposeTask.Wait(TimeSpan.FromSeconds(5)));
            Assert.AreEqual(1, bridge.CreatedDetectors);
            Assert.IsFalse(bridge.UsedReleasedLogger);
            Assert.AreEqual(1, bridge.ReleasedDetectors);
            Assert.AreEqual(1, bridge.ReleasedLoggers);

            var raceBridge = new FakeNativeBridge();
            var raceLogger = new QrcodeLogger(QrcodeLog.LogLevel.Info, raceBridge);
            var raceOptions = new QrcodeDetectorOptions(raceLogger);
            const int workerCount = 8;
            using var ready = new CountdownEvent(workerCount + 1);
            using var start = new ManualResetEventSlim(false);
            var threads = new Thread[workerCount + 1];
            var errors = new List<Exception>();
            var errorGate = new object();
            for (int i = 0; i < workerCount; i++)
            {
                threads[i] = new Thread(() =>
                {
                    ready.Signal();
                    if (!start.Wait(TimeSpan.FromSeconds(5))) return;
                    try
                    {
                        using var detector = new QrcodeDetector(raceOptions, raceBridge);
                    }
                    catch (QrcodeInitializationException ex)
                    {
                        if (ex.ErrorCode != Error.ErrorInvalidHandle)
                            lock (errorGate) errors.Add(ex);
                    }
                    catch (Exception ex)
                    {
                        lock (errorGate) errors.Add(ex);
                    }
                });
                threads[i].Start();
            }
            threads[workerCount] = new Thread(() =>
            {
                ready.Signal();
                if (start.Wait(TimeSpan.FromSeconds(5))) raceLogger.Dispose();
            });
            threads[workerCount].Start();

            bool timedOut = false;
            try { Assert.IsTrue(ready.Wait(TimeSpan.FromSeconds(5))); }
            finally
            {
                start.Set();
                foreach (var thread in threads) timedOut |= !thread.Join(TimeSpan.FromSeconds(5));
            }
            Assert.IsFalse(timedOut);
            Assert.AreEqual(0, errors.Count);
            Assert.IsFalse(raceBridge.UsedReleasedLogger);
            Assert.IsTrue(raceLogger.IsDisposed);
            Assert.AreEqual(1, raceBridge.ReleasedLoggers);
            Assert.AreEqual(raceBridge.CreatedDetectors, raceBridge.ReleasedDetectors);
        }
    }
}
