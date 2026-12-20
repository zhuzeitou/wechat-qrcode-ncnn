using System;
using NUnit.Framework;
using UnityEngine;
using static ZZT.QRCode.Tests.QrcodeTestFixtures;

namespace ZZT.QRCode.ManagedTests
{
    [TestFixture]
    public class WebCamTextureTests
    {
        [Test]
        public void PublicCameraOverloadsDecodeMirroredRoiInFullFrameCoordinates()
        {
            const int width = 320, height = 240, x = 24, y = 20;
            var region = new QrcodeRegion(x - 4, y - 4, 124, 124);
            var frame = RenderQrColor32(QrV1Hello, width, height, x, y, bottomUp: false);
            using var detector = new QrcodeDetector();
            var camera = new WebCamTexture(width, height, frame, verticallyMirrored: true);
            try
            {
                camera.Play();
                var reference = detector.DetectAndDecodeSync(camera);
                Assert.AreEqual(QrcodeResults.ErrorCode.OK, reference.Error);
                Assert.AreEqual(1, reference.Results.Length);
                var expected = reference.Results[0].Points;
                Assert.AreEqual(3, expected.Length);

                void Check(QrcodeResults result)
                {
                    Assert.AreEqual(QrcodeResults.ErrorCode.OK, result.Error);
                    Assert.AreEqual(1, result.Results.Length);
                    Assert.AreEqual("HELLO", result.Results[0].Text);
                    var points = result.Results[0].Points;
                    Assert.AreEqual(expected.Length, points.Length);
                    for (int i = 0; i < points.Length; i++)
                    {
                        Assert.IsTrue(Math.Abs(expected[i].X - points[i].X) <= 2f);
                        Assert.IsTrue(Math.Abs(expected[i].Y - points[i].Y) <= 2f);
                    }
                }

                Check(detector.DetectAndDecodeSync(camera, region));
                var pending = detector.DetectAndDecode(camera, region, new Color32[width * height]);
                Assert.IsTrue(pending.Wait(TimeSpan.FromSeconds(5)), "Async camera decode timed out.");
                Check(pending.GetAwaiter().GetResult());

                QrcodeResults processed = null;
                using var processor = new QrcodeFrameProcessor(detector, new QrcodeFrameProcessorOptions(),
                    result => processed = result, () => 0L, 1, null, work => work());
                Assert.AreEqual(QrcodeFrameSubmitResult.Accepted, processor.Submit(camera, region));
                Check(processed);
            }
            finally
            {
                UnityEngine.Object.DestroyImmediate(camera);
            }
        }
    }
}
