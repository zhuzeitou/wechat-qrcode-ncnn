package xyz.zhuzeitou.qrcode;

import android.graphics.Bitmap;
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat;

import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class QrcodeDetectorTest {

    private static final class LogEntry {
        final LogLevel level;
        final String message;

        LogEntry(LogLevel level, String message) {
            this.level = level;
            this.message = message;
        }
    }

    private static class FakeNativeBridge implements NativeBridge {
        final List<Long> releasedDetectors = new CopyOnWriteArrayList<>();
        final List<Long> releasedResults = new CopyOnWriteArrayList<>();
        final AtomicInteger decodeCallCount = new AtomicInteger(0);
        final List<LogEntry> logs = new CopyOnWriteArrayList<>();
        final AtomicLong nextResultHandle = new AtomicLong(2000L);

        private final long initialDetectorHandle;
        int createError;
        int lastError = QrcodeResults.QrcodeErrorCode.OK.getValue();
        int resultSize = 0;
        int pixelFormat;
        int pixelWidth;
        int pixelHeight;
        int pixelStride;
        String resultText = "";
        float[][] resultPoints = new float[0][];
        RuntimeException decodeRuntimeException;
        RuntimeException textRuntimeException;
        Error textError;

        FakeNativeBridge() {
            this(201L, QrcodeResults.QrcodeErrorCode.OK.getValue());
        }

        FakeNativeBridge(long initialDetectorHandle) {
            this(initialDetectorHandle, QrcodeResults.QrcodeErrorCode.OK.getValue());
        }

        FakeNativeBridge(long initialDetectorHandle, int createError) {
            this.initialDetectorHandle = initialDetectorHandle;
            this.createError = createError;
        }

        @Override
        public long createDetector() {
            lastError = createError;
            return initialDetectorHandle;
        }

        @Override
        public void releaseDetector(long nativeDetector) {
            releasedDetectors.add(nativeDetector);
        }

        @Override
        public long detectAndDecodePath(long nativeDetector, String path) {
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodeData(long nativeDetector, byte[] data) {
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, byte[] pixels, int format, int width, int height, int stride) {
            pixelFormat = format;
            pixelWidth = width;
            pixelHeight = height;
            pixelStride = stride;
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, int[] pixels, int format, int width, int height, int stride) {
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public void releaseResult(long nativeResult) {
            releasedResults.add(nativeResult);
        }

        @Override
        public int getResultSize(long nativeResult) {
            return resultSize;
        }

        @Override
        public String getResultText(long nativeResult, int index) {
            if (textError != null) throw textError;
            if (textRuntimeException != null) throw textRuntimeException;
            return resultText;
        }

        @Override
        public float[][] getResultPoints(long nativeResult, int index) {
            return resultPoints;
        }

        @Override
        public int getLastError() {
            return lastError;
        }

        @Override
        public void log(LogLevel level, String message) {
            logs.add(new LogEntry(level, message));
        }
    }

    @Test
    public void concurrentCloseReleasesNativeDetectorExactlyOnceAndShortCircuitsFurtherCalls() throws Exception {
        FakeNativeBridge bridge = new FakeNativeBridge(77L);
        QrcodeDetector detector = new QrcodeDetector(bridge);

        int threadCount = 16;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(threadCount);
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            for (int i = 0; i < threadCount; i++) {
                pool.execute(() -> {
                    try {
                        startGate.await();
                        detector.close();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneGate.countDown();
                    }
                });
            }
            startGate.countDown();
            assertTrue(doneGate.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(Collections.singletonList(77L), bridge.releasedDetectors);

        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                detector.detectQRCodeSync("/tmp/a.png").errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                detector.detectQRCodeSync(new byte[]{1, 2, 3}).errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                detector.detectQRCodeSync(new byte[]{0}, QrcodeDetector.PixelFormat.GRAY, 1, 1).errorCode);
        assertEquals(0, bridge.decodeCallCount.get());
    }

    private void assertInitializationFailure(
            long handle,
            int createError,
            QrcodeResults.QrcodeErrorCode expectedErrorCode,
            List<Long> expectedReleased
    ) {
        FakeNativeBridge bridge = new FakeNativeBridge(handle, createError);
        try {
            new QrcodeDetector(bridge);
            fail("Expected QrcodeInitializationException");
        } catch (QrcodeInitializationException e) {
            assertEquals(expectedErrorCode, e.getErrorCode());
            assertTrue(e.getMessage().contains(expectedErrorCode.name()));
        }
        assertEquals(expectedReleased, bridge.releasedDetectors);
        boolean foundErrorLog = false;
        for (LogEntry entry : bridge.logs) {
            if (entry.level == LogLevel.ERROR && entry.message.contains(expectedErrorCode.name())) {
                foundErrorLog = true;
                break;
            }
        }
        assertTrue("Expected LogLevel.ERROR log entry for " + expectedErrorCode, foundErrorLog);
    }

    @Test
    public void failedDetectorCreationThrowsInitializationExceptionForNativeErrors() {
        assertInitializationFailure(0L, QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY.getValue(),
                QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY, Collections.emptyList());
        assertInitializationFailure(0L, QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.getValue(),
                QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, Collections.emptyList());
        assertInitializationFailure(0L, -999,
                QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN, Collections.emptyList());
    }

    @Test
    public void failedDetectorCreationWithZeroHandleAndOkErrorMapsToErrorInternal() {
        assertInitializationFailure(0L, QrcodeResults.QrcodeErrorCode.OK.getValue(),
                QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, Collections.emptyList());
    }

    @Test
    public void failedDetectorCreationWithNonZeroHandleAndErrorReleasesLeakedHandleOnce() {
        assertInitializationFailure(88L, QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY.getValue(),
                QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY, Collections.singletonList(88L));
    }

    @Test
    public void initializationExceptionDefaultsNullErrorCodeToUnknown() {
        QrcodeInitializationException defaultMsg = new QrcodeInitializationException(null);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN, defaultMsg.getErrorCode());
        assertTrue(defaultMsg.getMessage().contains(QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN.name()));

        QrcodeInitializationException customMsg = new QrcodeInitializationException(null, "custom message");
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN, customMsg.getErrorCode());
        assertEquals("custom message", customMsg.getMessage());
    }

    @Test
    public void nullArgumentsReturnInvalidArgumentIncludingNullPixelFormat() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        QrcodeDetector detector = new QrcodeDetector(bridge);
        detector.close();

        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync((String) null).errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync((byte[]) null).errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync((Bitmap) null).errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync(null, QrcodeDetector.PixelFormat.GRAY, 1, 1).errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync(new byte[]{1}, null, 1, 1).errorCode);
        assertEquals(0, bridge.decodeCallCount.get());
    }

    @Test
    public void rawPixelFormatsMatchNativeAbi() {
        PixelFormat[] byNativeValue = {
                PixelFormat.GRAY, PixelFormat.RGB, PixelFormat.BGR, PixelFormat.RGBA,
                PixelFormat.BGRA, PixelFormat.ARGB, PixelFormat.ABGR
        };
        FakeNativeBridge bridge = new FakeNativeBridge();
        try (QrcodeDetector detector = new QrcodeDetector(bridge)) {
            byte[] pixels = new byte[4];
            for (int code = 0; code < byNativeValue.length; ++code) {
                PixelFormat format = byNativeValue[code];
                assertEquals(code, format.nativeValue());
                detector.detectQRCodeSync(pixels, format, 1, 1);
                assertEquals(code, bridge.pixelFormat);
            }
        }
    }

    @Test
    public void rawPixelsSupportPaddedAndPackedRows() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        QrcodeDetector.PixelFormat gray = QrcodeDetector.PixelFormat.GRAY;
        byte[] pixels = new byte[64 + 12];
        QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run);
        try (detector) {
            assertEquals(QrcodeResults.QrcodeErrorCode.OK,
                    detector.detectQRCodeSync(pixels, gray, 12, 2, 64).errorCode);
            assertEquals(12, bridge.pixelWidth);
            assertEquals(2, bridge.pixelHeight);
            assertEquals(64, bridge.pixelStride);
            detector.detectQRCodeSync(pixels, gray, 12, 2);
            assertEquals(0, bridge.pixelStride);

            AtomicReference<QrcodeResults> result = new AtomicReference<>();
            detector.detectQRCode(pixels, gray, 12, 2, 64, result::set);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, result.get().errorCode);
            assertEquals(64, bridge.pixelStride);
            detector.detectQRCode(pixels, gray, 12, 2, result::set);
            assertEquals(0, bridge.pixelStride);

            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(null, gray, 12, 2, 64).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(pixels, null, 12, 2, 64).errorCode);
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                detector.detectQRCodeSync(pixels, gray, 12, 2, 64).errorCode);
        assertEquals(4, bridge.decodeCallCount.get());
    }

    @Test
    public void unexpectedRuntimeExceptionMapsToErrorInternalLogsAndReleasesResult() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.resultSize = 1;
        bridge.textRuntimeException = new IllegalStateException("corrupt native state");

        QrcodeDetector detector = new QrcodeDetector(bridge);
        QrcodeResults res = detector.detectQRCodeSync("/tmp/test.png");

        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, res.errorCode);
        assertNull(res.qrcodeResults);
        assertEquals(Collections.singletonList(2001L), bridge.releasedResults);
        boolean foundErrorLog = false;
        for (LogEntry entry : bridge.logs) {
            if (entry.level == LogLevel.ERROR && entry.message.contains("IllegalStateException")) {
                foundErrorLog = true;
                break;
            }
        }
        assertTrue(foundErrorLog);
    }

    @Test
    public void pendingJniOutOfMemoryErrorPropagatesAndStillReleasesResult() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.resultSize = 1;
        bridge.textError = new OutOfMemoryError("NewString OOM");

        QrcodeDetector detector = new QrcodeDetector(bridge);
        try {
            detector.detectQRCodeSync("/tmp/oom.png");
            fail("Expected OutOfMemoryError to propagate");
        } catch (OutOfMemoryError oom) {
            assertEquals("NewString OOM", oom.getMessage());
        }
        assertEquals(Collections.singletonList(2001L), bridge.releasedResults);
    }

    @Test
    public void parseResultHandlesValidDataNullTextMalformedPointsAndNegativeSize() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.resultSize = 1;
        bridge.resultText = null;
        bridge.resultPoints = new float[][]{
                new float[]{12f, 34f},
                null,
                new float[]{56f}
        };

        QrcodeDetector detector = new QrcodeDetector(bridge);
        QrcodeResults okRes = detector.detectQRCodeSync(new byte[]{1, 2, 3});
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, okRes.errorCode);
        assertNotNull(okRes.qrcodeResults);
        assertEquals(1, okRes.qrcodeResults.length);
        assertEquals("", okRes.qrcodeResults[0].text);
        assertEquals(3, okRes.qrcodeResults[0].resultPoints.length);
        assertEquals(12f, okRes.qrcodeResults[0].resultPoints[0].x, 0f);
        assertEquals(34f, okRes.qrcodeResults[0].resultPoints[0].y, 0f);
        assertEquals(0f, okRes.qrcodeResults[0].resultPoints[1].x, 0f);
        assertEquals(0f, okRes.qrcodeResults[0].resultPoints[1].y, 0f);
        assertEquals(56f, okRes.qrcodeResults[0].resultPoints[2].x, 0f);
        assertEquals(0f, okRes.qrcodeResults[0].resultPoints[2].y, 0f);
        assertEquals(Collections.singletonList(2001L), bridge.releasedResults);

        bridge.resultSize = -1;
        QrcodeResults negRes = detector.detectQRCodeSync(new byte[]{1, 2, 3});
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, negRes.errorCode);

        bridge.lastError = QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED.getValue();
        QrcodeResults errRes = detector.detectQRCodeSync(new byte[]{1, 2, 3});
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, errRes.errorCode);
    }

    @Test
    public void asyncCallbackDeliversResultAndMapsRuntimeException() throws Exception {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.decodeRuntimeException = new RuntimeException("boom");

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<QrcodeResults> captured = new AtomicReference<>();
        QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run);

        detector.detectQRCode("/tmp/x.png", results -> {
            captured.set(results);
            latch.countDown();
        });

        assertTrue(latch.await(2, TimeUnit.SECONDS));
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, captured.get().errorCode);
    }
}
