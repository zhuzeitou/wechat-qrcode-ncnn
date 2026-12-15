package xyz.zhuzeitou.qrcode;

import android.graphics.Bitmap;
import xyz.zhuzeitou.qrcode.QrcodeDetector.InputOwnership;
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class QrcodeDetectorTest {

    private static final MainThreadDispatcher NOOP_MAIN_DISPATCHER = new MainThreadDispatcher() {
        @Override
        public boolean isMainThread() {
            return true;
        }

        @Override
        public boolean post(Runnable task) {
            task.run();
            return true;
        }
    };

    private static final class SinkEntry {
        final ManagedLogSink sink;
        final long token;

        SinkEntry(ManagedLogSink sink, long token) {
            this.sink = sink;
            this.token = token;
        }
    }

    /**
     * Shared fake bridge; package-visible so {@code QrcodeFrameProcessorTest} can reuse the same
     * deterministic native stub instead of duplicating it.
     */
    static class FakeNativeBridge implements NativeBridge {
        final List<Long> releasedDetectors = new CopyOnWriteArrayList<>();
        final List<Long> releasedResults = new CopyOnWriteArrayList<>();
        final AtomicInteger decodeCallCount = new AtomicInteger(0);
        final AtomicInteger createCallCount = new AtomicInteger(0);
        final AtomicInteger createWithOptionsCallCount = new AtomicInteger(0);
        final List<QrcodeLogEvent> logs = new CopyOnWriteArrayList<>();
        final AtomicLong nextResultHandle = new AtomicLong(2000L);
        final AtomicLong nextLoggerHandle = new AtomicLong(900L);
        final AtomicLong nextSinkId = new AtomicLong(1L);
        final Map<Long, SinkEntry> sinks = new HashMap<>();

        private final long initialDetectorHandle;
        int createError;
        int lastError = QrcodeResults.QrcodeErrorCode.OK.getValue();
        int resultSize = 0;
        volatile long lastOptionsLoggerHandle;
        volatile int lastOptionsLogFlags;
        boolean allowLoggerCalls;
        volatile byte[] capturedData;
        volatile byte[] capturedPixels;
        volatile int[] capturedIntPixels;
        volatile int pixelFormat;
        volatile int pixelWidth;
        volatile int pixelHeight;
        volatile int pixelStride;
        volatile ByteBuffer capturedByteBuffer;
        volatile byte[] capturedBufferPixels;
        volatile int bufferOffset;
        volatile int bufferLength;
        volatile int bufferStride;
        volatile int lastRoiX;
        volatile int lastRoiY;
        volatile int lastRoiWidth;
        volatile int lastRoiHeight;
        volatile Bitmap capturedBitmap;
        final AtomicInteger bitmapDecodeCalls = new AtomicInteger(0);
        volatile boolean nativeBitmapSupported;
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
            createCallCount.incrementAndGet();
            lastError = createError;
            return initialDetectorHandle;
        }

        @Override
        public long createDetectorWithOptions(long loggerHandle, int logFlags) {
            createWithOptionsCallCount.incrementAndGet();
            lastOptionsLoggerHandle = loggerHandle;
            lastOptionsLogFlags = logFlags;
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
            capturedData = data == null ? null : Arrays.copyOf(data, data.length);
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, byte[] pixels, int format, int width, int height, int stride) {
            capturedPixels = pixels == null ? null : Arrays.copyOf(pixels, pixels.length);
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
            capturedIntPixels = pixels == null ? null : Arrays.copyOf(pixels, pixels.length);
            pixelFormat = format;
            pixelWidth = width;
            pixelHeight = height;
            pixelStride = stride;
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, ByteBuffer pixels, int format, int width, int height,
                                          int stride, int offset, int length) {
            capturedByteBuffer = pixels;
            bufferOffset = offset;
            bufferLength = length;
            bufferStride = stride;
            ByteBuffer snapshot = pixels.duplicate();
            snapshot.position(offset);
            snapshot.limit(offset + length);
            byte[] copied = new byte[length];
            snapshot.get(copied);
            capturedBufferPixels = copied;
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, byte[] pixels, int format, int width, int height,
                                             int stride, int x, int y, int regionWidth, int regionHeight) {
            capturedPixels = pixels == null ? null : Arrays.copyOf(pixels, pixels.length);
            pixelFormat = format;
            pixelWidth = width;
            pixelHeight = height;
            pixelStride = stride;
            lastRoiX = x;
            lastRoiY = y;
            lastRoiWidth = regionWidth;
            lastRoiHeight = regionHeight;
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, int[] pixels, int format, int width, int height,
                                             int stride, int x, int y, int regionWidth, int regionHeight) {
            lastRoiX = x;
            lastRoiY = y;
            lastRoiWidth = regionWidth;
            lastRoiHeight = regionHeight;
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, ByteBuffer pixels, int format, int width, int height,
                                             int stride, int offset, int length, int x, int y, int regionWidth,
                                             int regionHeight) {
            capturedByteBuffer = pixels;
            bufferOffset = offset;
            bufferLength = length;
            bufferStride = stride;
            lastRoiX = x;
            lastRoiY = y;
            lastRoiWidth = regionWidth;
            lastRoiHeight = regionHeight;
            ByteBuffer snapshot = pixels.duplicate();
            snapshot.position(offset);
            snapshot.limit(offset + length);
            byte[] copied = new byte[length];
            snapshot.get(copied);
            capturedBufferPixels = copied;
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodeBitmap(long nativeDetector, Bitmap bitmap) {
            capturedBitmap = bitmap;
            bitmapDecodeCalls.incrementAndGet();
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public long detectAndDecodeBitmapRoi(long nativeDetector, Bitmap bitmap, int x, int y, int regionWidth,
                                            int regionHeight) {
            capturedBitmap = bitmap;
            lastRoiX = x;
            lastRoiY = y;
            lastRoiWidth = regionWidth;
            lastRoiHeight = regionHeight;
            bitmapDecodeCalls.incrementAndGet();
            decodeCallCount.incrementAndGet();
            if (decodeRuntimeException != null) throw decodeRuntimeException;
            return nextResultHandle.incrementAndGet();
        }

        @Override
        public boolean isNativeBitmapSupported() {
            return nativeBitmapSupported;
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
        public void log(LogLevel level, QrcodeResults.QrcodeErrorCode errorCode, String operation, String message) {
            logs.add(new QrcodeLogEvent(level, errorCode, operation, message, 0L, 0L));
        }

        @Override
        public int createLogger(long[] outHandle) {
            if (!allowLoggerCalls) throw new AssertionError("Unexpected createLogger");
            outHandle[0] = nextLoggerHandle.incrementAndGet();
            return 0;
        }

        @Override
        public int releaseLogger(long loggerHandle) {
            if (!allowLoggerCalls) throw new AssertionError("Unexpected releaseLogger");
            return 0;
        }

        @Override
        public int addLogSink(long loggerHandle, Object sink, long lifetimeToken, int minLevel, long[] outSinkId) {
            if (!allowLoggerCalls) throw new AssertionError("Unexpected addLogSink");
            long id = nextSinkId.incrementAndGet();
            synchronized (this) {
                sinks.put(id, new SinkEntry((ManagedLogSink) sink, lifetimeToken));
            }
            outSinkId[0] = id;
            return 0;
        }

        @Override
        public int removeLogSink(long loggerHandle, long sinkId) {
            if (!allowLoggerCalls) throw new AssertionError("Unexpected removeLogSink");
            SinkEntry entry;
            synchronized (this) {
                entry = sinks.remove(sinkId);
            }
            if (entry != null) {
                entry.sink.onNativeSinkDestroyed(entry.token);
            }
            return 0;
        }

        @Override
        public int setLogSinkLevel(long loggerHandle, long sinkId, int minLevel) {
            if (!allowLoggerCalls) throw new AssertionError("Unexpected setLogSinkLevel");
            return 0;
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
        for (QrcodeLogEvent event : bridge.logs) {
            if (event.getLevel() == LogLevel.ERROR
                    && event.getErrorCode() == expectedErrorCode
                    && "QrcodeDetector.init".equals(event.getOperation())
                    && event.getDetectorId() == 0L
                    && event.getResultId() == 0L
                    && event.getMessage().contains(expectedErrorCode.name())) {
                foundErrorLog = true;
                break;
            }
        }
        assertTrue("Expected structured LogLevel.ERROR log event for " + expectedErrorCode, foundErrorLog);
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
                detector.detectQRCodeSync((byte[]) null, QrcodeDetector.PixelFormat.GRAY, 1, 1).errorCode);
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
                    detector.detectQRCodeSync((byte[]) null, gray, 12, 2, 64).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(pixels, null, 12, 2, 64).errorCode);
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                detector.detectQRCodeSync(pixels, gray, 12, 2, 64).errorCode);
        assertEquals(4, bridge.decodeCallCount.get());
    }

    @Test
    public void directByteBufferSyncIsZeroCopyAndPreservesPositionLimit() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run);
        ByteBuffer buffer = ByteBuffer.allocateDirect(16);
        for (int i = 0; i < 16; i++) {
            buffer.put(i, (byte) (i + 1));
        }
        buffer.position(4);
        buffer.limit(10);
        try {
            QrcodeResults results = detector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2, 3);

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, results.errorCode);
            assertSame(buffer, bridge.capturedByteBuffer);
            assertEquals(4, bridge.bufferOffset);
            assertEquals(6, bridge.bufferLength);
            assertEquals(3, bridge.bufferStride);
            assertArrayEquals(new byte[]{5, 6, 7, 8, 9, 10}, bridge.capturedBufferPixels);
            assertEquals(4, buffer.position());
            assertEquals(10, buffer.limit());
        } finally {
            detector.close();
        }
    }

    @Test
    public void directByteBufferRejectsHeapAndInvalidLayoutsWithoutNativeCalls() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run);
        try {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(ByteBuffer.allocate(16), PixelFormat.GRAY, 2, 2, 0).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(ByteBuffer.allocateDirect(3), PixelFormat.GRAY, 2, 2, 0).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(ByteBuffer.allocateDirect(16), PixelFormat.GRAY, 2, 2, 1).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(ByteBuffer.allocateDirect(16), PixelFormat.GRAY, 2, 2, -1).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(ByteBuffer.allocateDirect(16), PixelFormat.GRAY, 0, 2, 0).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(ByteBuffer.allocateDirect(16), PixelFormat.GRAY, 2, 0, 0).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(ByteBuffer.allocateDirect(16), null, 2, 2, 0).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync((ByteBuffer) null, PixelFormat.GRAY, 2, 2, 0).errorCode);

            ByteBuffer heap = ByteBuffer.allocate(16);
            AtomicReference<QrcodeResults> asyncError = new AtomicReference<>();
            detector.detectQRCode(heap, PixelFormat.GRAY, 2, 2, 0, InputOwnership.COPY, asyncError::set);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, asyncError.get().errorCode);
            asyncError.set(null);
            detector.detectQRCode(heap, PixelFormat.GRAY, 2, 2, asyncError::set);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, asyncError.get().errorCode);
            assertEquals(0, bridge.decodeCallCount.get());
            assertEquals(0, bridge.bitmapDecodeCalls.get());
            boolean heapLogFound = false;
            for (QrcodeLogEvent event : bridge.logs) {
                if (event.getLevel() == LogLevel.WARN
                        && event.getErrorCode() == QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
                        && event.getMessage().contains("heap ByteBuffer")) {
                    heapLogFound = true;
                    break;
                }
            }
            assertTrue(heapLogFound);
        } finally {
            detector.close();
        }
    }

    @Test
    public void directByteBufferAsyncBorrowFreezesViewAndCopyCompactsPaddedRows() throws Exception {
        FakeNativeBridge borrowBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(borrowBridge, blocked.executor)) {
            ByteBuffer buffer = ByteBuffer.allocateDirect(16);
            for (int i = 0; i < 16; i++) {
                buffer.put(i, (byte) (i + 1));
            }
            buffer.position(2);
            buffer.limit(8);
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(buffer, PixelFormat.GRAY, 2, 2, 4, InputOwnership.BORROW, capture);

            // Submission must have frozen offset/length and must not have moved the caller's view.
            assertEquals(2, buffer.position());
            assertEquals(8, buffer.limit());
            buffer.position(0);
            buffer.limit(16);
            buffer.put(2, (byte) 99);

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertEquals(2, borrowBridge.bufferOffset);
            assertEquals(6, borrowBridge.bufferLength);
            assertEquals(4, borrowBridge.bufferStride);
            assertArrayEquals(new byte[]{99, 4, 5, 6, 7, 8}, borrowBridge.capturedBufferPixels);
        }

        FakeNativeBridge copyBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(copyBridge, blocked.executor)) {
            ByteBuffer buffer = ByteBuffer.allocateDirect(8);
            byte[] paddedRows = {1, 2, -1, -2, 3, 4, -3, -4};
            for (int i = 0; i < paddedRows.length; i++) {
                buffer.put(i, paddedRows[i]);
            }
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(buffer, PixelFormat.GRAY, 2, 2, 4, InputOwnership.COPY, capture);
            for (int i = 0; i < buffer.capacity(); i++) {
                buffer.put(i, (byte) 0x55);
            }

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertEquals(0, copyBridge.pixelStride);
            assertEquals(0, copyBridge.pixelFormat);
            assertArrayEquals(new byte[]{1, 2, 3, 4}, copyBridge.capturedPixels);
            assertNull(copyBridge.capturedByteBuffer);
        }
    }

    @Test
    public void directByteBufferCopyAfterCloseFailsClosedBeforeDecode() throws Exception {
        FakeNativeBridge bridge = new FakeNativeBridge(401L);
        try (BlockedExecutor blocked = new BlockedExecutor()) {
            QrcodeDetector detector = new QrcodeDetector(bridge, blocked.executor);
            detector.close();

            ByteBuffer buffer = ByteBuffer.allocateDirect(8);
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(buffer, PixelFormat.GRAY, 2, 2, 4, InputOwnership.COPY, capture);

            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, capture.awaitResult(blocked).errorCode);
            assertTrue(detector.isClosed());
            assertEquals(0, bridge.decodeCallCount.get());
            assertNull(bridge.capturedPixels);
            assertNull(bridge.capturedByteBuffer);
        }
    }

    @Test
    public void bitmapDecodeModeRoutesNativeLockCopyAndIntPaths() {
        assertEquals(QrcodeDetector.BitmapDecodeMode.NATIVE_BITMAP,
                QrcodeDetector.selectBitmapDecodeMode(Bitmap.Config.ARGB_8888, true));
        assertEquals(QrcodeDetector.BitmapDecodeMode.NATIVE_BITMAP,
                QrcodeDetector.selectBitmapDecodeMode(Bitmap.Config.ALPHA_8, true));
        assertEquals(QrcodeDetector.BitmapDecodeMode.PIXEL_COPY,
                QrcodeDetector.selectBitmapDecodeMode(Bitmap.Config.ARGB_8888, false));
        assertEquals(QrcodeDetector.BitmapDecodeMode.PIXEL_COPY,
                QrcodeDetector.selectBitmapDecodeMode(Bitmap.Config.ALPHA_8, false));
        assertEquals(QrcodeDetector.BitmapDecodeMode.INT_ARGB,
                QrcodeDetector.selectBitmapDecodeMode(Bitmap.Config.RGB_565, true));
        assertEquals(QrcodeDetector.BitmapDecodeMode.INT_ARGB,
                QrcodeDetector.selectBitmapDecodeMode(null, true));
    }

    @Test
    public void directPixelBufferHelpersExposeLayoutAndSnapshotForFrameProcessor() {
        ByteBuffer buffer = ByteBuffer.allocateDirect(12);
        for (int i = 0; i < 12; i++) {
            buffer.put(i, (byte) (i + 1));
        }
        buffer.position(2);
        buffer.limit(10);

        QrcodeDetector.DirectPixelBufferLayout layout =
                QrcodeDetector.validateDirectPixelBuffer(buffer, PixelFormat.GRAY, 2, 2, 3);
        assertNotNull(layout);
        assertEquals(2, layout.offset);
        assertEquals(8, layout.length);
        assertEquals(2, layout.rowBytes);
        assertEquals(3, layout.effectiveStride);
        assertArrayEquals(new byte[]{3, 4, 6, 7},
                QrcodeDetector.snapshotDirectPixelBuffer(buffer, PixelFormat.GRAY, 2, 2, 3));
        assertEquals(2, buffer.position());
        assertEquals(10, buffer.limit());

        assertNull(QrcodeDetector.validateDirectPixelBuffer(ByteBuffer.allocate(12), PixelFormat.GRAY, 2, 2, 0));
        assertNull(QrcodeDetector.snapshotDirectPixelBuffer(ByteBuffer.allocateDirect(3), PixelFormat.GRAY, 2, 2, 0));

        FakeNativeBridge bridge = new FakeNativeBridge();
        QrcodeDetector detector = new QrcodeDetector(bridge);
        assertFalse(detector.isClosed());
        detector.close();
        assertTrue(detector.isClosed());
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
        for (QrcodeLogEvent event : bridge.logs) {
            if (event.getLevel() == LogLevel.ERROR
                    && event.getErrorCode() == QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL
                    && "QrcodeResults.parseResult".equals(event.getOperation())
                    && event.getDetectorId() == 0L
                    && event.getResultId() == 0L
                    && event.getMessage().contains("IllegalStateException")) {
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

    private static final class BlockedExecutor implements AutoCloseable {
        final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "test-blocked-executor");
            thread.setDaemon(true);
            return thread;
        });
        private final CountDownLatch gate = new CountDownLatch(1);
        private final CountDownLatch blockerStarted = new CountDownLatch(1);
        volatile Thread workerThread;

        BlockedExecutor() throws InterruptedException {
            executor.execute(() -> {
                workerThread = Thread.currentThread();
                blockerStarted.countDown();
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue("Blocked executor did not start in time", blockerStarted.await(5, TimeUnit.SECONDS));
        }

        void release() {
            gate.countDown();
        }

        @Override
        public void close() {
            gate.countDown();
            executor.shutdownNow();
        }
    }

    private static final class CallbackCapture implements QrcodeDetector.QrcodeCallback {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<QrcodeResults> result = new AtomicReference<>();
        final AtomicReference<Thread> thread = new AtomicReference<>();

        @Override
        public void onResult(QrcodeResults results) {
            thread.set(Thread.currentThread());
            result.set(results);
            latch.countDown();
        }

        QrcodeResults awaitResult(BlockedExecutor blocked) throws InterruptedException {
            assertEquals("Callback must not run before executor is released", 1, latch.getCount());
            blocked.release();
            assertTrue("Timed out waiting for callback", latch.await(5, TimeUnit.SECONDS));
            assertEquals("Callback must be dispatched via executor", blocked.workerThread, thread.get());
            return result.get();
        }
    }

    @Test
    public void asyncEncodedBytesOwnershipCopyVsBorrow() throws Exception {
        FakeNativeBridge copyBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(copyBridge, blocked.executor)) {
            byte[] copyInput = new byte[]{1, 2, 3, 4};
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(copyInput, InputOwnership.COPY, capture);
            copyInput[0] = 99;
            copyInput[3] = 88;

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertArrayEquals(new byte[]{1, 2, 3, 4}, copyBridge.capturedData);
        }

        FakeNativeBridge borrowBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(borrowBridge, blocked.executor)) {
            byte[] borrowInput = new byte[]{10, 20, 30};
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(borrowInput, InputOwnership.BORROW, capture);
            borrowInput[0] = 77;

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertArrayEquals(new byte[]{77, 20, 30}, borrowBridge.capturedData);
        }

        FakeNativeBridge defaultBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(defaultBridge, blocked.executor)) {
            byte[] defaultInput = new byte[]{5, 6, 7};
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(defaultInput, capture);
            defaultInput[1] = 66;

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertArrayEquals(new byte[]{5, 66, 7}, defaultBridge.capturedData);
        }
    }

    @Test
    public void asyncRawPixelsCopyCompactsPaddedRowsAndTrailingBytesWhileBorrowSharesBuffer() throws Exception {
        FakeNativeBridge paddedBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(paddedBridge, blocked.executor)) {
            byte[] padded = new byte[]{
                    1, 2, 3, 4, 5, 6, -1, -2,
                    7, 8, 9, 10, 11, 12
            };
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(padded, PixelFormat.RGB, 2, 2, 8, InputOwnership.COPY, capture);
            Arrays.fill(padded, (byte) 0x55);

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertEquals(PixelFormat.RGB.nativeValue(), paddedBridge.pixelFormat);
            assertEquals(2, paddedBridge.pixelWidth);
            assertEquals(2, paddedBridge.pixelHeight);
            assertEquals(0, paddedBridge.pixelStride);
            assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}, paddedBridge.capturedPixels);
        }

        FakeNativeBridge packedTrailingZeroStrideBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(packedTrailingZeroStrideBridge, blocked.executor)) {
            byte[] packedWithTrailing = new byte[]{11, 22, 33, 44, 99, 98, 97};
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(packedWithTrailing, PixelFormat.GRAY, 2, 2, 0, InputOwnership.COPY, capture);
            Arrays.fill(packedWithTrailing, (byte) 0);

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertEquals(0, packedTrailingZeroStrideBridge.pixelStride);
            assertArrayEquals(new byte[]{11, 22, 33, 44}, packedTrailingZeroStrideBridge.capturedPixels);
        }

        FakeNativeBridge packedTrailingExactStrideBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(packedTrailingExactStrideBridge, blocked.executor)) {
            byte[] packedWithTrailing = new byte[]{21, 22, 23, 24, 99, 98};
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(packedWithTrailing, PixelFormat.GRAY, 2, 2, 2, InputOwnership.COPY, capture);
            Arrays.fill(packedWithTrailing, (byte) 0);

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertEquals(0, packedTrailingExactStrideBridge.pixelStride);
            assertArrayEquals(new byte[]{21, 22, 23, 24}, packedTrailingExactStrideBridge.capturedPixels);
        }

        FakeNativeBridge borrowBridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(borrowBridge, blocked.executor)) {
            byte[] borrowed = new byte[]{1, 2, 0, 0, 3, 4};
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(borrowed, PixelFormat.GRAY, 2, 2, 4, InputOwnership.BORROW, capture);
            borrowed[0] = 99;

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
            assertEquals(4, borrowBridge.pixelStride);
            assertArrayEquals(new byte[]{99, 2, 0, 0, 3, 4}, borrowBridge.capturedPixels);
        }
    }

    @Test
    public void asyncRawPixelsCopyValidatesBytesPerPixelForAllFormats() throws Exception {
        PixelFormat[] formats = {
                PixelFormat.GRAY, PixelFormat.RGB, PixelFormat.BGR,
                PixelFormat.RGBA, PixelFormat.BGRA, PixelFormat.ARGB, PixelFormat.ABGR
        };
        int[] bpp = {1, 3, 3, 4, 4, 4, 4};
        for (int i = 0; i < formats.length; i++) {
            int expectedBytes = 2 * bpp[i];
            FakeNativeBridge okBridge = new FakeNativeBridge();
            try (BlockedExecutor blocked = new BlockedExecutor();
                 QrcodeDetector detector = new QrcodeDetector(okBridge, blocked.executor)) {
                byte[] exact = new byte[expectedBytes];
                CallbackCapture capture = new CallbackCapture();
                detector.detectQRCode(exact, formats[i], 2, 1, 0, InputOwnership.COPY, capture);
                assertEquals(QrcodeResults.QrcodeErrorCode.OK, capture.awaitResult(blocked).errorCode);
                assertEquals(expectedBytes, okBridge.capturedPixels.length);
                assertEquals(1, okBridge.decodeCallCount.get());
            }

            FakeNativeBridge shortBridge = new FakeNativeBridge();
            try (BlockedExecutor blocked = new BlockedExecutor();
                 QrcodeDetector detector = new QrcodeDetector(shortBridge, blocked.executor)) {
                byte[] tooShort = new byte[expectedBytes - 1];
                CallbackCapture capture = new CallbackCapture();
                detector.detectQRCode(tooShort, formats[i], 2, 1, 0, InputOwnership.COPY, capture);
                assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                        capture.awaitResult(blocked).errorCode);
                assertEquals(0, shortBridge.decodeCallCount.get());
            }
        }
    }

    @Test
    public void asyncCopyInvalidArgumentsDispatchViaExecutorWithoutNativeCalls() throws Exception {
        FakeNativeBridge bridge = new FakeNativeBridge();
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(bridge, blocked.executor)) {
            List<QrcodeResults> results = new CopyOnWriteArrayList<>();
            List<Thread> callbackThreads = new CopyOnWriteArrayList<>();
            int caseCount = 20;
            CountDownLatch latch = new CountDownLatch(caseCount);
            QrcodeDetector.QrcodeCallback collector = res -> {
                callbackThreads.add(Thread.currentThread());
                results.add(res);
                latch.countDown();
            };

            detector.detectQRCode((byte[]) null, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[0], InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[]{1, 2}, (InputOwnership) null, collector);
            detector.detectQRCode((byte[]) null, PixelFormat.RGBA, 1, 1, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[0], PixelFormat.RGBA, 1, 1, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[4], null, 1, 1, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[4], PixelFormat.RGBA, 1, 1, 0, (InputOwnership) null, collector);
            detector.detectQRCode(new byte[4], PixelFormat.GRAY, 0, 1, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[4], PixelFormat.GRAY, -1, 1, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[4], PixelFormat.GRAY, 1, 0, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[4], PixelFormat.GRAY, 1, -1, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[4], PixelFormat.GRAY, 1, 1, -1, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[16], PixelFormat.RGB, 2, 2, 5, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[15], PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[5], PixelFormat.GRAY, 2, 2, 4, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[16], PixelFormat.RGBA, 30000, 30000, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[16], PixelFormat.RGBA, Integer.MAX_VALUE, 1, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[16], PixelFormat.RGBA, 1, Integer.MAX_VALUE, 0, InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[16], PixelFormat.RGBA, Integer.MAX_VALUE, Integer.MAX_VALUE, 0,
                    InputOwnership.COPY, collector);
            detector.detectQRCode(new byte[16], PixelFormat.RGBA, Integer.MAX_VALUE, Integer.MAX_VALUE,
                    Integer.MAX_VALUE, InputOwnership.COPY, collector);

            detector.detectQRCode((byte[]) null, InputOwnership.COPY, null);
            detector.detectQRCode(new byte[]{1}, null, null);
            detector.detectQRCode((byte[]) null, PixelFormat.GRAY, 1, 1, 0, InputOwnership.COPY, null);

            assertTrue("Callbacks must not run before executor is released", results.isEmpty());
            blocked.release();
            assertTrue("Timed out waiting for invalid-argument callbacks", latch.await(5, TimeUnit.SECONDS));
            assertEquals(caseCount, results.size());
            for (QrcodeResults res : results) {
                assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, res.errorCode);
            }
            for (Thread t : callbackThreads) {
                assertEquals("Callback must be dispatched via executor", blocked.workerThread, t);
            }
            assertEquals(0, bridge.decodeCallCount.get());
        }
    }

    @Test
    public void asyncCopyAfterCloseAndCloseBeforeWorkerStartsReturnInvalidHandleViaExecutor() throws Exception {
        FakeNativeBridge closedBridge = new FakeNativeBridge(301L);
        try (BlockedExecutor blocked = new BlockedExecutor()) {
            QrcodeDetector detector = new QrcodeDetector(closedBridge, blocked.executor);
            detector.close();

            CallbackCapture dataCapture = new CallbackCapture();
            CallbackCapture pixelCapture = new CallbackCapture();
            CallbackCapture invalidArgCapture = new CallbackCapture();
            detector.detectQRCode(new byte[]{1, 2, 3}, InputOwnership.COPY, dataCapture);
            detector.detectQRCode(new byte[4], PixelFormat.RGBA, 1, 1, 0, InputOwnership.COPY, pixelCapture);
            detector.detectQRCode((byte[]) null, InputOwnership.COPY, invalidArgCapture);

            assertEquals(1, dataCapture.latch.getCount());
            assertEquals(1, pixelCapture.latch.getCount());
            assertEquals(1, invalidArgCapture.latch.getCount());
            blocked.release();

            assertTrue(dataCapture.latch.await(5, TimeUnit.SECONDS));
            assertTrue(pixelCapture.latch.await(5, TimeUnit.SECONDS));
            assertTrue(invalidArgCapture.latch.await(5, TimeUnit.SECONDS));
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, dataCapture.result.get().errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, pixelCapture.result.get().errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, invalidArgCapture.result.get().errorCode);
            assertEquals(blocked.workerThread, dataCapture.thread.get());
            assertEquals(blocked.workerThread, pixelCapture.thread.get());
            assertEquals(blocked.workerThread, invalidArgCapture.thread.get());
            assertEquals(0, closedBridge.decodeCallCount.get());
        }

        FakeNativeBridge raceBridge = new FakeNativeBridge(302L);
        try (BlockedExecutor blocked = new BlockedExecutor()) {
            QrcodeDetector detector = new QrcodeDetector(raceBridge, blocked.executor);

            CallbackCapture dataCapture = new CallbackCapture();
            CallbackCapture pixelCapture = new CallbackCapture();
            detector.detectQRCode(new byte[]{1, 2, 3}, InputOwnership.COPY, dataCapture);
            detector.detectQRCode(new byte[4], PixelFormat.RGBA, 1, 1, 0, InputOwnership.COPY, pixelCapture);
            detector.close();

            assertEquals(1, dataCapture.latch.getCount());
            assertEquals(1, pixelCapture.latch.getCount());
            blocked.release();

            assertTrue(dataCapture.latch.await(5, TimeUnit.SECONDS));
            assertTrue(pixelCapture.latch.await(5, TimeUnit.SECONDS));
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, dataCapture.result.get().errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, pixelCapture.result.get().errorCode);
            assertEquals(blocked.workerThread, dataCapture.thread.get());
            assertEquals(blocked.workerThread, pixelCapture.thread.get());
            assertEquals(0, raceBridge.decodeCallCount.get());
            assertEquals(Collections.singletonList(302L), raceBridge.releasedDetectors);
        }
    }

    @Test
    public void qrcodeLogEventStoresFieldsNormalizesNullsAndImplementsValueEquality() {
        QrcodeLogEvent event = new QrcodeLogEvent(
                LogLevel.DEBUG,
                QrcodeResults.QrcodeErrorCode.OK,
                "zzt_qrcode_detect_and_decode_pixels",
                "decoded 1 code",
                0x8000000000000001L,
                -1L
        );
        assertEquals(LogLevel.DEBUG, event.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, event.getErrorCode());
        assertEquals("zzt_qrcode_detect_and_decode_pixels", event.getOperation());
        assertEquals("decoded 1 code", event.getMessage());
        assertEquals(0x8000000000000001L, event.getDetectorId());
        assertEquals(-1L, event.getResultId());

        QrcodeLogEvent equalEvent = new QrcodeLogEvent(
                LogLevel.DEBUG,
                QrcodeResults.QrcodeErrorCode.OK,
                "zzt_qrcode_detect_and_decode_pixels",
                "decoded 1 code",
                0x8000000000000001L,
                -1L
        );
        assertEquals(event, equalEvent);
        assertEquals(event.hashCode(), equalEvent.hashCode());
        assertTrue(event.toString().contains("zzt_qrcode_detect_and_decode_pixels"));

        QrcodeLogEvent differentId = new QrcodeLogEvent(
                LogLevel.DEBUG,
                QrcodeResults.QrcodeErrorCode.OK,
                "zzt_qrcode_detect_and_decode_pixels",
                "decoded 1 code",
                0L,
                -1L
        );
        assertNotEquals(event, differentId);
        assertFalse(event.equals(null));

        QrcodeLogEvent normalized = new QrcodeLogEvent(LogLevel.WARN, null, null, null, 0L, 0L);
        assertEquals(LogLevel.WARN, normalized.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN, normalized.getErrorCode());
        assertEquals("", normalized.getOperation());
        assertEquals("", normalized.getMessage());
        assertEquals(0L, normalized.getDetectorId());
        assertEquals(0L, normalized.getResultId());

        try {
            new QrcodeLogEvent(null, QrcodeResults.QrcodeErrorCode.OK, "op", "msg", 0L, 0L);
            fail("Expected NullPointerException for null level");
        } catch (NullPointerException expected) {
            assertEquals("level", expected.getMessage());
        }
    }

    @Test
    public void qrcodeErrorCodeFromValueMapsUnknownCodesToErrorUnknown() {
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, QrcodeResults.QrcodeErrorCode.fromValue(0));
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, QrcodeResults.QrcodeErrorCode.fromValue(-1));
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN, QrcodeResults.QrcodeErrorCode.fromValue(-999));
    }

    @Test
    public void managedErrorAndClosedHandleLogsEmitStructuredEvents() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run);

        bridge.decodeRuntimeException = new IllegalStateException("native boom");
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL,
                detector.detectQRCodeSync(new byte[]{1, 2}).errorCode);
        bridge.decodeRuntimeException = null;

        bridge.resultSize = -3;
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL,
                detector.detectQRCodeSync("/tmp/neg.png").errorCode);
        bridge.resultSize = 0;

        detector.close();
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                detector.detectQRCodeSync("/tmp/closed.png").errorCode);
        detector.detectQRCode(new byte[]{1}, InputOwnership.COPY, results -> {});

        assertEquals(4, bridge.logs.size());

        QrcodeLogEvent decodeEx = bridge.logs.get(0);
        assertEquals(LogLevel.ERROR, decodeEx.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, decodeEx.getErrorCode());
        assertEquals("detectQRCodeSync(byte[])", decodeEx.getOperation());
        assertEquals(0L, decodeEx.getDetectorId());
        assertEquals(0L, decodeEx.getResultId());
        assertTrue(decodeEx.getMessage().contains("IllegalStateException"));

        QrcodeLogEvent negSize = bridge.logs.get(1);
        assertEquals(LogLevel.ERROR, negSize.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, negSize.getErrorCode());
        assertEquals("QrcodeResults.parseResult", negSize.getOperation());
        assertEquals(0L, negSize.getDetectorId());
        assertEquals(0L, negSize.getResultId());
        assertTrue(negSize.getMessage().contains("-3"));

        QrcodeLogEvent closedSync = bridge.logs.get(2);
        assertEquals(LogLevel.WARN, closedSync.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, closedSync.getErrorCode());
        assertEquals("detectQRCodeSync(path)", closedSync.getOperation());
        assertEquals(0L, closedSync.getDetectorId());
        assertEquals(0L, closedSync.getResultId());

        QrcodeLogEvent closedCopy = bridge.logs.get(3);
        assertEquals(LogLevel.WARN, closedCopy.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, closedCopy.getErrorCode());
        assertEquals("detectQRCode", closedCopy.getOperation());
        assertEquals(0L, closedCopy.getDetectorId());
        assertEquals(0L, closedCopy.getResultId());
    }

    @Test
    public void detectorOptionsDefaultsAndGetters() {
        QrcodeDetectorOptions empty = new QrcodeDetectorOptions();
        assertNull(empty.getLogger());
        assertFalse(empty.isPropagateToRuntime());

        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.allowLoggerCalls = true;
        try (QrcodeLogger logger = new QrcodeLogger(LogLevel.WARN, bridge, NOOP_MAIN_DISPATCHER)) {
            QrcodeDetectorOptions loggerOnly = new QrcodeDetectorOptions(logger);
            assertSame(logger, loggerOnly.getLogger());
            assertFalse(loggerOnly.isPropagateToRuntime());

            QrcodeDetectorOptions propagated = new QrcodeDetectorOptions(logger, true);
            assertSame(logger, propagated.getLogger());
            assertTrue(propagated.isPropagateToRuntime());
        }

        try (QrcodeDetector defaultDet = new QrcodeDetector(bridge, Runnable::run, null)) {
            assertEquals(QrcodeResults.QrcodeErrorCode.OK,
                    defaultDet.detectQRCodeSync(new byte[]{1, 2}).errorCode);
        }
    }

    @Test
    public void detectorOptionsRouteManagedLogsForIsolationPropagationAndSharing() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.allowLoggerCalls = true;
        List<QrcodeLogEvent> customEvents = new ArrayList<>();

        try (QrcodeLogger logger = new QrcodeLogger(LogLevel.WARN, bridge, NOOP_MAIN_DISPATCHER)) {
            logger.add(customEvents::add);

            QrcodeDetector isolated = new QrcodeDetector(bridge, Runnable::run, new QrcodeDetectorOptions(logger, false));
            assertEquals(1, bridge.createWithOptionsCallCount.get());
            assertEquals(901L, bridge.lastOptionsLoggerHandle);
            assertEquals(0, bridge.lastOptionsLogFlags);

            QrcodeDetector shared = new QrcodeDetector(bridge, Runnable::run, new QrcodeDetectorOptions(logger, true));
            assertEquals(2, bridge.createWithOptionsCallCount.get());
            assertEquals(901L, bridge.lastOptionsLoggerHandle);
            assertEquals(1, bridge.lastOptionsLogFlags);

            // Managed parseResult & decode exceptions obey route isolation.
            bridge.resultSize = -2;
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL,
                    isolated.detectQRCodeSync(new byte[]{1}).errorCode);
            assertTrue(bridge.logs.isEmpty());
            assertEquals(1, customEvents.size());
            assertEquals("QrcodeResults.parseResult", customEvents.get(0).getOperation());

            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL,
                    shared.detectQRCodeSync(new byte[]{1}).errorCode);
            assertEquals(2, customEvents.size());
            assertEquals(1, bridge.logs.size());
            assertEquals("QrcodeResults.parseResult", bridge.logs.get(0).getOperation());
            bridge.resultSize = 0;

            // Closing logger does not fall isolated detector back to runtime, while propagated detector still logs to runtime.
            logger.close();
            bridge.logs.clear();
            customEvents.clear();

            assertEquals(QrcodeResults.QrcodeErrorCode.OK, isolated.detectQRCodeSync(new byte[]{1}).errorCode);
            isolated.close();
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                    isolated.detectQRCodeSync("/tmp/closed.png").errorCode);
            assertTrue(bridge.logs.isEmpty());
            assertTrue(customEvents.isEmpty());

            shared.close();
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                    shared.detectQRCodeSync("/tmp/closed2.png").errorCode);
            assertEquals(1, bridge.logs.size());
            assertEquals("detectQRCodeSync(path)", bridge.logs.get(0).getOperation());
            assertTrue(customEvents.isEmpty());
        }
    }

    @Test
    public void closedLoggerRejectsNewDetectorWithoutNativeCallAndRespectsLogRoute() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.allowLoggerCalls = true;
        QrcodeLogger logger = new QrcodeLogger(LogLevel.WARN, bridge, NOOP_MAIN_DISPATCHER);
        logger.close();

        try {
            new QrcodeDetector(bridge, Runnable::run, new QrcodeDetectorOptions(logger, false));
            fail("Expected QrcodeInitializationException");
        } catch (QrcodeInitializationException expected) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.getErrorCode());
        }
        assertEquals(0, bridge.createCallCount.get());
        assertEquals(0, bridge.createWithOptionsCallCount.get());
        assertTrue(bridge.logs.isEmpty());

        try {
            new QrcodeDetector(bridge, Runnable::run, new QrcodeDetectorOptions(logger, true));
            fail("Expected QrcodeInitializationException");
        } catch (QrcodeInitializationException expected) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.getErrorCode());
        }
        assertEquals(0, bridge.createCallCount.get());
        assertEquals(0, bridge.createWithOptionsCallCount.get());
        assertEquals(1, bridge.logs.size());
        assertEquals(LogLevel.ERROR, bridge.logs.get(0).getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, bridge.logs.get(0).getErrorCode());
        assertEquals("QrcodeDetector.init", bridge.logs.get(0).getOperation());
    }

    @Test
    public void qrcodeRegionValidatesBoundsAndValueSemantics() {
        QrcodeRegion full = new QrcodeRegion(0, 0, 10, 10);
        assertEquals(0, full.x);
        assertEquals(0, full.y);
        assertEquals(10, full.width);
        assertEquals(10, full.height);
        assertEquals(0, full.getX());
        assertEquals(0, full.getY());
        assertEquals(10, full.getWidth());
        assertEquals(10, full.getHeight());
        assertTrue(full.fits(10, 10));
        assertTrue(new QrcodeRegion(2, 3, 8, 7).fits(10, 10));
        assertFalse(new QrcodeRegion(-1, 0, 1, 1).fits(10, 10));
        assertFalse(new QrcodeRegion(0, -1, 1, 1).fits(10, 10));
        assertFalse(new QrcodeRegion(0, 0, 0, 1).fits(10, 10));
        assertFalse(new QrcodeRegion(0, 0, 1, 0).fits(10, 10));
        assertFalse(new QrcodeRegion(1, 0, 10, 1).fits(10, 10));
        assertFalse(new QrcodeRegion(0, 1, 1, 10).fits(10, 10));
        assertFalse(new QrcodeRegion(10, 0, 1, 1).fits(10, 10));
        assertFalse(new QrcodeRegion(0, 10, 1, 1).fits(10, 10));
        assertFalse(full.fits(0, 10));
        assertFalse(full.fits(10, 0));
        assertFalse(full.fits(-1, 10));
        assertFalse(full.fits(10, -1));

        QrcodeRegion equal = new QrcodeRegion(2, 3, 8, 7);
        assertEquals(new QrcodeRegion(2, 3, 8, 7), equal);
        assertEquals(new QrcodeRegion(2, 3, 8, 7).hashCode(), equal.hashCode());
        assertNotEquals(equal, new QrcodeRegion(2, 3, 8, 6));
        assertFalse(equal.equals(null));
        assertTrue(equal.toString().contains("x=2"));
    }

    @Test
    public void syncByteArrayRoiValidatesLayoutAndRegionBeforeNativeCall() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.resultSize = 1;
        bridge.resultText = "ROI";
        bridge.resultPoints = new float[][]{{3f, 4f}};
        QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run);
        byte[] pixels = new byte[8 * 4];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i + 1);
        }
        QrcodeRegion region = new QrcodeRegion(1, 1, 2, 1);
        try {
            QrcodeResults results = detector.detectQRCodeSync(pixels, PixelFormat.GRAY, 4, 2, 8, region);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, results.errorCode);
            assertArrayEquals(pixels, bridge.capturedPixels);
            assertEquals(PixelFormat.GRAY.nativeValue(), bridge.pixelFormat);
            assertEquals(4, bridge.pixelWidth);
            assertEquals(2, bridge.pixelHeight);
            assertEquals(8, bridge.pixelStride);
            assertEquals(1, bridge.lastRoiX);
            assertEquals(1, bridge.lastRoiY);
            assertEquals(2, bridge.lastRoiWidth);
            assertEquals(1, bridge.lastRoiHeight);
            assertEquals(1, bridge.decodeCallCount.get());
            assertEquals(1, results.qrcodeResults.length);
            assertEquals(3f, results.qrcodeResults[0].resultPoints[0].x, 0f);
            assertEquals(4f, results.qrcodeResults[0].resultPoints[0].y, 0f);

            FakeNativeBridge delegateBridge = new FakeNativeBridge();
            QrcodeDetector delegateDetector = new QrcodeDetector(delegateBridge, Runnable::run);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK,
                    delegateDetector.detectQRCodeSync(pixels, PixelFormat.GRAY, 4, 2, 8, (QrcodeRegion) null).errorCode);
            assertEquals(1, delegateBridge.decodeCallCount.get());
            assertEquals(0, delegateBridge.lastRoiWidth);
            delegateDetector.close();

            int callsBefore = bridge.decodeCallCount.get();
            int logsBefore = bridge.logs.size();
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(pixels, PixelFormat.GRAY, 4, 2, 8, new QrcodeRegion(4, 1, 1, 1)).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(pixels, PixelFormat.GRAY, 4, 2, 8, new QrcodeRegion(-1, 0, 1, 1)).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(new byte[5], PixelFormat.GRAY, 4, 2, 8, region).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(pixels, PixelFormat.GRAY, 4, 2, 3, region).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync((byte[]) null, PixelFormat.GRAY, 4, 2, 8, region).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(pixels, null, 4, 2, 8, region).errorCode);
            assertEquals(callsBefore, bridge.decodeCallCount.get());
            assertTrue(bridge.logs.size() > logsBefore);
            boolean warnFound = false;
            for (int i = logsBefore; i < bridge.logs.size(); i++) {
                QrcodeLogEvent event = bridge.logs.get(i);
                if (event.getLevel() == LogLevel.WARN
                        && event.getErrorCode() == QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT) {
                    warnFound = true;
                    break;
                }
            }
            assertTrue(warnFound);
        } finally {
            detector.close();
        }
        int callsAfterClose = bridge.decodeCallCount.get();
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync(pixels, PixelFormat.GRAY, 4, 2, 8, new QrcodeRegion(-1, 0, 1, 1)).errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                detector.detectQRCodeSync(pixels, PixelFormat.GRAY, 4, 2, 8, region).errorCode);
        assertEquals(callsAfterClose, bridge.decodeCallCount.get());
    }

    @Test
    public void syncDirectByteBufferRoiValidatesAndPreservesView() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run);
        ByteBuffer buffer = ByteBuffer.allocateDirect(16);
        for (int i = 0; i < 16; i++) {
            buffer.put(i, (byte) (i + 1));
        }
        buffer.position(4);
        buffer.limit(10);
        QrcodeRegion region = new QrcodeRegion(1, 0, 1, 1);
        try {
            QrcodeResults results = detector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2, 3, region);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, results.errorCode);
            assertSame(buffer, bridge.capturedByteBuffer);
            assertEquals(4, bridge.bufferOffset);
            assertEquals(6, bridge.bufferLength);
            assertEquals(3, bridge.bufferStride);
            assertArrayEquals(new byte[]{5, 6, 7, 8, 9, 10}, bridge.capturedBufferPixels);
            assertEquals(1, bridge.lastRoiX);
            assertEquals(0, bridge.lastRoiY);
            assertEquals(1, bridge.lastRoiWidth);
            assertEquals(1, bridge.lastRoiHeight);
            assertEquals(1, bridge.decodeCallCount.get());
            assertEquals(4, buffer.position());
            assertEquals(10, buffer.limit());

            FakeNativeBridge delegateBridge = new FakeNativeBridge();
            QrcodeDetector delegateDetector = new QrcodeDetector(delegateBridge, Runnable::run);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK,
                    delegateDetector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2, 3, (QrcodeRegion) null).errorCode);
            assertEquals(4, delegateBridge.bufferOffset);
            assertEquals(6, delegateBridge.bufferLength);
            assertEquals(1, delegateBridge.decodeCallCount.get());
            assertEquals(0, delegateBridge.lastRoiWidth);
            delegateDetector.close();

            int callsBefore = bridge.decodeCallCount.get();
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2, 3, new QrcodeRegion(2, 0, 1, 1)).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2, 3, new QrcodeRegion(0, 0, 3, 1)).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(ByteBuffer.allocate(16), PixelFormat.GRAY, 2, 2, 0, region).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2, 1, region).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync((ByteBuffer) null, PixelFormat.GRAY, 2, 2, 0, region).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(buffer, null, 2, 2, 0, region).errorCode);
            assertEquals(callsBefore, bridge.decodeCallCount.get());
            assertEquals(4, buffer.position());
            assertEquals(10, buffer.limit());
        } finally {
            detector.close();
        }
        int callsAfterClose = bridge.decodeCallCount.get();
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2, 3, new QrcodeRegion(2, 0, 1, 1)).errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                detector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2, 3, region).errorCode);
        assertEquals(callsAfterClose, bridge.decodeCallCount.get());
    }

    @Test
    public void syncBitmapRoiRoutesAllModesAndTranslatesIntArgbPoints() {
        // NATIVE_BITMAP route
        FakeNativeBridge nativeBridge = new FakeNativeBridge();
        nativeBridge.nativeBitmapSupported = true;
        QrcodeDetector nativeDetector = new QrcodeDetector(nativeBridge, Runnable::run);
        QrcodeRegion region = new QrcodeRegion(2, 1, 3, 4);
        FakeBitmapAccess nativeAccess = new FakeBitmapAccess(8, 6, 8 * 6 * 4, 8 * 4, null, null);
        QrcodeResults nativeResults = nativeDetector.decodeBitmapRouted(
                8, 6, Bitmap.Config.ARGB_8888, region, null, nativeAccess);
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, nativeResults.errorCode);
        assertEquals(1, nativeBridge.bitmapDecodeCalls.get());
        assertEquals(1, nativeBridge.decodeCallCount.get());
        assertEquals(2, nativeBridge.lastRoiX);
        assertEquals(1, nativeBridge.lastRoiY);
        assertEquals(3, nativeBridge.lastRoiWidth);
        assertEquals(4, nativeBridge.lastRoiHeight);
        assertEquals(0, nativeAccess.copyCalls);
        assertEquals(0, nativeAccess.getPixelsCalls);

        // PIXEL_COPY route (ARGB_8888 -> RGBA and ALPHA_8 -> GRAY)
        int width = 6;
        int height = 4;
        int rowBytes = 32;
        int byteCount = rowBytes * height;
        byte[] fullRows = new byte[byteCount];
        for (int i = 0; i < fullRows.length; i++) {
            fullRows[i] = (byte) (i + 1);
        }
        FakeNativeBridge copyBridge = new FakeNativeBridge();
        copyBridge.nativeBitmapSupported = false;
        QrcodeDetector copyDetector = new QrcodeDetector(copyBridge, Runnable::run);
        FakeBitmapAccess copyAccess = new FakeBitmapAccess(width, height, byteCount, rowBytes, fullRows, null);
        QrcodeRegion copyRegion = new QrcodeRegion(1, 1, 3, 2);
        QrcodeResults copyResults = copyDetector.decodeBitmapRouted(width, height,
                Bitmap.Config.ARGB_8888, copyRegion, null, copyAccess);
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, copyResults.errorCode);
        assertEquals(1, copyAccess.copyCalls);
        assertEquals(0, copyAccess.getPixelsCalls);
        assertArrayEquals(fullRows, copyBridge.capturedPixels);
        assertEquals(PixelFormat.RGBA.nativeValue(), copyBridge.pixelFormat);
        assertEquals(width, copyBridge.pixelWidth);
        assertEquals(height, copyBridge.pixelHeight);
        assertEquals(rowBytes, copyBridge.pixelStride);
        assertEquals(1, copyBridge.lastRoiX);
        assertEquals(1, copyBridge.lastRoiY);
        assertEquals(3, copyBridge.lastRoiWidth);
        assertEquals(2, copyBridge.lastRoiHeight);
        assertEquals(1, copyBridge.decodeCallCount.get());

        int grayByteCount = 6 * 4;
        byte[] grayRows = new byte[grayByteCount];
        FakeNativeBridge alphaBridge = new FakeNativeBridge();
        alphaBridge.nativeBitmapSupported = false;
        QrcodeDetector alphaDetector = new QrcodeDetector(alphaBridge, Runnable::run);
        FakeBitmapAccess alphaAccess = new FakeBitmapAccess(6, 4, grayByteCount, 6, grayRows, null);
        QrcodeResults alphaResults = alphaDetector.decodeBitmapRouted(6, 4, Bitmap.Config.ALPHA_8,
                new QrcodeRegion(0, 0, 2, 2), null, alphaAccess);
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, alphaResults.errorCode);
        assertEquals(1, alphaAccess.copyCalls);
        assertEquals(0, alphaAccess.getPixelsCalls);
        assertEquals(PixelFormat.GRAY.nativeValue(), alphaBridge.pixelFormat);
        assertEquals(6, alphaBridge.pixelStride);
        assertEquals(0, alphaBridge.lastRoiX);
        assertEquals(2, alphaBridge.lastRoiWidth);

        // INT_ARGB route: only ROI pixels copied, non-ROI BGRA decode, origin translated once.
        FakeNativeBridge argbBridge = new FakeNativeBridge();
        argbBridge.resultSize = 1;
        argbBridge.resultText = "ROI-INT";
        argbBridge.resultPoints = new float[][]{{10f, 20f}, {11f, 21f}, {12f, 22f}, {13f, 23f}};
        QrcodeDetector argbDetector = new QrcodeDetector(argbBridge, Runnable::run);
        int imageWidth = 8;
        int imageHeight = 6;
        int[] fullArgb = new int[imageWidth * imageHeight];
        for (int i = 0; i < fullArgb.length; i++) {
            fullArgb[i] = 1000 + i;
        }
        FakeBitmapAccess argbAccess = new FakeBitmapAccess(imageWidth, imageHeight,
                imageWidth * imageHeight * 4, imageWidth * 4, null, fullArgb);
        QrcodeRegion argbRegion = new QrcodeRegion(2, 1, 3, 2);
        QrcodeResults argbResults = argbDetector.decodeBitmapRouted(imageWidth, imageHeight,
                Bitmap.Config.RGB_565, argbRegion, null, argbAccess);
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, argbResults.errorCode);
        assertEquals(0, argbAccess.copyCalls);
        assertEquals(1, argbAccess.getPixelsCalls);
        assertEquals(0, argbAccess.lastGetOffset);
        assertEquals(3, argbAccess.lastGetStride);
        assertEquals(2, argbAccess.lastGetX);
        assertEquals(1, argbAccess.lastGetY);
        assertEquals(3, argbAccess.lastGetWidth);
        assertEquals(2, argbAccess.lastGetHeight);
        assertEquals(0, argbBridge.bitmapDecodeCalls.get());
        assertEquals(1, argbBridge.decodeCallCount.get());
        assertEquals(PixelFormat.BGRA.nativeValue(), argbBridge.pixelFormat);
        assertEquals(3, argbBridge.pixelWidth);
        assertEquals(2, argbBridge.pixelHeight);
        assertEquals(0, argbBridge.pixelStride);
        int[] expectedRoi = {
                fullArgb[1 * imageWidth + 2], fullArgb[1 * imageWidth + 3], fullArgb[1 * imageWidth + 4],
                fullArgb[2 * imageWidth + 2], fullArgb[2 * imageWidth + 3], fullArgb[2 * imageWidth + 4]
        };
        assertArrayEquals(expectedRoi, argbBridge.capturedIntPixels);
        assertEquals(1, argbResults.qrcodeResults.length);
        assertEquals(4, argbResults.qrcodeResults[0].resultPoints.length);
        assertEquals(12f, argbResults.qrcodeResults[0].resultPoints[0].x, 0f);
        assertEquals(21f, argbResults.qrcodeResults[0].resultPoints[0].y, 0f);
        assertEquals(13f, argbResults.qrcodeResults[0].resultPoints[1].x, 0f);
        assertEquals(22f, argbResults.qrcodeResults[0].resultPoints[1].y, 0f);
        assertEquals(14f, argbResults.qrcodeResults[0].resultPoints[2].x, 0f);
        assertEquals(23f, argbResults.qrcodeResults[0].resultPoints[2].y, 0f);
        assertEquals(15f, argbResults.qrcodeResults[0].resultPoints[3].x, 0f);
        assertEquals(24f, argbResults.qrcodeResults[0].resultPoints[3].y, 0f);

        // Invalid region rejected before any native call or pixel copy; closed handle ordering.
        FakeNativeBridge invalidBridge = new FakeNativeBridge();
        QrcodeDetector invalidDetector = new QrcodeDetector(invalidBridge, Runnable::run);
        FakeBitmapAccess invalidAccess = new FakeBitmapAccess(8, 6, 8 * 6 * 4, 32, null, null);
        QrcodeResults invalidResults = invalidDetector.decodeBitmapRouted(8, 6, Bitmap.Config.ARGB_8888,
                new QrcodeRegion(7, 0, 2, 1), null, invalidAccess);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, invalidResults.errorCode);
        assertEquals(0, invalidAccess.copyCalls);
        assertEquals(0, invalidAccess.getPixelsCalls);
        assertEquals(0, invalidBridge.decodeCallCount.get());
        assertEquals(0, invalidBridge.bitmapDecodeCalls.get());
        boolean warnFound = false;
        for (QrcodeLogEvent event : invalidBridge.logs) {
            if (event.getLevel() == LogLevel.WARN
                    && event.getErrorCode() == QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT
                    && event.getMessage().contains("invalid ROI")) {
                warnFound = true;
                break;
            }
        }
        assertTrue(warnFound);
        invalidDetector.close();
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                invalidDetector.decodeBitmapRouted(8, 6, Bitmap.Config.ARGB_8888,
                        new QrcodeRegion(7, 0, 2, 1), null, invalidAccess).errorCode);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                invalidDetector.decodeBitmapRouted(8, 6, Bitmap.Config.ARGB_8888,
                        new QrcodeRegion(0, 0, 2, 1), null, invalidAccess).errorCode);
        assertEquals(0, invalidAccess.copyCalls);
        assertEquals(0, invalidAccess.getPixelsCalls);
        assertEquals(0, invalidBridge.decodeCallCount.get());

        nativeDetector.close();
        copyDetector.close();
        alphaDetector.close();
        argbDetector.close();
    }

    @Test
    public void roiSnapshotHelpersCopyOnlyRoiRowsAndValidateBounds() {
        int width = 4;
        int height = 3;
        int stride = 16;
        byte[] pixels = new byte[48];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i + 1);
        }
        QrcodeRegion region = new QrcodeRegion(1, 1, 2, 2);
        byte[] expected = new byte[12];
        System.arraycopy(pixels, 1 * stride + 1 * 3, expected, 0, 6);
        System.arraycopy(pixels, 2 * stride + 1 * 3, expected, 6, 6);
        byte[] roi = QrcodeDetector.snapshotPixelArray(pixels, PixelFormat.RGB, width, height, stride, region);
        assertArrayEquals(expected, roi);
        assertEquals(region.width * region.height * 3, roi.length);
        assertTrue(roi.length < width * height * 3);
        assertArrayEquals(QrcodeDetector.snapshotPixelArray(pixels, PixelFormat.RGB, width, height, stride),
                QrcodeDetector.snapshotPixelArray(pixels, PixelFormat.RGB, width, height, stride, null));
        assertNull(QrcodeDetector.snapshotPixelArray(pixels, PixelFormat.RGB, width, height, stride,
                new QrcodeRegion(3, 0, 2, 1)));
        assertNull(QrcodeDetector.snapshotPixelArray(new byte[10], PixelFormat.RGB, width, height, stride, region));

        byte[] pattern = new byte[64];
        for (int i = 0; i < pattern.length; i++) {
            pattern[i] = (byte) (i + 1);
        }
        ByteBuffer buffer = ByteBuffer.allocateDirect(64);
        for (int i = 0; i < pattern.length; i++) {
            buffer.put(i, pattern[i]);
        }
        buffer.position(4);
        buffer.limit(48);
        byte[] expectedDirect = new byte[12];
        System.arraycopy(pattern, 4 + 1 * stride + 1 * 3, expectedDirect, 0, 6);
        System.arraycopy(pattern, 4 + 2 * stride + 1 * 3, expectedDirect, 6, 6);
        byte[] directRoi = QrcodeDetector.snapshotDirectPixelBuffer(buffer, PixelFormat.RGB, width, height,
                stride, region);
        assertArrayEquals(expectedDirect, directRoi);
        assertEquals(4, buffer.position());
        assertEquals(48, buffer.limit());
        assertArrayEquals(QrcodeDetector.snapshotDirectPixelBuffer(buffer, PixelFormat.RGB, width, height, stride),
                QrcodeDetector.snapshotDirectPixelBuffer(buffer, PixelFormat.RGB, width, height, stride, null));
        assertNull(QrcodeDetector.snapshotDirectPixelBuffer(ByteBuffer.allocate(64), PixelFormat.RGB, width, height,
                stride, region));
        assertNull(QrcodeDetector.snapshotDirectPixelBuffer(buffer, PixelFormat.RGB, width, height, stride,
                new QrcodeRegion(3, 0, 2, 1)));
        assertEquals(4, buffer.position());
        assertEquals(48, buffer.limit());
    }

    @Test
    public void asyncByteArrayRoiCopySnapshotsOnlyRoiAndIsolatesMutation() throws Exception {
        int width = 4;
        int height = 3;
        int stride = 16;
        QrcodeRegion region = new QrcodeRegion(1, 1, 2, 2);
        byte[] pixels = new byte[48];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i + 1);
        }
        byte[] expected = new byte[12];
        System.arraycopy(pixels, 1 * stride + 1 * 3, expected, 0, 6);
        System.arraycopy(pixels, 2 * stride + 1 * 3, expected, 6, 6);

        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.resultSize = 1;
        bridge.resultText = "ROI-COPY";
        bridge.resultPoints = new float[][]{{10f, 20f}};
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(bridge, blocked.executor)) {
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(pixels, PixelFormat.RGB, width, height, stride, region,
                    InputOwnership.COPY, capture);
            Arrays.fill(pixels, (byte) 0x55);

            QrcodeResults results = capture.awaitResult(blocked);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, results.errorCode);
            assertArrayEquals(expected, bridge.capturedPixels);
            assertEquals(12, bridge.capturedPixels.length);
            assertTrue(bridge.capturedPixels.length < width * height * 3);
            assertEquals(PixelFormat.RGB.nativeValue(), bridge.pixelFormat);
            assertEquals(2, bridge.pixelWidth);
            assertEquals(2, bridge.pixelHeight);
            assertEquals(0, bridge.pixelStride);
            assertEquals(0, bridge.lastRoiWidth);
            assertEquals(1, bridge.decodeCallCount.get());
            assertEquals(1, results.qrcodeResults.length);
            assertEquals(11f, results.qrcodeResults[0].resultPoints[0].x, 0f);
            assertEquals(21f, results.qrcodeResults[0].resultPoints[0].y, 0f);
        }
    }

    @Test
    public void asyncByteArrayRoiBorrowAndCopyProduceSameCoordinates() {
        int width = 4;
        int height = 3;
        int stride = 16;
        QrcodeRegion region = new QrcodeRegion(1, 1, 2, 2);
        byte[] pixels = new byte[48];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = (byte) (i + 1);
        }
        byte[] expected = new byte[12];
        System.arraycopy(pixels, 1 * stride + 1 * 3, expected, 0, 6);
        System.arraycopy(pixels, 2 * stride + 1 * 3, expected, 6, 6);

        FakeNativeBridge borrowBridge = new FakeNativeBridge();
        borrowBridge.resultSize = 1;
        borrowBridge.resultText = "BORROW";
        borrowBridge.resultPoints = new float[][]{{11f, 21f}};
        AtomicReference<QrcodeResults> borrowResult = new AtomicReference<>();
        try (QrcodeDetector detector = new QrcodeDetector(borrowBridge, Runnable::run)) {
            detector.detectQRCode(pixels, PixelFormat.RGB, width, height, stride, region, borrowResult::set);
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, borrowResult.get().errorCode);
        assertEquals(1, borrowBridge.decodeCallCount.get());
        assertEquals(1, borrowBridge.lastRoiX);
        assertEquals(1, borrowBridge.lastRoiY);
        assertEquals(2, borrowBridge.lastRoiWidth);
        assertEquals(2, borrowBridge.lastRoiHeight);
        assertEquals(width, borrowBridge.pixelWidth);
        assertEquals(height, borrowBridge.pixelHeight);
        assertEquals(stride, borrowBridge.pixelStride);
        assertArrayEquals(pixels, borrowBridge.capturedPixels);
        assertEquals(1, borrowResult.get().qrcodeResults.length);
        assertEquals(11f, borrowResult.get().qrcodeResults[0].resultPoints[0].x, 0f);
        assertEquals(21f, borrowResult.get().qrcodeResults[0].resultPoints[0].y, 0f);

        FakeNativeBridge copyBridge = new FakeNativeBridge();
        copyBridge.resultSize = 1;
        copyBridge.resultText = "COPY";
        copyBridge.resultPoints = new float[][]{{10f, 20f}};
        AtomicReference<QrcodeResults> copyResult = new AtomicReference<>();
        try (QrcodeDetector detector = new QrcodeDetector(copyBridge, Runnable::run)) {
            detector.detectQRCode(pixels, PixelFormat.RGB, width, height, stride, region,
                    InputOwnership.COPY, copyResult::set);
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, copyResult.get().errorCode);
        assertEquals(1, copyBridge.decodeCallCount.get());
        assertEquals(PixelFormat.RGB.nativeValue(), copyBridge.pixelFormat);
        assertEquals(2, copyBridge.pixelWidth);
        assertEquals(2, copyBridge.pixelHeight);
        assertEquals(0, copyBridge.pixelStride);
        assertArrayEquals(expected, copyBridge.capturedPixels);
        assertEquals(1, copyResult.get().qrcodeResults.length);
        assertEquals(borrowResult.get().qrcodeResults[0].resultPoints[0].x,
                copyResult.get().qrcodeResults[0].resultPoints[0].x, 0f);
        assertEquals(borrowResult.get().qrcodeResults[0].resultPoints[0].y,
                copyResult.get().qrcodeResults[0].resultPoints[0].y, 0f);

        FakeNativeBridge delegateBridge = new FakeNativeBridge();
        AtomicReference<QrcodeResults> delegateResult = new AtomicReference<>();
        try (QrcodeDetector detector = new QrcodeDetector(delegateBridge, Runnable::run)) {
            detector.detectQRCode(pixels, PixelFormat.RGB, width, height, stride,
                    (QrcodeRegion) null, delegateResult::set);
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, delegateResult.get().errorCode);
        assertEquals(1, delegateBridge.decodeCallCount.get());
        assertEquals(0, delegateBridge.lastRoiWidth);
        assertArrayEquals(pixels, delegateBridge.capturedPixels);
    }

    @Test
    public void asyncDirectByteBufferRoiCopyAndBorrowPreserveView() throws Exception {
        int width = 4;
        int height = 3;
        int stride = 16;
        QrcodeRegion region = new QrcodeRegion(1, 1, 2, 2);
        byte[] pattern = new byte[64];
        for (int i = 0; i < pattern.length; i++) {
            pattern[i] = (byte) (i + 1);
        }
        byte[] expectedRoi = new byte[12];
        System.arraycopy(pattern, 4 + 1 * stride + 1 * 3, expectedRoi, 0, 6);
        System.arraycopy(pattern, 4 + 2 * stride + 1 * 3, expectedRoi, 6, 6);

        ByteBuffer copyBuffer = ByteBuffer.allocateDirect(64);
        for (int i = 0; i < pattern.length; i++) {
            copyBuffer.put(i, pattern[i]);
        }
        copyBuffer.position(4);
        copyBuffer.limit(48);
        FakeNativeBridge copyBridge = new FakeNativeBridge();
        copyBridge.resultSize = 1;
        copyBridge.resultText = "BUFFER-COPY";
        copyBridge.resultPoints = new float[][]{{10f, 20f}};
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(copyBridge, blocked.executor)) {
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(copyBuffer, PixelFormat.RGB, width, height, stride, region,
                    InputOwnership.COPY, capture);
            assertEquals(4, copyBuffer.position());
            assertEquals(48, copyBuffer.limit());
            copyBuffer.clear();
            for (int i = 0; i < copyBuffer.capacity(); i++) {
                copyBuffer.put(i, (byte) 0x55);
            }
            copyBuffer.position(0);
            copyBuffer.limit(0);

            QrcodeResults results = capture.awaitResult(blocked);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, results.errorCode);
            assertArrayEquals(expectedRoi, copyBridge.capturedPixels);
            assertNull(copyBridge.capturedByteBuffer);
            assertEquals(12, copyBridge.capturedPixels.length);
            assertEquals(PixelFormat.RGB.nativeValue(), copyBridge.pixelFormat);
            assertEquals(2, copyBridge.pixelWidth);
            assertEquals(2, copyBridge.pixelHeight);
            assertEquals(0, copyBridge.pixelStride);
            assertEquals(1, copyBridge.decodeCallCount.get());
            assertEquals(11f, results.qrcodeResults[0].resultPoints[0].x, 0f);
            assertEquals(21f, results.qrcodeResults[0].resultPoints[0].y, 0f);
        }

        ByteBuffer borrowBuffer = ByteBuffer.allocateDirect(64);
        for (int i = 0; i < pattern.length; i++) {
            borrowBuffer.put(i, pattern[i]);
        }
        borrowBuffer.position(4);
        borrowBuffer.limit(48);
        FakeNativeBridge borrowBridge = new FakeNativeBridge();
        borrowBridge.resultSize = 1;
        borrowBridge.resultText = "BUFFER-BORROW";
        borrowBridge.resultPoints = new float[][]{{11f, 21f}};
        try (BlockedExecutor blocked = new BlockedExecutor();
             QrcodeDetector detector = new QrcodeDetector(borrowBridge, blocked.executor)) {
            CallbackCapture capture = new CallbackCapture();
            detector.detectQRCode(borrowBuffer, PixelFormat.RGB, width, height, stride, region,
                    InputOwnership.BORROW, capture);
            assertEquals(4, borrowBuffer.position());
            assertEquals(48, borrowBuffer.limit());
            borrowBuffer.position(0);
            borrowBuffer.limit(0);

            QrcodeResults results = capture.awaitResult(blocked);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, results.errorCode);
            assertEquals(4, borrowBridge.bufferOffset);
            assertEquals(44, borrowBridge.bufferLength);
            assertEquals(stride, borrowBridge.bufferStride);
            assertEquals(1, borrowBridge.lastRoiX);
            assertEquals(1, borrowBridge.lastRoiY);
            assertEquals(2, borrowBridge.lastRoiWidth);
            assertEquals(2, borrowBridge.lastRoiHeight);
            assertNotNull(borrowBridge.capturedByteBuffer);
            byte[] expectedRemaining = new byte[44];
            System.arraycopy(pattern, 4, expectedRemaining, 0, 44);
            assertArrayEquals(expectedRemaining, borrowBridge.capturedBufferPixels);
            assertEquals(1, borrowBridge.decodeCallCount.get());
            assertEquals(1, results.qrcodeResults.length);
            assertEquals(11f, results.qrcodeResults[0].resultPoints[0].x, 0f);
            assertEquals(21f, results.qrcodeResults[0].resultPoints[0].y, 0f);
        }
    }

    @Test
    public void asyncRoiRejectsInvalidRegionAndClosedDetectorBeforeSnapshotCopy() {
        int width = 4;
        int height = 3;
        int stride = 16;
        QrcodeRegion invalidRegion = new QrcodeRegion(3, 0, 2, 1);
        QrcodeRegion validRegion = new QrcodeRegion(1, 1, 2, 2);
        byte[] pixels = new byte[48];

        FakeNativeBridge byteBridge = new FakeNativeBridge();
        AtomicReference<QrcodeResults> result = new AtomicReference<>();
        QrcodeDetector byteDetector = new QrcodeDetector(byteBridge, Runnable::run);
        byteDetector.detectQRCode(pixels, PixelFormat.RGB, width, height, stride, invalidRegion,
                InputOwnership.COPY, result::set);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, result.get().errorCode);
        assertEquals(0, byteBridge.decodeCallCount.get());
        assertNull(byteBridge.capturedPixels);

        byteDetector.close();
        result.set(null);
        byteDetector.detectQRCode(pixels, PixelFormat.RGB, width, height, stride, validRegion,
                InputOwnership.COPY, result::set);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, result.get().errorCode);
        assertEquals(0, byteBridge.decodeCallCount.get());
        assertNull(byteBridge.capturedPixels);

        result.set(null);
        byteDetector.detectQRCode(pixels, PixelFormat.RGB, width, height, stride, invalidRegion,
                InputOwnership.COPY, result::set);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, result.get().errorCode);

        ByteBuffer buffer = ByteBuffer.allocateDirect(44);
        buffer.position(0);
        buffer.limit(44);
        FakeNativeBridge bufferBridge = new FakeNativeBridge();
        QrcodeDetector bufferDetector = new QrcodeDetector(bufferBridge, Runnable::run);
        result.set(null);
        bufferDetector.detectQRCode(buffer, PixelFormat.RGB, width, height, stride, invalidRegion,
                InputOwnership.COPY, result::set);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, result.get().errorCode);
        assertEquals(0, bufferBridge.decodeCallCount.get());
        assertNull(bufferBridge.capturedByteBuffer);
        assertEquals(0, buffer.position());
        assertEquals(44, buffer.limit());

        bufferDetector.close();
        result.set(null);
        bufferDetector.detectQRCode(buffer, PixelFormat.RGB, width, height, stride, validRegion,
                InputOwnership.COPY, result::set);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, result.get().errorCode);
        assertEquals(0, bufferBridge.decodeCallCount.get());
        assertNull(bufferBridge.capturedByteBuffer);
        assertEquals(0, buffer.position());
        assertEquals(44, buffer.limit());

        result.set(null);
        bufferDetector.detectQRCode(buffer, PixelFormat.RGB, width, height, stride, invalidRegion,
                InputOwnership.COPY, result::set);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, result.get().errorCode);
    }

    @Test
    public void detectPackedSnapshotSyncUsesNonRoiEntryAndTranslatesOriginOnce() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        bridge.resultSize = 1;
        bridge.resultText = "PACKED";
        bridge.resultPoints = new float[][]{{5f, 6f}, {7f, 8f}};
        QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run);
        byte[] snapshot = new byte[]{1, 2, 3, 4};
        try {
            QrcodeResults results = detector.detectPackedSnapshotSync(snapshot, PixelFormat.GRAY, 2, 2, 3, 4);
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, results.errorCode);
            assertArrayEquals(snapshot, bridge.capturedPixels);
            assertEquals(PixelFormat.GRAY.nativeValue(), bridge.pixelFormat);
            assertEquals(2, bridge.pixelWidth);
            assertEquals(2, bridge.pixelHeight);
            assertEquals(0, bridge.pixelStride);
            assertEquals(1, bridge.decodeCallCount.get());
            assertEquals(0, bridge.lastRoiWidth);
            assertEquals(1, results.qrcodeResults.length);
            assertEquals(8f, results.qrcodeResults[0].resultPoints[0].x, 0f);
            assertEquals(10f, results.qrcodeResults[0].resultPoints[0].y, 0f);
            assertEquals(10f, results.qrcodeResults[0].resultPoints[1].x, 0f);
            assertEquals(12f, results.qrcodeResults[0].resultPoints[1].y, 0f);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectPackedSnapshotSync(null, PixelFormat.GRAY, 2, 2, 0, 0).errorCode);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectPackedSnapshotSync(snapshot, null, 2, 2, 0, 0).errorCode);
        } finally {
            detector.close();
        }
    }

    @Test
    public void asyncBitmapRoiSchedulesSyncRoiAndDelegatesNullRegion() {
        FakeNativeBridge bridge = new FakeNativeBridge();
        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            AtomicReference<QrcodeResults> roiResult = new AtomicReference<>();
            detector.detectQRCode((Bitmap) null, new QrcodeRegion(1, 1, 2, 2), roiResult::set);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, roiResult.get().errorCode);
            assertEquals(0, bridge.decodeCallCount.get());

            AtomicReference<QrcodeResults> fullResult = new AtomicReference<>();
            detector.detectQRCode((Bitmap) null, (QrcodeRegion) null, fullResult::set);
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, fullResult.get().errorCode);
            assertEquals(0, bridge.decodeCallCount.get());
            assertEquals(0, bridge.bitmapDecodeCalls.get());
        }
    }

    private static final class FakeBitmapAccess implements QrcodeDetector.BitmapPixelAccess {
        final int width;
        final int height;
        final int byteCount;
        final int rowBytes;
        final byte[] sourceBytes;
        final int[] argb;
        int copyCalls;
        int getPixelsCalls;
        int lastGetOffset;
        int lastGetStride;
        int lastGetX;
        int lastGetY;
        int lastGetWidth;
        int lastGetHeight;

        FakeBitmapAccess(int width, int height, int byteCount, int rowBytes, byte[] sourceBytes, int[] argb) {
            this.width = width;
            this.height = height;
            this.byteCount = byteCount;
            this.rowBytes = rowBytes;
            this.sourceBytes = sourceBytes;
            this.argb = argb;
        }

        @Override
        public int getByteCount(Bitmap image) {
            return byteCount;
        }

        @Override
        public int getRowBytes(Bitmap image) {
            return rowBytes;
        }

        @Override
        public void copyPixelsToBuffer(Bitmap image, byte[] destination) {
            copyCalls++;
            if (sourceBytes == null) {
                throw new IllegalStateException("unexpected copyPixelsToBuffer call");
            }
            if (destination.length != sourceBytes.length) {
                throw new IllegalArgumentException("destination size mismatch");
            }
            System.arraycopy(sourceBytes, 0, destination, 0, sourceBytes.length);
        }

        @Override
        public void getPixels(Bitmap image, int[] pixels, int offset, int stride, int x, int y, int width, int height) {
            getPixelsCalls++;
            lastGetOffset = offset;
            lastGetStride = stride;
            lastGetX = x;
            lastGetY = y;
            lastGetWidth = width;
            lastGetHeight = height;
            if (argb == null) {
                throw new IllegalStateException("unexpected getPixels call");
            }
            for (int row = 0; row < height; row++) {
                for (int col = 0; col < width; col++) {
                    pixels[offset + row * stride + col] = argb[(y + row) * this.width + (x + col)];
                }
            }
        }
    }
}
