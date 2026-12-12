using System;
using System.Collections.Generic;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using NUnit.Framework;
using UnityEngine;
using ZZT.QRCode.Native;
using static ZZT.QRCode.Tests.QrcodeTestFixtures;
using Format = ZZT.QRCode.QrcodeDetector.PixelFormat;
using Error = ZZT.QRCode.QrcodeResults.ErrorCode;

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
            foreach (var method in typeof(Bridge).GetMethods(BindingFlags.Static | BindingFlags.NonPublic | BindingFlags.Public))
            {
                var import = method.GetCustomAttribute<DllImportAttribute>();
                if (import != null) Assert.AreEqual(CallingConvention.Cdecl, import.CallingConvention, import.EntryPoint);
            }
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
        public void TextureRowsAreFlippedForRawAndConvertedFormats()
        {
            using var detector = new QrcodeDetector();
            Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync((Texture2D)null).Error);
            foreach (var format in new[] { TextureFormat.RGBA32, TextureFormat.RGB565 })
            {
                var texture = new Texture2D(232, 232, format, false);
                try
                {
                    byte[] rgba = RenderQrPixels(QrV1Hello, Format.RGBA, 8, 4, 0, false, true);
                    if (format == TextureFormat.RGB565)
                    {
                        // Monochrome black and white are 0x0000 and 0xffff in RGB565.
                        var packed = new byte[232 * 232 * 2];
                        for (int i = 0; i < packed.Length; i += 2) packed[i] = packed[i + 1] = rgba[i * 2];
                        texture.LoadRawTextureData(packed);
                    }
                    else texture.LoadRawTextureData(rgba);
                    texture.Apply(false, false);
                    CheckQr(detector.DetectAndDecodeSync(texture));
                    texture.Apply(false, true);
                    Assert.AreEqual(Error.ErrorInvalidArgument, detector.DetectAndDecodeSync(texture).Error);
                }
                finally { UnityEngine.Object.DestroyImmediate(texture); }
            }
        }

        [Test]
        public void RuntimeSinkCanUnsubscribeDuringDelivery()
        {
            var messages = new List<string>();
            void Record(QrcodeLog.LogLevel level, string message)
            {
                if (level == QrcodeLog.LogLevel.Info) messages.Add(message);
            }
            void Once(QrcodeLog.LogLevel level, string message)
            {
                Record(level, message);
                QrcodeLog.OnLogMessage -= Once;
            }
            Assert.AreEqual(Error.OK, QrcodeLog.SetMinimumLogLevel(QrcodeLog.LogLevel.Info));
            try
            {
                QrcodeLog.OnLogMessage += Record;
                new QrcodeDetector().Dispose();
                QrcodeLog.OnLogMessage -= Record;
                new QrcodeDetector().Dispose();
                Assert.AreEqual(2, messages.Count);
                Assert.IsTrue(messages[0].Contains("detector created"));
                Assert.IsTrue(messages[1].Contains("detector released"));
                QrcodeLog.OnLogMessage += Once;
                var task = Task.Run(() => new QrcodeDetector().Dispose());
                Assert.IsTrue(task.Wait(TimeSpan.FromSeconds(5)));
                Assert.AreEqual(3, messages.Count);
            }
            finally
            {
                QrcodeLog.OnLogMessage -= Record;
                QrcodeLog.OnLogMessage -= Once;
                QrcodeLog.SetMinimumLogLevel(QrcodeLog.LogLevel.Warn);
            }
        }
    }
}
