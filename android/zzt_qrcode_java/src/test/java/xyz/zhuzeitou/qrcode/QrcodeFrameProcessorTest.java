package xyz.zhuzeitou.qrcode;

import xyz.zhuzeitou.qrcode.QrcodeDetector.InputOwnership;
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat;
import xyz.zhuzeitou.qrcode.QrcodeDetector.QrcodeCallback;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class QrcodeFrameProcessorTest {

    private static final class ManualExecutor implements Executor {
        private final Deque<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        int pending() {
            return tasks.size();
        }

        void runAll() {
            Runnable task;
            while ((task = tasks.poll()) != null) {
                task.run();
            }
        }
    }

    private static final class ReleaseCounter implements Runnable {
        final AtomicInteger count = new AtomicInteger();

        @Override
        public void run() {
            count.incrementAndGet();
        }
    }

    private static final class RecordingCallback implements QrcodeCallback {
        final List<QrcodeResults> results = new CopyOnWriteArrayList<>();

        @Override
        public void onResult(QrcodeResults result) {
            results.add(result);
        }
    }

    private static final class GatedBridge extends QrcodeDetectorTest.FakeNativeBridge {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final AtomicInteger decodes = new AtomicInteger();

        @Override
        public long detectAndDecodePixels(long nativeDetector, ByteBuffer pixels, int format, int width, int height,
                                          int stride, int offset, int length) {
            decodes.incrementAndGet();
            entered.countDown();
            try {
                if (!gate.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to release gated decode");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while gated", e);
            }
            return super.detectAndDecodePixels(
                    nativeDetector, pixels, format, width, height, stride, offset, length);
        }
    }

    private static final class ClockAdvancingBridge extends QrcodeDetectorTest.FakeNativeBridge {
        final AtomicLong clock;
        final long advanceNanos;

        ClockAdvancingBridge(AtomicLong clock, long advanceNanos) {
            this.clock = clock;
            this.advanceNanos = advanceNanos;
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, byte[] pixels, int format, int width, int height,
                                          int stride) {
            clock.addAndGet(advanceNanos);
            return super.detectAndDecodePixels(nativeDetector, pixels, format, width, height, stride);
        }
    }

    private static ByteBuffer directGray(int width, int height) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(width * height);
        for (int i = 0; i < width * height; i++) {
            buffer.put(i, (byte) (i + 1));
        }
        return buffer;
    }

    private static QrcodeFrameProcessor newProcessor(
            QrcodeDetector detector,
            QrcodeFrameProcessorOptions options,
            QrcodeCallback callback,
            Executor worker,
            LongSupplierClock clock
    ) {
        return new QrcodeFrameProcessor(detector, options, callback, worker, clock::get);
    }

    private interface LongSupplierClock {
        long get();
    }

    @Test
    public void dropIfBusyRejectsSecondFrameWithoutReleaseOrDecode() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        ReleaseCounter firstRelease = new ReleaseCounter();
        ReleaseCounter secondRelease = new ReleaseCounter();
        RecordingCallback callback = new RecordingCallback();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(
                    detector, new QrcodeFrameProcessorOptions(), callback, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(4, 4), PixelFormat.GRAY, 4, 4, 0, InputOwnership.BORROW, firstRelease));
                assertEquals(0, firstRelease.count.get());
                assertEquals(0, bridge.decodeCallCount.get());

                assertEquals(QrcodeFrameSubmitResult.DROPPED_BUSY, processor.submit(
                        directGray(4, 4), PixelFormat.GRAY, 4, 4, 0, InputOwnership.BORROW, secondRelease));
                assertEquals(0, secondRelease.count.get());
                assertEquals(0, bridge.decodeCallCount.get());

                worker.runAll();
                assertEquals(1, bridge.decodeCallCount.get());
                assertEquals(1, firstRelease.count.get());
                assertEquals(0, secondRelease.count.get());
                assertEquals(1, callback.results.size());
                assertEquals(QrcodeResults.QrcodeErrorCode.OK, callback.results.get(0).errorCode);

                QrcodeFrameProcessorStats stats = processor.getStats();
                assertEquals(2, stats.getSubmittedFrames());
                assertEquals(1, stats.getAcceptedFrames());
                assertEquals(1, stats.getProcessedFrames());
                assertEquals(1, stats.getDroppedFrames());
                assertEquals(0, stats.getReplacedFrames());
                assertEquals(0, stats.getFailedFrames());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void keepLatestReplacesPendingFramesAndReleasesThemImmediately() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        ReleaseCounter firstRelease = new ReleaseCounter();
        ReleaseCounter secondRelease = new ReleaseCounter();
        ReleaseCounter thirdRelease = new ReleaseCounter();
        RecordingCallback callback = new RecordingCallback();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(detector,
                    new QrcodeFrameProcessorOptions(QrcodeFrameBackpressureStrategy.KEEP_LATEST),
                    callback, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, firstRelease));
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, secondRelease));
                assertEquals(1, firstRelease.count.get());
                assertEquals(0, secondRelease.count.get());

                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, thirdRelease));
                assertEquals(1, secondRelease.count.get());
                assertEquals(0, thirdRelease.count.get());

                worker.runAll();
                assertEquals(1, bridge.decodeCallCount.get());
                assertEquals(1, thirdRelease.count.get());
                assertEquals(1, callback.results.size());

                QrcodeFrameProcessorStats stats = processor.getStats();
                assertEquals(3, stats.getSubmittedFrames());
                assertEquals(3, stats.getAcceptedFrames());
                assertEquals(1, stats.getProcessedFrames());
                assertEquals(0, stats.getDroppedFrames());
                assertEquals(2, stats.getReplacedFrames());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void maxFpsThrottlesByMonotonicClockBeforeBusyCheck() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        ReleaseCounter throttledEarly = new ReleaseCounter();
        ReleaseCounter throttledLate = new ReleaseCounter();
        ReleaseCounter accepted = new ReleaseCounter();
        RecordingCallback callback = new RecordingCallback();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(detector,
                    new QrcodeFrameProcessorOptions(QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, 10.0),
                    callback, worker, clock::get);
            try {
                clock.set(0L);
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, null));

                // Still busy: throttling is checked before the busy gate.
                clock.set(50_000_000L);
                assertEquals(QrcodeFrameSubmitResult.DROPPED_THROTTLED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, throttledEarly));
                assertEquals(0, throttledEarly.count.get());

                worker.runAll();

                clock.set(99_999_999L);
                assertEquals(QrcodeFrameSubmitResult.DROPPED_THROTTLED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, throttledLate));
                assertEquals(0, throttledLate.count.get());

                clock.set(100_000_000L);
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, accepted));
                assertEquals(0, accepted.count.get());

                QrcodeFrameProcessorStats stats = processor.getStats();
                assertEquals(4, stats.getSubmittedFrames());
                assertEquals(2, stats.getAcceptedFrames());
                assertEquals(1, stats.getProcessedFrames());
                assertEquals(2, stats.getDroppedFrames());
                assertEquals(1, bridge.decodeCallCount.get());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void copyOwnershipReleasesImmediatelyAndSnapshotsBeforeMutation() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        ReleaseCounter release = new ReleaseCounter();
        RecordingCallback callback = new RecordingCallback();

        ByteBuffer padded = ByteBuffer.allocateDirect(2 * 4);
        padded.put(new byte[]{1, 2, 9, 9, 3, 4, 9, 9});
        padded.rewind();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(
                    detector, new QrcodeFrameProcessorOptions(), callback, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        padded, PixelFormat.GRAY, 2, 2, 4, InputOwnership.COPY, release));
                assertEquals("COPY must release the camera buffer before submit returns",
                        1, release.count.get());

                for (int i = 0; i < 8; i++) {
                    padded.put(i, (byte) 0);
                }

                worker.runAll();
                assertArrayEquals(new byte[]{1, 2, 3, 4}, bridge.capturedPixels);
                assertEquals(0, bridge.pixelStride);
                assertEquals(1, callback.results.size());
                assertEquals(QrcodeResults.QrcodeErrorCode.OK, callback.results.get(0).errorCode);
                assertEquals(1, processor.getStats().getProcessedFrames());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void borrowOwnershipReleasesAfterDecodeBeforeCallback() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        List<String> order = new CopyOnWriteArrayList<>();
        Runnable release = () -> order.add("release");

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(detector, new QrcodeFrameProcessorOptions(),
                    results -> order.add("callback"), worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, release));
                assertTrue(order.isEmpty());

                worker.runAll();
                assertEquals(Arrays.asList("release", "callback"), order);
                assertArrayEquals(new byte[]{1, 2, 3, 4}, bridge.capturedBufferPixels);
                assertEquals(0, bridge.bufferOffset);
                assertEquals(0, bridge.bufferStride);
                assertEquals(1, processor.getStats().getProcessedFrames());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void callbackExecutorDeliversOutsideWorkerThread() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor callbacks = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        RecordingCallback callback = new RecordingCallback();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(detector,
                    new QrcodeFrameProcessorOptions(
                            QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, 0.0, callbacks),
                    callback, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, null));
                worker.runAll();
                assertEquals(1, processor.getStats().getProcessedFrames());
                assertEquals(0, callback.results.size());
                assertEquals(1, callbacks.pending());

                callbacks.runAll();
                assertEquals(1, callback.results.size());
                assertEquals(QrcodeResults.QrcodeErrorCode.OK, callback.results.get(0).errorCode);
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void callbackExceptionsDoNotKillTheDrainLoop() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        AtomicInteger callbackCalls = new AtomicInteger();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(detector, new QrcodeFrameProcessorOptions(),
                    results -> {
                        callbackCalls.incrementAndGet();
                        throw new IllegalStateException("user callback exploded");
                    }, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, null));
                worker.runAll();
                assertEquals(1, callbackCalls.get());
                assertFalse(processor.isClosed());

                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, null));
                worker.runAll();
                assertEquals(2, callbackCalls.get());
                assertEquals(2, processor.getStats().getProcessedFrames());
                assertEquals(2, bridge.decodeCallCount.get());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void closeSuppressesCallbackAlreadyPostedToExecutor() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        ManualExecutor callbacks = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        RecordingCallback callback = new RecordingCallback();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(detector,
                    new QrcodeFrameProcessorOptions(
                            QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, 0.0, callbacks),
                    callback, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, null));
                worker.runAll();
                assertEquals(1, processor.getStats().getProcessedFrames());
                assertEquals(1, callbacks.pending());

                processor.close();
                assertTrue(processor.isClosed());
                callbacks.runAll();

                assertEquals("posted callback must be suppressed after close", 0, callback.results.size());
                assertFalse("frame processor must never close the borrowed detector", detector.isClosed());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void closeDuringInFlightDecodeIsNonBlockingAndReleasesPendingFrame() throws Exception {
        GatedBridge bridge = new GatedBridge();
        AtomicLong clock = new AtomicLong();
        RecordingCallback callback = new RecordingCallback();
        ReleaseCounter firstRelease = new ReleaseCounter();
        ReleaseCounter secondRelease = new ReleaseCounter();
        ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "frame-processor-test-worker");
            thread.setDaemon(true);
            return thread;
        });

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(detector,
                    new QrcodeFrameProcessorOptions(QrcodeFrameBackpressureStrategy.KEEP_LATEST),
                    callback, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, firstRelease));
                assertTrue("decode should start", bridge.entered.await(5, TimeUnit.SECONDS));

                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, secondRelease));
                assertEquals(0, secondRelease.count.get());

                processor.close();
                assertTrue(processor.isClosed());
                assertEquals("pending frame must be released synchronously by close",
                        1, secondRelease.count.get());
                assertEquals("in-flight frame must not be released by close", 0, firstRelease.count.get());

                bridge.gate.countDown();
                worker.shutdown();
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));

                assertEquals(1, firstRelease.count.get());
                assertEquals(1, bridge.decodes.get());
                assertEquals("in-flight result must not be delivered after close", 0, callback.results.size());

                QrcodeFrameProcessorStats stats = processor.getStats();
                assertEquals(2, stats.getSubmittedFrames());
                assertEquals(2, stats.getAcceptedFrames());
                assertEquals(1, stats.getProcessedFrames());
                assertEquals(0, stats.getDroppedFrames());
                assertFalse("frame processor must never close the borrowed detector", detector.isClosed());
            } finally {
                processor.close();
            }
        } finally {
            bridge.gate.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    public void closedProcessorAndClosedDetectorDropFramesWithoutRelease() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(
                    detector, new QrcodeFrameProcessorOptions(), results -> { }, worker, System::nanoTime);
            processor.close();
            ReleaseCounter release = new ReleaseCounter();

            assertEquals(QrcodeFrameSubmitResult.DROPPED_CLOSED, processor.submit(
                    directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, release));
            assertEquals(0, release.count.get());
            assertEquals(1, processor.getStats().getSubmittedFrames());
            assertEquals(1, processor.getStats().getDroppedFrames());
            assertEquals(0, processor.getStats().getAcceptedFrames());
            assertEquals(0, bridge.decodeCallCount.get());

            processor.close();
            assertTrue(processor.isClosed());
        }

        try (QrcodeDetector closedDetector = new QrcodeDetector(bridge, Runnable::run)) {
            closedDetector.close();
            QrcodeFrameProcessor processor = newProcessor(
                    closedDetector, new QrcodeFrameProcessorOptions(), results -> { }, worker, System::nanoTime);
            try {
                ReleaseCounter release = new ReleaseCounter();
                assertEquals(QrcodeFrameSubmitResult.DROPPED_CLOSED, processor.submit(
                        directGray(2, 2), PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, release));
                assertEquals(0, release.count.get());
                assertEquals(1, processor.getStats().getSubmittedFrames());
                assertEquals(1, processor.getStats().getDroppedFrames());
                assertFalse(processor.isClosed());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void invalidArgumentsAreRejectedWithoutReleaseOrCopies() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        ReleaseCounter release = new ReleaseCounter();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(
                    detector, new QrcodeFrameProcessorOptions(), results -> { }, worker, System::nanoTime);
            try {
                assertEquals(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT, processor.submit(
                        ByteBuffer.allocate(16), PixelFormat.GRAY, 4, 4, 0, InputOwnership.BORROW, release));
                assertEquals(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT, processor.submit(
                        (ByteBuffer) null, PixelFormat.GRAY, 4, 4, 0, InputOwnership.BORROW, release));
                assertEquals(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT, processor.submit(
                        directGray(4, 4), null, 4, 4, 0, InputOwnership.BORROW, release));
                assertEquals(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT, processor.submit(
                        directGray(4, 4), PixelFormat.GRAY, 4, 4, -1, InputOwnership.BORROW, release));
                assertEquals(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT, processor.submit(
                        directGray(4, 4), PixelFormat.GRAY, 8, 8, 0, InputOwnership.BORROW, release));
                assertEquals(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT, processor.submit(
                        (byte[]) null, PixelFormat.GRAY, 4, 4, 0, InputOwnership.BORROW, release));
                assertEquals(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT, processor.submit(
                        new byte[2], PixelFormat.GRAY, 4, 4, 0, InputOwnership.BORROW, release));
                assertEquals(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT, processor.submit(
                        directGray(4, 4), PixelFormat.GRAY, 4, 4, 0, null, release));

                assertEquals(0, release.count.get());
                assertEquals(0, bridge.decodeCallCount.get());
                assertEquals(0, worker.pending());

                QrcodeFrameProcessorStats stats = processor.getStats();
                assertEquals(8, stats.getSubmittedFrames());
                assertEquals(0, stats.getAcceptedFrames());
                assertEquals(0, stats.getDroppedFrames());
                assertEquals(0, stats.getProcessedFrames());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void byteArrayCopyAndBorrowOwnership() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        ManualExecutor worker = new ManualExecutor();
        AtomicLong clock = new AtomicLong();
        ReleaseCounter copyRelease = new ReleaseCounter();
        ReleaseCounter borrowRelease = new ReleaseCounter();
        RecordingCallback callback = new RecordingCallback();

        byte[] copyInput = new byte[]{1, 2, 9, 9, 3, 4, 9, 9};
        byte[] borrowInput = new byte[]{5, 6, 7, 8};

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(
                    detector, new QrcodeFrameProcessorOptions(), callback, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        copyInput, PixelFormat.GRAY, 2, 2, 4, InputOwnership.COPY, copyRelease));
                assertEquals(1, copyRelease.count.get());
                Arrays.fill(copyInput, (byte) 0);

                worker.runAll();
                assertArrayEquals(new byte[]{1, 2, 3, 4}, bridge.capturedPixels);
                assertEquals(0, bridge.pixelStride);

                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        borrowInput, PixelFormat.GRAY, 2, 2, 0, InputOwnership.BORROW, borrowRelease));
                assertEquals(0, borrowRelease.count.get());

                worker.runAll();
                assertArrayEquals(new byte[]{5, 6, 7, 8}, bridge.capturedPixels);
                assertEquals(0, bridge.pixelStride);
                assertEquals(1, borrowRelease.count.get());
                assertEquals(2, callback.results.size());
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void statsTrackFailuresAndMonotonicProcessingDuration() {
        AtomicLong clock = new AtomicLong();
        ClockAdvancingBridge bridge = new ClockAdvancingBridge(clock, 2_000_000L);
        ManualExecutor worker = new ManualExecutor();
        RecordingCallback callback = new RecordingCallback();

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor processor = newProcessor(
                    detector, new QrcodeFrameProcessorOptions(), callback, worker, clock::get);
            try {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED, processor.submit(
                        new byte[]{1, 2, 3, 4}, PixelFormat.GRAY, 2, 2, 0, InputOwnership.COPY, null));
                bridge.lastError = QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED.getValue();

                worker.runAll();

                QrcodeFrameProcessorStats stats = processor.getStats();
                assertEquals(1, stats.getProcessedFrames());
                assertEquals(1, stats.getFailedFrames());
                assertEquals(2_000_000L, stats.getLastProcessingDurationNanos());
                assertEquals(2.0, stats.getLastProcessingDurationMs(), 1e-9);
                assertEquals(1, callback.results.size());
                assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED,
                        callback.results.get(0).errorCode);
            } finally {
                processor.close();
            }
        }
    }

    @Test
    public void optionsValidateAndExposeDefaults() {
        QrcodeFrameProcessorOptions defaults = new QrcodeFrameProcessorOptions();
        assertEquals(QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, defaults.getBackpressureStrategy());
        assertEquals(0.0, defaults.getMaxFps(), 0.0);
        assertNull(defaults.getCallbackExecutor());

        QrcodeFrameProcessorOptions strategyOnly =
                new QrcodeFrameProcessorOptions(QrcodeFrameBackpressureStrategy.KEEP_LATEST);
        assertEquals(QrcodeFrameBackpressureStrategy.KEEP_LATEST, strategyOnly.getBackpressureStrategy());
        assertEquals(0.0, strategyOnly.getMaxFps(), 0.0);
        assertNull(strategyOnly.getCallbackExecutor());

        QrcodeFrameProcessorOptions withFps =
                new QrcodeFrameProcessorOptions(QrcodeFrameBackpressureStrategy.KEEP_LATEST, 24.0);
        assertEquals(24.0, withFps.getMaxFps(), 0.0);

        Executor callbackExecutor = Runnable::run;
        QrcodeFrameProcessorOptions withExecutor = new QrcodeFrameProcessorOptions(
                QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, 10.0, callbackExecutor);
        assertSame(callbackExecutor, withExecutor.getCallbackExecutor());

        assertIllegalArgument(() -> new QrcodeFrameProcessorOptions(null));
        assertIllegalArgument(() -> new QrcodeFrameProcessorOptions(
                QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, -1.0));
        assertIllegalArgument(() -> new QrcodeFrameProcessorOptions(
                QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, Double.NaN));
        assertIllegalArgument(() -> new QrcodeFrameProcessorOptions(
                QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, Double.POSITIVE_INFINITY));

        assertTrue(QrcodeFrameSubmitResult.ACCEPTED.isAccepted());
        assertFalse(QrcodeFrameSubmitResult.DROPPED_BUSY.isAccepted());
        assertFalse(QrcodeFrameSubmitResult.DROPPED_THROTTLED.isAccepted());
        assertFalse(QrcodeFrameSubmitResult.DROPPED_CLOSED.isAccepted());
        assertFalse(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT.isAccepted());
    }

    @Test
    public void statsSnapshotConvertsNanosToMilliseconds() {
        QrcodeFrameProcessorStats stats =
                new QrcodeFrameProcessorStats(10, 7, 5, 2, 1, 3, 2_500_000L);
        assertEquals(10, stats.getSubmittedFrames());
        assertEquals(7, stats.getAcceptedFrames());
        assertEquals(5, stats.getProcessedFrames());
        assertEquals(2, stats.getDroppedFrames());
        assertEquals(1, stats.getReplacedFrames());
        assertEquals(3, stats.getFailedFrames());
        assertEquals(2_500_000L, stats.getLastProcessingDurationNanos());
        assertEquals(2.5, stats.getLastProcessingDurationMs(), 1e-9);
        assertTrue(stats.toString().contains("lastProcessingDurationNanos=2500000"));
    }

    @Test
    public void processorConstructorsRejectNulls() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        assertIllegalArgument(() -> new QrcodeFrameProcessor(null, results -> { }));

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            assertIllegalArgument(() -> new QrcodeFrameProcessor(detector, null, results -> { }));
            assertIllegalArgument(() -> new QrcodeFrameProcessor(
                    detector, new QrcodeFrameProcessorOptions(), null));
            assertIllegalArgument(() -> new QrcodeFrameProcessor(
                    null, new QrcodeFrameProcessorOptions(), results -> { }));
        }
    }

    @Test
    public void publicConstructorsUseDetectorExecutorAndStartEmpty() {
        QrcodeDetectorTest.FakeNativeBridge bridge = new QrcodeDetectorTest.FakeNativeBridge();
        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run)) {
            QrcodeFrameProcessor simple = new QrcodeFrameProcessor(detector, results -> { });
            try {
                assertFalse(simple.isClosed());
                assertEquals(0, simple.getStats().getSubmittedFrames());
                assertEquals(0, simple.getStats().getProcessedFrames());
            } finally {
                simple.close();
            }

            QrcodeFrameProcessor configured = new QrcodeFrameProcessor(detector,
                    new QrcodeFrameProcessorOptions(QrcodeFrameBackpressureStrategy.KEEP_LATEST, 15.0,
                            Runnable::run),
                    results -> { });
            try {
                assertFalse(configured.isClosed());
                assertEquals(0, configured.getStats().getSubmittedFrames());
            } finally {
                configured.close();
            }
        }
    }

    private static void assertIllegalArgument(Runnable action) {
        try {
            action.run();
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }
}
