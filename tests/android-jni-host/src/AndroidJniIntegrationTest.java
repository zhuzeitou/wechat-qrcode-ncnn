import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import xyz.zhuzeitou.qrcode.LogLevel;
import xyz.zhuzeitou.qrcode.NativeLib;
import xyz.zhuzeitou.qrcode.QrcodeDetector;
import xyz.zhuzeitou.qrcode.QrcodeDetectorOptions;
import xyz.zhuzeitou.qrcode.QrcodeFrameBackpressureStrategy;
import xyz.zhuzeitou.qrcode.QrcodeFrameProcessor;
import xyz.zhuzeitou.qrcode.QrcodeFrameProcessorOptions;
import xyz.zhuzeitou.qrcode.QrcodeFrameSubmitResult;
import xyz.zhuzeitou.qrcode.QrcodeInitializationException;
import xyz.zhuzeitou.qrcode.QrcodeLog;
import xyz.zhuzeitou.qrcode.QrcodeLogCallback;
import xyz.zhuzeitou.qrcode.QrcodeLogEvent;
import xyz.zhuzeitou.qrcode.QrcodeLogger;
import xyz.zhuzeitou.qrcode.QrcodeRegion;
import xyz.zhuzeitou.qrcode.QrcodeResults;
import xyz.zhuzeitou.qrcode.QrcodeResults.QrcodeErrorCode;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class AndroidJniIntegrationTest {
    private static final long TIMEOUT_SECONDS = 10L;
    private static final long JOIN_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
    private static final int QR_MODULE_SIZE = 8;
    private static final int QR_QUIET_ZONE = 4;

    private static final String[] QR_V1_HELLO = {
            "#######..#.##.#######",
            "#.....#.#...#.#.....#",
            "#.###.#..#..#.#.###.#",
            "#.###.#.......#.###.#",
            "#.###.#.#..##.#.###.#",
            "#.....#..#.#..#.....#",
            "#######.#.#.#.#######",
            ".....................",
            "#.#.#.#..##.#...#..#.",
            "##..##..##.#.#.#....#",
            "####.#######.###.#...",
            "####.#.#.#.###.#####.",
            "..##.#####.#.###..#.#",
            "........#.#...#...#.#",
            "#######..##.#...#.#..",
            "#.....#..##...#...###",
            "#.###.#.##..#.#.#.#.#",
            "#.###.#....#.#.#.#.#.",
            "#.###.#.####.###..#.#",
            "#.....#...####.###.##",
            "#######.##.#.###..#.#"
    };

    private static final String[] QR_V2 = {
            "#######.#....#..#.#######",
            "#.....#.#..###..#.#.....#",
            "#.###.#.##..#...#.#.###.#",
            "#.###.#.###.##.#..#.###.#",
            "#.###.#..##.#.#.#.#.###.#",
            "#.....#.###..#..#.#.....#",
            "#######.#.#.#.#.#.#######",
            "..........##..##.........",
            "##..###...#.#.#....#.####",
            "#....#..#....#..#.#.##.##",
            "..#...#..##....##....##..",
            ".#####.#.#..#..#...#.####",
            "#..#.###...#..#.#.###.#..",
            "#.####.####.##..#...#####",
            "...####.##.##..#..###.#..",
            "...#...###.#...#...##.###",
            "###...#..##.#.########...",
            "........##...#..#...#..##",
            "#######..##.....#.#.#.#..",
            "#.....#.##..#.###...#.###",
            "#.###.#.#..#.##.######.##",
            "#.###.#..#..#.#.#####..##",
            "#.###.#..########..#.#.#.",
            "#.....#.#.##.#.....##.##.",
            "#######.###.##.....##..##"
    };

    private static final int HELLO_SIDE = (QR_V1_HELLO.length + 2 * QR_QUIET_ZONE) * QR_MODULE_SIZE;
    private static final byte[] HELLO_GRAY_PIXELS = renderGrayQrPixels(QR_V1_HELLO, QR_MODULE_SIZE, QR_QUIET_ZONE);
    private static final byte[] HELLO_RGBA_PIXELS = renderRgbaQrPixels(QR_V1_HELLO, QR_MODULE_SIZE, QR_QUIET_ZONE);

    @FunctionalInterface
    private interface TestAction {
        void run() throws Exception;
    }

    private AndroidJniIntegrationTest() {
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();

        runTest("runtimeStructuredEvents", AndroidJniIntegrationTest::testRuntimeStructuredEvents);
        runTest("customLoggerIsolationAndPropagation", AndroidJniIntegrationTest::testCustomLoggerIsolationAndPropagation);
        runTest("sharedLoggerDistinguishesDetectorsById", AndroidJniIntegrationTest::testSharedLoggerDistinguishesDetectorsById);
        runTest("postCloseBehaviorAndManagedRoute", AndroidJniIntegrationTest::testPostCloseBehaviorAndManagedRoute);
        runTest("reentrantCallbacksAndConcurrentClose", AndroidJniIntegrationTest::testReentrantCallbacksAndConcurrentClose);
        runTest("lastErrorNonPollution", AndroidJniIntegrationTest::testLastErrorNonPollution);
        runTest("byteBufferZeroCopyPixels", AndroidJniIntegrationTest::testByteBufferZeroCopyPixels);
        runTest("byteBufferValidationAndOwnership", AndroidJniIntegrationTest::testByteBufferValidationAndOwnership);
        runTest("hostBitmapFallback", AndroidJniIntegrationTest::testHostBitmapFallback);
        runTest("roiPixelBitmapAndFrameProcessor", AndroidJniIntegrationTest::testRoiPixelBitmapAndFrameProcessor);
        runTest("cameraFrameLifetime", AndroidJniIntegrationTest::testCameraFrameLifetime);
        runTest("mainThreadHandlerCancellation", AndroidJniIntegrationTest::testMainThreadHandlerCancellation);

        System.out.println("All AndroidJniIntegrationTest scenarios passed.");
    }

    private static void runTest(String name, TestAction action) throws Exception {
        QrcodeLog.clear();
        QrcodeLog.clearMainThread();
        Handler.drainPending();
        try {
            action.run();
            System.out.println("[PASS] " + name);
        } finally {
            QrcodeLog.clear();
            QrcodeLog.clearMainThread();
            Handler.drainPending();
        }
    }

    private static void testCameraFrameLifetime() throws InterruptedException {
        ByteBuffer plane = ByteBuffer.allocateDirect(HELLO_GRAY_PIXELS.length + 8);
        plane.position(8);
        plane.put(HELLO_GRAY_PIXELS);
        plane.position(8);
        AtomicInteger releases = new AtomicInteger();
        AtomicInteger releasesAtCallback = new AtomicInteger();
        AtomicReference<QrcodeResults> decoded = new AtomicReference<>();
        CountDownLatch delivered = new CountDownLatch(1);
        try (QrcodeDetector detector = new QrcodeDetector()) {
            QrcodeFrameProcessor processor = new QrcodeFrameProcessor(detector, results -> {
                releasesAtCallback.set(releases.get());
                decoded.set(results);
                delivered.countDown();
            });
            try (processor) {
                assertEquals(QrcodeFrameSubmitResult.ACCEPTED,
                        processor.submit(plane.asReadOnlyBuffer(), QrcodeDetector.PixelFormat.GRAY,
                                HELLO_SIDE, HELLO_SIDE, HELLO_SIDE, QrcodeDetector.InputOwnership.BORROW,
                                releases::incrementAndGet), "accept camera frame");
                assertTrue(delivered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "camera result timeout");
                assertEquals(1, releasesAtCallback.get(), "return camera image before delivery");
                assertEquals(QrcodeErrorCode.OK, decoded.get().errorCode, "camera result");
                assertEquals("HELLO", decoded.get().qrcodeResults[0].text, "camera text");
            }
            assertEquals(QrcodeFrameSubmitResult.DROPPED_CLOSED,
                    processor.submit(plane, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE, 0,
                            QrcodeDetector.InputOwnership.BORROW, releases::incrementAndGet), "closed processor");
            assertEquals(1, releases.get(), "rejected frame remains caller-owned");
            assertEquals(QrcodeErrorCode.OK, detector.detectQRCodeSync(plane, QrcodeDetector.PixelFormat.GRAY,
                    HELLO_SIDE, HELLO_SIDE).errorCode, "processor does not own detector");
        }
    }

    private static void testRuntimeStructuredEvents() {
        CopyOnWriteArrayList<QrcodeLogEvent> events = new CopyOnWriteArrayList<>();
        QrcodeLogCallback listener = events::add;
        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.DEBUG), "setMinimumLevel(DEBUG)");
        QrcodeLog.add(listener);

        NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
        assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue(), NativeLib.getLastError(),
                "invalid handle lastError");
        assertEquals(1, events.size(), "invalid handle event count");
        QrcodeLogEvent invalidHandleEvent = events.get(0);
        assertEquals(LogLevel.WARN, invalidHandleEvent.getLevel(), "invalid handle level");
        assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE, invalidHandleEvent.getErrorCode(), "invalid handle errorCode");
        assertEquals("zzt_qrcode_detect_and_decode_pixels", invalidHandleEvent.getOperation(), "invalid handle op");
        assertEquals(0L, invalidHandleEvent.getDetectorId(), "invalid handle detectorId");
        assertEquals(0L, invalidHandleEvent.getResultId(), "invalid handle resultId");

        events.clear();
        try (QrcodeDetector detector = new QrcodeDetector()) {
            QrcodeResults ok = detector.detectQRCodeSync(
                    HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE);
            assertEquals(QrcodeErrorCode.OK, ok.errorCode, "HELLO decode errorCode");
            assertNotNull(ok.qrcodeResults, "HELLO results array");
            assertEquals(1, ok.qrcodeResults.length, "HELLO result count");
            assertEquals("HELLO", ok.qrcodeResults[0].text, "HELLO decoded text");

            QrcodeResults fail = detector.detectQRCodeSync(new byte[]{1, 2, 3});
            assertEquals(QrcodeErrorCode.ERROR_DECODE_FAILED, fail.errorCode, "invalid bytes decode errorCode");
        }

        QrcodeLogEvent createEvent = findEvent(events, LogLevel.INFO, "zzt_qrcode_create_detector_with_options");
        assertNotNull(createEvent, "runtime create event");
        long detectorId = createEvent.getDetectorId();
        assertTrue(detectorId != 0L, "runtime create detectorId non-zero");
        assertEquals(0L, createEvent.getResultId(), "runtime create resultId");
        assertEquals(QrcodeErrorCode.OK, createEvent.getErrorCode(), "runtime create errorCode");
        assertTrue(createEvent.getMessage().contains("detector created"), "runtime create message");

        QrcodeLogEvent debugDecode = findEvent(events, LogLevel.DEBUG, "zzt_qrcode_detect_and_decode_pixels");
        assertNotNull(debugDecode, "runtime debug decode event");
        assertEquals(QrcodeErrorCode.OK, debugDecode.getErrorCode(), "runtime debug decode errorCode");
        assertEquals(detectorId, debugDecode.getDetectorId(), "runtime debug decode detectorId");
        assertEquals(0L, debugDecode.getResultId(), "runtime debug decode resultId");

        QrcodeLogEvent warnDecode = findEvent(events, LogLevel.WARN, "zzt_qrcode_detect_and_decode_data");
        assertNotNull(warnDecode, "runtime warn decode event");
        assertEquals(QrcodeErrorCode.ERROR_DECODE_FAILED, warnDecode.getErrorCode(), "runtime warn decode errorCode");
        assertEquals(detectorId, warnDecode.getDetectorId(), "runtime warn decode detectorId");
        assertEquals(0L, warnDecode.getResultId(), "runtime warn decode resultId");

        QrcodeLogEvent releaseEvent = findEvent(events, LogLevel.INFO, "zzt_qrcode_release_detector");
        assertNotNull(releaseEvent, "runtime release event");
        assertEquals(QrcodeErrorCode.OK, releaseEvent.getErrorCode(), "runtime release errorCode");
        assertEquals(detectorId, releaseEvent.getDetectorId(), "runtime release detectorId");
        assertEquals(0L, releaseEvent.getResultId(), "runtime release resultId");
        assertTrue(releaseEvent.getMessage().contains("detector released"), "runtime release message");

        QrcodeLog.remove(listener);
        int countBefore = events.size();
        NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
        assertEquals(countBefore, events.size(), "removed runtime listener receives no more events");
    }

    private static void testCustomLoggerIsolationAndPropagation() {
        CopyOnWriteArrayList<QrcodeLogEvent> runtimeEvents = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<QrcodeLogEvent> eventsA = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<QrcodeLogEvent> eventsB = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<String> warnOrder = new CopyOnWriteArrayList<>();

        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN), "runtime WARN level");
        QrcodeLog.add(event -> {
            runtimeEvents.add(event);
            if (event.getLevel() == LogLevel.WARN) {
                warnOrder.add("runtime:" + event.getDetectorId());
            }
        });

        try (QrcodeLogger loggerA = new QrcodeLogger(LogLevel.DEBUG);
             QrcodeLogger loggerB = new QrcodeLogger(LogLevel.WARN)) {
            loggerA.add(event -> {
                eventsA.add(event);
                if (event.getLevel() == LogLevel.WARN) {
                    warnOrder.add("custom:" + event.getDetectorId());
                }
            });
            loggerB.add(eventsB::add);

            long isolatedId;
            long propagatedId;
            try (QrcodeDetector detIsolated = new QrcodeDetector(new QrcodeDetectorOptions(loggerA, false));
                 QrcodeDetector detPropagated = new QrcodeDetector(new QrcodeDetectorOptions(loggerA, true))) {
                List<QrcodeLogEvent> creates = findEvents(eventsA, LogLevel.INFO, "zzt_qrcode_create_detector_with_options");
                assertEquals(2, creates.size(), "two create events on loggerA");
                isolatedId = creates.get(0).getDetectorId();
                propagatedId = creates.get(1).getDetectorId();
                assertTrue(isolatedId != 0L && propagatedId != 0L && isolatedId != propagatedId,
                        "distinct non-zero detectorIds");

                assertEquals(QrcodeErrorCode.OK, detIsolated.detectQRCodeSync(
                        HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE).errorCode,
                        "isolated HELLO");
                assertEquals(QrcodeErrorCode.ERROR_DECODE_FAILED,
                        detIsolated.detectQRCodeSync(new byte[]{1, 2, 3}).errorCode,
                        "isolated decode failure");

                assertEquals(QrcodeErrorCode.OK, detPropagated.detectQRCodeSync(
                        HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE).errorCode,
                        "propagated HELLO");
                assertEquals(QrcodeErrorCode.ERROR_DECODE_FAILED,
                        detPropagated.detectQRCodeSync(new byte[]{4, 5, 6}).errorCode,
                        "propagated decode failure");
            }

            assertTrue(eventsB.isEmpty(), "unrelated loggerB stays empty");
            assertTrue(hasEvent(eventsA, isolatedId, LogLevel.DEBUG, "zzt_qrcode_detect_and_decode_pixels"),
                    "custom logger receives isolated DEBUG");
            assertTrue(hasEvent(eventsA, isolatedId, LogLevel.INFO, "zzt_qrcode_release_detector"),
                    "custom logger receives isolated release INFO");
            assertTrue(hasEvent(eventsA, propagatedId, LogLevel.DEBUG, "zzt_qrcode_detect_and_decode_pixels"),
                    "custom logger receives propagated DEBUG");

            assertFalse(hasAnyEventWithDetectorId(runtimeEvents, isolatedId),
                    "isolated detector never leaks to runtime");
            assertFalse(hasEvent(runtimeEvents, propagatedId, LogLevel.INFO, "zzt_qrcode_create_detector_with_options"),
                    "runtime WARN filter blocks propagated INFO");
            assertFalse(hasEvent(runtimeEvents, propagatedId, LogLevel.DEBUG, "zzt_qrcode_detect_and_decode_pixels"),
                    "runtime WARN filter blocks propagated DEBUG");
            assertTrue(hasEvent(runtimeEvents, propagatedId, LogLevel.WARN, "zzt_qrcode_detect_and_decode_data"),
                    "runtime WARN filter receives propagated WARN");

            int customIndex = warnOrder.indexOf("custom:" + propagatedId);
            int runtimeIndex = warnOrder.indexOf("runtime:" + propagatedId);
            assertTrue(customIndex >= 0 && runtimeIndex > customIndex,
                    "custom logger receives propagated WARN before runtime");
        }
    }

    private static void testSharedLoggerDistinguishesDetectorsById() {
        CopyOnWriteArrayList<QrcodeLogEvent> events = new CopyOnWriteArrayList<>();
        try (QrcodeLogger shared = new QrcodeLogger(LogLevel.DEBUG)) {
            shared.add(events::add);

            long id1;
            long id2;
            try (QrcodeDetector det1 = new QrcodeDetector(new QrcodeDetectorOptions(shared, false));
                 QrcodeDetector det2 = new QrcodeDetector(new QrcodeDetectorOptions(shared, false))) {
                List<QrcodeLogEvent> creates = findEvents(events, LogLevel.INFO, "zzt_qrcode_create_detector_with_options");
                assertEquals(2, creates.size(), "shared logger create count");
                id1 = creates.get(0).getDetectorId();
                id2 = creates.get(1).getDetectorId();
                assertTrue(id1 != 0L && id2 != 0L && id1 != id2, "shared detectors have distinct IDs");

                QrcodeResults r1 = det1.detectQRCodeSync(
                        HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE);
                assertEquals(QrcodeErrorCode.OK, r1.errorCode, "shared det1 HELLO");
                assertEquals("HELLO", r1.qrcodeResults[0].text, "shared det1 HELLO text");

                QrcodeResults r2 = det2.detectQRCodeSync(new byte[]{7, 8, 9});
                assertEquals(QrcodeErrorCode.ERROR_DECODE_FAILED, r2.errorCode, "shared det2 failure");
            }

            assertTrue(hasEvent(events, id1, LogLevel.DEBUG, "zzt_qrcode_detect_and_decode_pixels"),
                    "shared det1 DEBUG event");
            assertFalse(hasEvent(events, id2, LogLevel.DEBUG, "zzt_qrcode_detect_and_decode_pixels"),
                    "shared det2 did not emit DEBUG pixels event");
            assertTrue(hasEvent(events, id2, LogLevel.WARN, "zzt_qrcode_detect_and_decode_data"),
                    "shared det2 WARN event");
            assertTrue(hasEvent(events, id1, LogLevel.INFO, "zzt_qrcode_release_detector"),
                    "shared det1 release event");
            assertTrue(hasEvent(events, id2, LogLevel.INFO, "zzt_qrcode_release_detector"),
                    "shared det2 release event");
        }
    }

    private static void testPostCloseBehaviorAndManagedRoute() {
        CopyOnWriteArrayList<QrcodeLogEvent> runtimeEvents = new CopyOnWriteArrayList<>();
        CopyOnWriteArrayList<QrcodeLogEvent> loggerEvents = new CopyOnWriteArrayList<>();
        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.VERBOSE), "runtime VERBOSE");
        QrcodeLog.add(runtimeEvents::add);

        QrcodeLogger logger = new QrcodeLogger(LogLevel.DEBUG);
        logger.add(loggerEvents::add);
        try (QrcodeDetector detector = new QrcodeDetector(new QrcodeDetectorOptions(logger, false))) {
            assertEquals("HELLO", detector.detectQRCodeSync(
                    HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE).qrcodeResults[0].text,
                    "pre-close HELLO");
            int countBeforeClose = loggerEvents.size();
            assertTrue(countBeforeClose >= 2, "pre-close events recorded");

            logger.close();
            assertTrue(logger.isClosed(), "logger closed");
            assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue(), logger.setMinimumLevel(LogLevel.INFO),
                    "closed logger setMinimumLevel");

            QrcodeResults postCloseOk = detector.detectQRCodeSync(
                    HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE);
            assertEquals(QrcodeErrorCode.OK, postCloseOk.errorCode, "post-close HELLO status");
            assertEquals(1, postCloseOk.qrcodeResults.length, "post-close HELLO count");
            assertEquals("HELLO", postCloseOk.qrcodeResults[0].text, "post-close HELLO text");

            QrcodeResults postCloseFail = detector.detectQRCodeSync(new byte[]{1, 2, 3});
            assertEquals(QrcodeErrorCode.ERROR_DECODE_FAILED, postCloseFail.errorCode, "post-close fail status");
            assertEquals(countBeforeClose, loggerEvents.size(), "closed logger receives no post-close events");
            assertTrue(runtimeEvents.isEmpty(), "post-close detector does not fall back to runtime");

            try {
                new QrcodeDetector(new QrcodeDetectorOptions(logger, false));
                throw new AssertionError("Expected QrcodeInitializationException for closed logger");
            } catch (QrcodeInitializationException expected) {
                assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.getErrorCode(),
                        "closed logger init errorCode");
            }
            assertTrue(runtimeEvents.isEmpty(), "closed logger init failure without propagate stays off runtime");

            try {
                new QrcodeDetector(new QrcodeDetectorOptions(logger, true));
                throw new AssertionError("Expected QrcodeInitializationException for closed propagated logger");
            } catch (QrcodeInitializationException expected) {
                assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.getErrorCode(),
                        "closed propagated logger init errorCode");
            }
            QrcodeLogEvent initError = findEvent(runtimeEvents, LogLevel.ERROR, "QrcodeDetector.init");
            assertNotNull(initError, "propagated closed logger init logs ERROR to runtime");
            assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE, initError.getErrorCode(), "init errorCode");
            assertEquals(0L, initError.getDetectorId(), "init error detectorId");
            assertEquals(0L, initError.getResultId(), "init error resultId");
        } finally {
            logger.close();
        }

        runtimeEvents.clear();
        CopyOnWriteArrayList<QrcodeLogEvent> managedEvents = new CopyOnWriteArrayList<>();
        try (QrcodeLogger managedLogger = new QrcodeLogger(LogLevel.WARN)) {
            managedLogger.add(managedEvents::add);
            QrcodeDetector closedDetector = new QrcodeDetector(new QrcodeDetectorOptions(managedLogger, false));
            closedDetector.close();

            QrcodeResults closedDecode = closedDetector.detectQRCodeSync(
                    HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE);
            assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE, closedDecode.errorCode, "closed managed decode");
            QrcodeLogEvent managedWarn = findEvent(managedEvents, LogLevel.WARN, "detectQRCodeSync(pixels)");
            assertNotNull(managedWarn, "custom logger receives managed closed-handle WARN");
            assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE, managedWarn.getErrorCode(), "managed warn errorCode");
            assertEquals(0L, managedWarn.getDetectorId(), "managed warn detectorId");
            assertEquals(0L, managedWarn.getResultId(), "managed warn resultId");
            assertTrue(runtimeEvents.isEmpty(), "managed closed-handle WARN does not leak to runtime");

            managedLogger.close();
            QrcodeResults closedAfterLogger = closedDetector.detectQRCodeSync(
                    HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE);
            assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE, closedAfterLogger.errorCode,
                    "closed decode after logger close");
            assertTrue(runtimeEvents.isEmpty(), "managed closed-handle WARN stays off runtime after logger close");
        }
    }

    private static void testReentrantCallbacksAndConcurrentClose() throws Exception {
        // 1. Reentrant QrcodeLog.remove() inside live JNI callback racing with external remove().
        {
            CountDownLatch callbackEntered = new CountDownLatch(1);
            CountDownLatch permitReentrantRemoval = new CountDownLatch(1);
            CountDownLatch reentrantRemovalReturned = new CountDownLatch(1);
            CountDownLatch removalStarted = new CountDownLatch(1);
            ConcurrentLinkedQueue<String> callbackErrors = new ConcurrentLinkedQueue<>();
            CopyOnWriteArrayList<QrcodeLogEvent> captured = new CopyOnWriteArrayList<>();
            AtomicReference<QrcodeLogCallback> callbackRef = new AtomicReference<>();

            QrcodeLogCallback callback = event -> {
                captured.add(event);
                callbackEntered.countDown();
                try {
                    if (!permitReentrantRemoval.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        callbackErrors.add("Timed out waiting to execute reentrant remove");
                        return;
                    }
                    QrcodeLog.remove(callbackRef.get());
                    reentrantRemovalReturned.countDown();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    callbackErrors.add("Interrupted in reentrant remove callback: " + ex);
                }
            };
            callbackRef.set(callback);

            assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN), "reentrant remove level");
            QrcodeLog.add(callback);

            ConcurrentLinkedQueue<Throwable> threadErrors = new ConcurrentLinkedQueue<>();
            Thread emitter = new Thread(() -> {
                try {
                    NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
                } catch (Throwable t) {
                    threadErrors.add(t);
                }
            }, "jni-reentrant-emitter");
            Thread remover = new Thread(() -> {
                try {
                    removalStarted.countDown();
                    QrcodeLog.remove(callback);
                } catch (Throwable t) {
                    threadErrors.add(t);
                }
            }, "jni-external-remover");

            emitter.start();
            assertTrue(callbackEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "callbackEntered");
            remover.start();
            assertTrue(removalStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "removalStarted");
            permitReentrantRemoval.countDown();
            assertTrue(reentrantRemovalReturned.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "reentrantRemovalReturned");

            joinBounded(emitter, "reentrant-emitter");
            joinBounded(remover, "external-remover");
            assertNoErrors(callbackErrors, threadErrors);
            assertEquals(1, captured.size(), "reentrant remove callback count");

            NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
            assertEquals(1, captured.size(), "no delivery after reentrant+external remove");
        }

        // 2. Reentrant setMinimumLevel() inside live JNI callback.
        {
            CopyOnWriteArrayList<QrcodeLogEvent> events = new CopyOnWriteArrayList<>();
            AtomicInteger setLevelResult = new AtomicInteger(Integer.MIN_VALUE);
            try (QrcodeLogger logger = new QrcodeLogger(LogLevel.DEBUG)) {
                logger.add(event -> {
                    events.add(event);
                    setLevelResult.compareAndSet(Integer.MIN_VALUE, logger.setMinimumLevel(LogLevel.ERROR));
                });

                try (QrcodeDetector detector = new QrcodeDetector(new QrcodeDetectorOptions(logger, false))) {
                    assertEquals(0, setLevelResult.get(), "reentrant setMinimumLevel return code");
                    assertEquals(1, events.size(), "only create event before ERROR threshold takes effect");

                    assertEquals(QrcodeErrorCode.OK, detector.detectQRCodeSync(
                            HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE).errorCode,
                            "decode after reentrant setMinimumLevel");
                    assertEquals(QrcodeErrorCode.ERROR_DECODE_FAILED,
                            detector.detectQRCodeSync(new byte[]{1, 2, 3}).errorCode,
                            "warn decode suppressed by ERROR threshold");
                }
                assertEquals(1, events.size(), "DEBUG/WARN/INFO suppressed after reentrant setMinimumLevel(ERROR)");
            }
        }

        // 3. Reentrant logger.close() inside "detector created" INFO callback.
        {
            CopyOnWriteArrayList<QrcodeLogEvent> events = new CopyOnWriteArrayList<>();
            try (QrcodeLogger logger = new QrcodeLogger(LogLevel.INFO)) {
                logger.add(event -> {
                    events.add(event);
                    logger.close();
                });

                try (QrcodeDetector detector = new QrcodeDetector(new QrcodeDetectorOptions(logger, false))) {
                    assertTrue(logger.isClosed(), "logger closed reentrantly inside create callback");
                    assertEquals(1, events.size(), "reentrant close recorded create event");
                    assertEquals("zzt_qrcode_create_detector_with_options", events.get(0).getOperation(),
                            "reentrant close create op");
                    assertEquals("HELLO", detector.detectQRCodeSync(
                            HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE)
                            .qrcodeResults[0].text, "detector remains usable after reentrant logger close");
                }

                try {
                    new QrcodeDetector(new QrcodeDetectorOptions(logger, false));
                    throw new AssertionError("Expected QrcodeInitializationException after reentrant close");
                } catch (QrcodeInitializationException expected) {
                    assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.getErrorCode(),
                            "post-reentrant-close init errorCode");
                }
            }
        }

        // 4. External logger.close() racing with in-flight JNI callback.
        {
            CountDownLatch callbackEntered = new CountDownLatch(1);
            CountDownLatch allowCallbackExit = new CountDownLatch(1);
            ConcurrentLinkedQueue<String> callbackErrors = new ConcurrentLinkedQueue<>();
            ConcurrentLinkedQueue<Throwable> threadErrors = new ConcurrentLinkedQueue<>();
            AtomicInteger callbackCount = new AtomicInteger();

            QrcodeLogger logger = new QrcodeLogger(LogLevel.INFO);
            logger.add(event -> {
                callbackCount.incrementAndGet();
                callbackEntered.countDown();
                try {
                    if (!allowCallbackExit.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        callbackErrors.add("Timed out waiting to exit in-flight logger callback");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    callbackErrors.add("Interrupted in in-flight logger callback: " + ex);
                }
            });

            AtomicReference<QrcodeDetector> created = new AtomicReference<>();
            Thread creator = new Thread(() -> {
                try {
                    created.set(new QrcodeDetector(new QrcodeDetectorOptions(logger, false)));
                } catch (Throwable t) {
                    threadErrors.add(t);
                }
            }, "jni-inflight-creator");
            Thread closer = new Thread(() -> {
                try {
                    logger.close();
                } catch (Throwable t) {
                    threadErrors.add(t);
                }
            }, "jni-external-closer");

            try {
                creator.start();
                assertTrue(callbackEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "in-flight callback entered");
                closer.start();
            } finally {
                allowCallbackExit.countDown();
            }

            joinBounded(creator, "inflight-creator");
            joinBounded(closer, "external-closer");
            assertNoErrors(callbackErrors, threadErrors);
            assertTrue(logger.isClosed(), "logger closed after external race");
            // Starting the closer doesn't guarantee that it ran before the
            // creator resumed. Only check for silence after both joins.
            try (QrcodeDetector detector = created.get()) {
                assertEquals(QrcodeErrorCode.ERROR_DECODE_FAILED,
                        detector.detectQRCodeSync(new byte[]{1, 2, 3}).errorCode, "decode after concurrent close");
            }
            assertEquals(1, callbackCount.get(), "in-flight callback completed once");
        }

        // 5. Concurrent logger.close() vs new QrcodeDetector(options) across worker threads.
        final int rounds = 10;
        final int workerCount = 8;
        for (int round = 0; round < rounds; round++) {
            QrcodeLogger raceLogger = new QrcodeLogger(LogLevel.WARN);
            QrcodeDetectorOptions options = new QrcodeDetectorOptions(raceLogger, false);
            CountDownLatch ready = new CountDownLatch(workerCount + 1);
            CountDownLatch start = new CountDownLatch(1);
            ConcurrentLinkedQueue<Throwable> raceErrors = new ConcurrentLinkedQueue<>();
            AtomicInteger createdCount = new AtomicInteger();
            AtomicInteger rejectedCount = new AtomicInteger();
            Thread[] threads = new Thread[workerCount + 1];

            for (int i = 0; i < workerCount; i++) {
                threads[i] = new Thread(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                            raceErrors.add(new AssertionError("Worker timed out waiting for start"));
                            return;
                        }
                        try (QrcodeDetector detector = new QrcodeDetector(options)) {
                            detector.detectQRCodeSync(
                                    HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE);
                            createdCount.incrementAndGet();
                        } catch (QrcodeInitializationException ex) {
                            if (ex.getErrorCode() != QrcodeErrorCode.ERROR_INVALID_HANDLE) {
                                raceErrors.add(ex);
                            } else {
                                rejectedCount.incrementAndGet();
                            }
                        }
                    } catch (Throwable t) {
                        raceErrors.add(t);
                    }
                }, "race-creator-" + i);
                threads[i].start();
            }
            threads[workerCount] = new Thread(() -> {
                ready.countDown();
                try {
                    if (!start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        raceErrors.add(new AssertionError("Closer timed out waiting for start"));
                        return;
                    }
                    raceLogger.close();
                } catch (Throwable t) {
                    raceErrors.add(t);
                }
            }, "race-closer");
            threads[workerCount].start();

            try {
                assertTrue(ready.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "race threads ready");
            } finally {
                start.countDown();
            }
            for (int i = 0; i < threads.length; i++) {
                joinBounded(threads[i], "race-thread-" + i);
            }
            assertNoErrors(null, raceErrors);
            assertTrue(raceLogger.isClosed(), "race logger closed");
            assertEquals(workerCount, createdCount.get() + rejectedCount.get(), "every worker resolved cleanly");
        }
    }

    private static void testLastErrorNonPollution() {
        // External logging APIs must not overwrite NativeLib.getLastError().
        NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
        assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue(), NativeLib.getLastError(),
                "baseline lastError before logging calls");

        QrcodeLogCallback noop = event -> {};
        QrcodeLog.setMinimumLevel(LogLevel.INFO);
        QrcodeLog.add(noop);
        QrcodeLog.remove(noop);
        QrcodeLog.clear();
        try (QrcodeLogger probe = new QrcodeLogger(LogLevel.DEBUG)) {
            probe.add(noop);
            probe.setMinimumLevel(LogLevel.WARN);
            probe.remove(noop);
        }
        assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue(), NativeLib.getLastError(),
                "lastError preserved after QrcodeLog/QrcodeLogger calls");

        // Invoking QrcodeLog/QrcodeLogger inside a live decode callback must not pollute last_error.
        ConcurrentLinkedQueue<String> callbackErrors = new ConcurrentLinkedQueue<>();
        AtomicInteger callbackInvocations = new AtomicInteger();

        try (QrcodeLogger decodeLogger = new QrcodeLogger(LogLevel.DEBUG)) {
            decodeLogger.add(event -> {
                callbackInvocations.incrementAndGet();
                int setRuntimeErr = QrcodeLog.setMinimumLevel(LogLevel.INFO);
                if (setRuntimeErr != 0) {
                    callbackErrors.add("QrcodeLog.setMinimumLevel returned " + setRuntimeErr);
                }
                try (QrcodeLogger inner = new QrcodeLogger(LogLevel.WARN)) {
                    QrcodeLogCallback innerCb = ignored -> {};
                    inner.add(innerCb);
                    int setInnerErr = inner.setMinimumLevel(LogLevel.ERROR);
                    if (setInnerErr != 0) {
                        callbackErrors.add("inner.setMinimumLevel returned " + setInnerErr);
                    }
                    inner.remove(innerCb);
                } catch (Throwable t) {
                    callbackErrors.add("inner QrcodeLogger failed in callback: " + t);
                }
            });

            try (QrcodeDetector detector = new QrcodeDetector(new QrcodeDetectorOptions(decodeLogger, false))) {
                QrcodeResults ok = detector.detectQRCodeSync(
                        HELLO_GRAY_PIXELS, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE);
                assertEquals(QrcodeErrorCode.OK, ok.errorCode, "decode succeeds despite callback logger ops");
                assertEquals("HELLO", ok.qrcodeResults[0].text, "decode text intact");
                assertEquals(0, NativeLib.getLastError(), "lastError remains OK after decode");
            }
        }

        // Inside runtime callback during NativeLib error call, last_error stays ERROR_INVALID_HANDLE.
        QrcodeLogCallback runtimeCallback = event -> {
            callbackInvocations.incrementAndGet();
            try (QrcodeLogger inner = new QrcodeLogger(LogLevel.INFO)) {
                inner.setMinimumLevel(LogLevel.ERROR);
            } catch (Throwable t) {
                callbackErrors.add("runtime callback QrcodeLogger failed: " + t);
            }
        };
        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN), "runtime WARN for lastError test");
        QrcodeLog.add(runtimeCallback);
        NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
        assertEquals(QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue(), NativeLib.getLastError(),
                "lastError remains ERROR_INVALID_HANDLE after callback logger ops");
        QrcodeLog.remove(runtimeCallback);
        assertNoErrors(callbackErrors, null);
        assertTrue(callbackInvocations.get() >= 3, "callback invocations occurred");
    }

    private static void testMainThreadHandlerCancellation() throws Exception {
        // 1. Runtime QrcodeLog main-thread queue cancellation on background-emitted JNI events.
        {
            CopyOnWriteArrayList<QrcodeLogEvent> eventsA = new CopyOnWriteArrayList<>();
            CopyOnWriteArrayList<QrcodeLogEvent> eventsB = new CopyOnWriteArrayList<>();
            CopyOnWriteArrayList<QrcodeLogEvent> eventsC = new CopyOnWriteArrayList<>();
            QrcodeLogCallback cbA = eventsA::add;
            QrcodeLogCallback cbB = eventsB::add;
            QrcodeLogCallback cbC = eventsC::add;

            assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN), "main-thread runtime WARN");
            QrcodeLog.addMainThread(cbA);
            QrcodeLog.addMainThread(cbB);
            QrcodeLog.addMainThread(cbC);

            CountDownLatch emitted1 = new CountDownLatch(1);
            CountDownLatch proceed2 = new CountDownLatch(1);
            CountDownLatch emitted2 = new CountDownLatch(1);
            CountDownLatch proceed3 = new CountDownLatch(1);
            ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();

            Thread bg = new Thread(() -> {
                try {
                    NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
                    emitted1.countDown();
                    if (!proceed2.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        errors.add(new AssertionError("Timed out waiting for proceed2"));
                        return;
                    }
                    NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
                    emitted2.countDown();
                    if (!proceed3.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        errors.add(new AssertionError("Timed out waiting for proceed3"));
                        return;
                    }
                    NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
                } catch (Throwable t) {
                    errors.add(t);
                }
            }, "main-handler-runtime-emitter");
            bg.start();

            assertTrue(emitted1.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "runtime emitted1");
            QrcodeLog.removeMainThread(cbA);
            QrcodeLog.removeMainThread(cbB);
            QrcodeLog.addMainThread(cbB);
            proceed2.countDown();

            assertTrue(emitted2.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "runtime emitted2");
            Handler.drainPending();

            assertNoErrors(null, errors);
            assertTrue(eventsA.isEmpty(), "removed cbA dropped queued event1");
            assertEquals(1, eventsB.size(), "re-added cbB received only event2");
            assertEquals(2, eventsC.size(), "remaining cbC received event1 and event2");

            proceed3.countDown();
            joinBounded(bg, "main-handler-runtime-emitter");
            assertNoErrors(null, errors);

            QrcodeLog.clearMainThread();
            Handler.drainPending();
            assertTrue(eventsA.isEmpty(), "cbA stays empty after clearMainThread");
            assertEquals(1, eventsB.size(), "cbB dropped queued event3 on clearMainThread");
            assertEquals(2, eventsC.size(), "cbC dropped queued event3 on clearMainThread");
        }

        // 2. QrcodeLogger main-thread queue cancellation on removeMainThread, remove+re-add, partial unsubscribe, and logger.close().
        {
            CopyOnWriteArrayList<QrcodeLogEvent> eventsA = new CopyOnWriteArrayList<>();
            CopyOnWriteArrayList<QrcodeLogEvent> eventsB = new CopyOnWriteArrayList<>();
            CopyOnWriteArrayList<QrcodeLogEvent> eventsC = new CopyOnWriteArrayList<>();
            QrcodeLogCallback cbA = eventsA::add;
            QrcodeLogCallback cbB = eventsB::add;
            QrcodeLogCallback cbC = eventsC::add;

            QrcodeLogger logger = new QrcodeLogger(LogLevel.WARN);
            try (QrcodeDetector detector = new QrcodeDetector(new QrcodeDetectorOptions(logger, false))) {
                logger.addMainThread(cbA);
                logger.addMainThread(cbB);
                logger.addMainThread(cbC);

                CountDownLatch emitted1 = new CountDownLatch(1);
                CountDownLatch proceed2 = new CountDownLatch(1);
                CountDownLatch emitted2 = new CountDownLatch(1);
                CountDownLatch proceed3 = new CountDownLatch(1);
                ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();

                Thread bg = new Thread(() -> {
                    try {
                        detector.detectQRCodeSync(new byte[]{1, 2, 3});
                        emitted1.countDown();
                        if (!proceed2.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                            errors.add(new AssertionError("Timed out waiting for logger proceed2"));
                            return;
                        }
                        detector.detectQRCodeSync(new byte[]{4, 5, 6});
                        emitted2.countDown();
                        if (!proceed3.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                            errors.add(new AssertionError("Timed out waiting for logger proceed3"));
                            return;
                        }
                        detector.detectQRCodeSync(new byte[]{7, 8, 9});
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }, "main-handler-logger-emitter");
                bg.start();

                assertTrue(emitted1.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "logger emitted1");
                logger.removeMainThread(cbA);
                logger.removeMainThread(cbB);
                logger.addMainThread(cbB);
                proceed2.countDown();

                assertTrue(emitted2.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "logger emitted2");
                Handler.drainPending();

                assertNoErrors(null, errors);
                assertTrue(eventsA.isEmpty(), "logger removed cbA dropped event1");
                assertEquals(1, eventsB.size(), "logger re-added cbB received only event2");
                assertEquals(2, eventsC.size(), "logger remaining cbC received event1 and event2");

                proceed3.countDown();
                joinBounded(bg, "main-handler-logger-emitter");
                assertNoErrors(null, errors);

                logger.close();
                Handler.drainPending();
                assertTrue(eventsA.isEmpty(), "logger cbA stays empty after close");
                assertEquals(1, eventsB.size(), "logger cbB dropped queued event3 on close");
                assertEquals(2, eventsC.size(), "logger cbC dropped queued event3 on close");
            } finally {
                logger.close();
            }
        }
    }

    private static void testByteBufferZeroCopyPixels() {
        try (QrcodeDetector detector = new QrcodeDetector()) {
            ByteBuffer gray = directBuffer(HELLO_GRAY_PIXELS);
            byte[] grayBefore = snapshot(gray);
            assertHello(detector.detectQRCodeSync(gray, QrcodeDetector.PixelFormat.GRAY,
                    HELLO_SIDE, HELLO_SIDE), "contiguous GRAY ByteBuffer");
            assertBufferUnchanged(gray, grayBefore, 0, HELLO_GRAY_PIXELS.length,
                    "contiguous GRAY ByteBuffer");

            int grayStride = HELLO_SIDE + 64;
            ByteBuffer padded = directPadded(HELLO_GRAY_PIXELS, HELLO_SIDE, HELLO_SIDE, 1, grayStride);
            byte[] paddedBefore = snapshot(padded);
            assertHello(detector.detectQRCodeSync(padded, QrcodeDetector.PixelFormat.GRAY,
                    HELLO_SIDE, HELLO_SIDE, grayStride), "padded GRAY ByteBuffer");
            assertBufferUnchanged(padded, paddedBefore, 0, grayStride * HELLO_SIDE, "padded GRAY ByteBuffer");

            ByteBuffer rgba = directBuffer(HELLO_RGBA_PIXELS);
            byte[] rgbaBefore = snapshot(rgba);
            assertHello(detector.detectQRCodeSync(rgba, QrcodeDetector.PixelFormat.RGBA,
                    HELLO_SIDE, HELLO_SIDE), "RGBA ByteBuffer");
            assertBufferUnchanged(rgba, rgbaBefore, 0, HELLO_RGBA_PIXELS.length, "RGBA ByteBuffer");

            int prefix = 37;
            ByteBuffer window = ByteBuffer.allocateDirect(prefix + HELLO_GRAY_PIXELS.length + 11);
            fill(window, (byte) 0xA5);
            window.position(prefix);
            window.put(HELLO_GRAY_PIXELS);
            window.limit(prefix + HELLO_GRAY_PIXELS.length);
            window.position(prefix);
            byte[] windowBefore = snapshot(window);
            assertHello(detector.detectQRCodeSync(window, QrcodeDetector.PixelFormat.GRAY,
                    HELLO_SIDE, HELLO_SIDE), "offset/limit GRAY ByteBuffer");
            assertBufferUnchanged(window, windowBefore, prefix, prefix + HELLO_GRAY_PIXELS.length,
                    "offset/limit GRAY ByteBuffer");

            ByteBuffer base = ByteBuffer.allocateDirect(prefix + HELLO_GRAY_PIXELS.length + 5);
            fill(base, (byte) 0x5A);
            base.position(prefix);
            base.put(HELLO_GRAY_PIXELS);
            base.limit(prefix + HELLO_GRAY_PIXELS.length);
            base.position(prefix);
            byte[] baseBefore = snapshot(base);
            ByteBuffer slice = base.slice();
            byte[] sliceBefore = snapshot(slice);
            assertHello(detector.detectQRCodeSync(slice, QrcodeDetector.PixelFormat.GRAY,
                    HELLO_SIDE, HELLO_SIDE), "sliced GRAY ByteBuffer");
            assertBufferUnchanged(slice, sliceBefore, 0, slice.capacity(), "sliced GRAY ByteBuffer");
            assertBufferUnchanged(base, baseBefore, prefix, prefix + HELLO_GRAY_PIXELS.length,
                    "sliced GRAY ByteBuffer backing");

            ByteBuffer readOnly = directBuffer(HELLO_GRAY_PIXELS).asReadOnlyBuffer();
            byte[] readOnlyBefore = snapshot(readOnly);
            assertHello(detector.detectQRCodeSync(readOnly, QrcodeDetector.PixelFormat.GRAY,
                    HELLO_SIDE, HELLO_SIDE), "read-only GRAY ByteBuffer");
            assertBufferUnchanged(readOnly, readOnlyBefore, 0, HELLO_GRAY_PIXELS.length,
                    "read-only GRAY ByteBuffer");
        }
    }

    private static void testByteBufferValidationAndOwnership() throws Exception {
        try (QrcodeDetector detector = new QrcodeDetector()) {
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync((ByteBuffer) null, QrcodeDetector.PixelFormat.GRAY,
                            HELLO_SIDE, HELLO_SIDE), "null ByteBuffer");
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(directBuffer(HELLO_GRAY_PIXELS), null,
                            HELLO_SIDE, HELLO_SIDE), "null PixelFormat");

            ByteBuffer heap = ByteBuffer.allocate(HELLO_GRAY_PIXELS.length);
            heap.put(HELLO_GRAY_PIXELS);
            heap.flip();
            byte[] heapBefore = snapshot(heap);
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(heap, QrcodeDetector.PixelFormat.GRAY,
                            HELLO_SIDE, HELLO_SIDE), "heap ByteBuffer");
            assertBufferUnchanged(heap, heapBefore, 0, HELLO_GRAY_PIXELS.length, "heap ByteBuffer");

            ByteBuffer truncated = ByteBuffer.allocateDirect(HELLO_GRAY_PIXELS.length - 1);
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(truncated, QrcodeDetector.PixelFormat.GRAY,
                            HELLO_SIDE, HELLO_SIDE), "truncated ByteBuffer");

            ByteBuffer exhausted = ByteBuffer.allocateDirect(HELLO_GRAY_PIXELS.length);
            exhausted.position(exhausted.capacity());
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(exhausted, QrcodeDetector.PixelFormat.GRAY,
                            HELLO_SIDE, HELLO_SIDE), "exhausted ByteBuffer");

            ByteBuffer gray = directBuffer(HELLO_GRAY_PIXELS);
            byte[] grayBefore = snapshot(gray);
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(gray, QrcodeDetector.PixelFormat.GRAY,
                            HELLO_SIDE, HELLO_SIDE, HELLO_SIDE - 1), "stride below row bytes");
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(gray, QrcodeDetector.PixelFormat.GRAY,
                            HELLO_SIDE, HELLO_SIDE, -8), "negative stride");
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(gray, QrcodeDetector.PixelFormat.GRAY,
                            0, HELLO_SIDE), "zero width");
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(gray, QrcodeDetector.PixelFormat.GRAY,
                            HELLO_SIDE, -1), "negative height");
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(gray, QrcodeDetector.PixelFormat.GRAY,
                            HELLO_SIDE, HELLO_SIDE, HELLO_SIDE + 64), "stride exceeds packed buffer");
            assertBufferUnchanged(gray, grayBefore, 0, HELLO_GRAY_PIXELS.length,
                    "validated GRAY ByteBuffer");
        }

        QrcodeDetector closed = new QrcodeDetector();
        closed.close();
        ByteBuffer closedBuffer = directBuffer(HELLO_GRAY_PIXELS);
        byte[] closedBefore = snapshot(closedBuffer);
        assertError(QrcodeErrorCode.ERROR_INVALID_HANDLE,
                closed.detectQRCodeSync(closedBuffer, QrcodeDetector.PixelFormat.GRAY,
                        HELLO_SIDE, HELLO_SIDE), "closed detector ByteBuffer");
        assertBufferUnchanged(closedBuffer, closedBefore, 0, HELLO_GRAY_PIXELS.length,
                "closed detector ByteBuffer");

        QrcodeDetector detector = new QrcodeDetector();
        try {
            int stride = HELLO_SIDE + 64;
            ByteBuffer source = directPadded(HELLO_GRAY_PIXELS, HELLO_SIDE, HELLO_SIDE, 1, stride);
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<QrcodeResults> copied = new AtomicReference<>();
            detector.detectQRCode(source, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE,
                    stride, QrcodeDetector.InputOwnership.COPY, results -> {
                        copied.set(results);
                        latch.countDown();
                    });
            assertEquals(0, source.position(), "COPY submission position");
            assertEquals(stride * HELLO_SIDE, source.limit(), "COPY submission limit");
            fill(source, (byte) 0x00);
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "COPY callback completed");
            assertHello(copied.get(), "COPY mutation safety");

            int borrowPrefix = 19;
            ByteBuffer borrowed = ByteBuffer.allocateDirect(borrowPrefix + HELLO_GRAY_PIXELS.length);
            fill(borrowed, (byte) 0x00);
            borrowed.position(borrowPrefix);
            borrowed.put(HELLO_GRAY_PIXELS);
            borrowed.limit(borrowPrefix + HELLO_GRAY_PIXELS.length);
            borrowed.position(borrowPrefix);
            CountDownLatch borrowLatch = new CountDownLatch(1);
            AtomicReference<QrcodeResults> borrowedResult = new AtomicReference<>();
            detector.detectQRCode(borrowed, QrcodeDetector.PixelFormat.GRAY, HELLO_SIDE, HELLO_SIDE,
                    0, QrcodeDetector.InputOwnership.BORROW, results -> {
                        borrowedResult.set(results);
                        borrowLatch.countDown();
                    });
            assertEquals(borrowPrefix, borrowed.position(), "BORROW submission position");
            assertEquals(borrowPrefix + HELLO_GRAY_PIXELS.length, borrowed.limit(),
                    "BORROW submission limit");
            borrowed.position(0);
            borrowed.limit(0);
            assertTrue(borrowLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "BORROW callback completed");
            assertHello(borrowedResult.get(), "BORROW frozen view");
        } finally {
            detector.close();
        }

        QrcodeDetector closedCopy = new QrcodeDetector();
        closedCopy.close();
        CountDownLatch closedLatch = new CountDownLatch(1);
        AtomicReference<QrcodeResults> closedResult = new AtomicReference<>();
        closedCopy.detectQRCode(directBuffer(HELLO_GRAY_PIXELS), QrcodeDetector.PixelFormat.GRAY,
                HELLO_SIDE, HELLO_SIDE, 0, QrcodeDetector.InputOwnership.COPY, results -> {
                    closedResult.set(results);
                    closedLatch.countDown();
                });
        assertTrue(closedLatch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "closed COPY callback completed");
        assertError(QrcodeErrorCode.ERROR_INVALID_HANDLE, closedResult.get(), "closed COPY fail-closed");
    }

    private static void assertRegion(QrcodeResults reference, QrcodeResults actual, String text) {
        assertEquals(QrcodeErrorCode.OK, actual.errorCode, "region decode");
        assertEquals(1, actual.qrcodeResults.length, "exclude the other QR");
        QrcodeResults.QrcodeResult match = actual.qrcodeResults[0];
        assertEquals(text, match.text, "region payload");
        QrcodeResults.ResultPoint[] points = Arrays.stream(reference.qrcodeResults)
                .filter(r -> text.equals(r.text)).findFirst().orElseThrow().resultPoints;
        assertEquals("HELLO".equals(text) ? 3 : 4, points.length, "reference localization");
        assertEquals(points.length, match.resultPoints.length, "region localization");
        for (int i = 0; i < points.length; i++) {
            assertTrue(Math.abs(points[i].x - match.resultPoints[i].x) <= 2
                    && Math.abs(points[i].y - match.resultPoints[i].y) <= 2,
                    "full-image coordinates for " + text + " point " + i);
        }
    }

    private static void testRoiPixelBitmapAndFrameProcessor() throws Exception {
        final int width = 640, height = 360, stride = width + 9;
        final String v2 = "ZZT-QRCODE-V2-TEST-001";
        QrcodeRegion left = new QrcodeRegion(20, 20, HELLO_SIDE, HELLO_SIDE);
        QrcodeRegion right = new QrcodeRegion(340, 70, 264, 264);
        QrcodeDetector.PixelFormat gray = QrcodeDetector.PixelFormat.GRAY;
        byte[] canvas = new byte[(height - 1) * stride + width];
        Arrays.fill(canvas, (byte) 255);
        for (QrcodeRegion r : new QrcodeRegion[]{left, right}) {
            byte[] code = r == left ? HELLO_GRAY_PIXELS : renderGrayQrPixels(QR_V2, QR_MODULE_SIZE, QR_QUIET_ZONE);
            for (int i = 0; i < r.height; i++) {
                System.arraycopy(code, i * r.width, canvas, (r.y + i) * stride + r.x, r.width);
            }
        }
        try (QrcodeDetector detector = new QrcodeDetector()) {
            QrcodeResults full = detector.detectQRCodeSync(canvas, gray, width, height, stride);
            assertEquals(QrcodeErrorCode.OK, full.errorCode, "reference decode");
            assertEquals(2, full.qrcodeResults.length, "reference canvas");
            assertRegion(full, detector.detectQRCodeSync(canvas, gray, width, height, stride, left), "HELLO");
            ByteBuffer plane = ByteBuffer.allocateDirect(canvas.length + 37);
            plane.position(21).put(canvas).limit(21 + canvas.length).position(21);
            for (ByteBuffer view : new ByteBuffer[]{plane, plane.slice(), plane.asReadOnlyBuffer()}) {
                int position = view.position(), limit = view.limit();
                byte[] before = snapshot(view);
                assertRegion(full, detector.detectQRCodeSync(view, gray, width, height, stride, right), v2);
                assertBufferUnchanged(view, before, position, limit, "region plane");
            }
            // Even a small ROI at the start must not authorize a truncated parent frame.
            assertEquals(0L, NativeLib.detectAndDecodePixelsRoi(0L, plane, 0, width, height, stride,
                    21, canvas.length - 1, left.x, left.y, left.width, left.height), "short JNI window");
            assertEquals(QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue(), NativeLib.getLastError(),
                    "parent bounds checked before detector handle");

            byte[] rgba = new byte[width * height * 4];
            for (int i = 0; i < width * height; i++) {
                byte v = canvas[i / width * stride + i % width];
                rgba[i * 4] = rgba[i * 4 + 1] = rgba[i * 4 + 2] = v;
                rgba[i * 4 + 3] = (byte) 255;
            }
            FakeBitmap argb = FakeBitmap.argb8888(rgba, width, height, width * 4 + 16);
            FakeBitmap rgb565 = FakeBitmap.rgb565(rgba, width, height);
            assertRegion(full, detector.detectQRCodeSync(argb, right), v2);
            assertRegion(full, detector.detectQRCodeSync(rgb565, right), v2);
            assertEquals(1, argb.copyPixelsCalls, "padded pixel copy");
            assertEquals(right.width * right.height, rgb565.lastGetPixels.length, "only selected ARGB pixels");

            for (QrcodeDetector.InputOwnership ownership : QrcodeDetector.InputOwnership.values()) {
                CompletableFuture<QrcodeResults> decoded = new CompletableFuture<>();
                detector.detectQRCode(plane.asReadOnlyBuffer(), gray, width, height, stride, right, ownership,
                        decoded::complete);
                assertRegion(full, decoded.get(TIMEOUT_SECONDS, TimeUnit.SECONDS), v2);
            }

            // Hold A's release while the worker is busy. At delivery it may already be idle.
            CountDownLatch first = new CountDownLatch(1), resume = new CountDownLatch(1);
            CountDownLatch delivered = new CountDownLatch(2);
            List<QrcodeResults> results = new CopyOnWriteArrayList<>();
            AtomicInteger released = new AtomicInteger();
            QrcodeFrameProcessorOptions options = new QrcodeFrameProcessorOptions(
                    QrcodeFrameBackpressureStrategy.KEEP_LATEST);
            Runnable releaseFirst = () -> {
                released.incrementAndGet();
                first.countDown();
                try {
                    if (!resume.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) throw new AssertionError("resume timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            };
            try (QrcodeFrameProcessor frames = new QrcodeFrameProcessor(detector, options, result -> {
                results.add(result);
                delivered.countDown();
            })) {
                try {
                    assertEquals(QrcodeFrameSubmitResult.ACCEPTED, frames.submit(canvas, gray, width, height,
                            stride, left, QrcodeDetector.InputOwnership.BORROW, releaseFirst), "frame A");
                    assertTrue(first.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "first frame timeout");
                    assertEquals(1, released.get(), "return A before delivery");
                    assertEquals(QrcodeFrameSubmitResult.ACCEPTED, frames.submit(canvas, gray, width, height,
                            stride, new QrcodeRegion(270, 10, 50, 50), QrcodeDetector.InputOwnership.BORROW,
                            released::incrementAndGet), "frame B");
                    assertEquals(QrcodeFrameSubmitResult.ACCEPTED, frames.submit(plane, gray, width, height,
                            stride, right, QrcodeDetector.InputOwnership.COPY, released::incrementAndGet), "frame C");
                    assertEquals(3, released.get(), "replace B and return copied C before submit returns");
                    assertEquals(1L, frames.getStats().getReplacedFrames(), "B was replaced while A was active");
                    plane.clear();
                    fill(plane, (byte) 0);
                } finally {
                    resume.countDown();
                }
                assertTrue(delivered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "missing ROI deliveries");
                assertEquals(2, results.size(), "only A and C delivered");
                assertRegion(full, results.get(0), "HELLO");
                assertRegion(full, results.get(1), v2);
            }
            assertEquals(3, released.get(), "each release ran once");
        }
    }

    private static void testHostBitmapFallback() {
        try (QrcodeDetector detector = new QrcodeDetector()) {
            FakeBitmap alpha = FakeBitmap.alpha8(HELLO_GRAY_PIXELS, HELLO_SIDE, HELLO_SIDE);
            assertHello(detector.detectQRCodeSync(alpha), "ALPHA_8 bitmap");
            assertEquals(1, alpha.copyPixelsCalls, "ALPHA_8 copyPixelsToBuffer calls");
            assertEquals(0, alpha.getPixelsCalls, "ALPHA_8 getPixels calls");
            assertBytesEqual(HELLO_GRAY_PIXELS, alpha.lastCopiedBytes, "ALPHA_8 copied bytes");

            int argbRowBytes = HELLO_SIDE * 4 + 24;
            FakeBitmap argb = FakeBitmap.argb8888(HELLO_RGBA_PIXELS, HELLO_SIDE, HELLO_SIDE, argbRowBytes);
            assertHello(detector.detectQRCodeSync(argb), "ARGB_8888 bitmap");
            assertEquals(1, argb.copyPixelsCalls, "ARGB_8888 copyPixelsToBuffer calls");
            assertEquals(0, argb.getPixelsCalls, "ARGB_8888 getPixels calls");
            assertBytesEqual(argb.bytes, argb.lastCopiedBytes, "ARGB_8888 copied bytes");

            FakeBitmap rgb565 = FakeBitmap.rgb565(HELLO_RGBA_PIXELS, HELLO_SIDE, HELLO_SIDE);
            assertHello(detector.detectQRCodeSync(rgb565), "RGB_565 bitmap");
            assertEquals(0, rgb565.copyPixelsCalls, "RGB_565 copyPixelsToBuffer calls");
            assertEquals(1, rgb565.getPixelsCalls, "RGB_565 getPixels calls");
            assertIntsEqual(rgb565.argb, rgb565.lastGetPixels, "RGB_565 getPixels values");

            FakeBitmap hardware = FakeBitmap.hardware(HELLO_SIDE, HELLO_SIDE);
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(hardware), "HARDWARE bitmap");
            assertEquals(0, hardware.copyPixelsCalls, "HARDWARE copyPixelsToBuffer calls");
            assertEquals(0, hardware.getPixelsCalls, "HARDWARE getPixels calls");

            FakeBitmap recycled = FakeBitmap.recycled();
            assertError(QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(recycled), "recycled bitmap");
            assertEquals(0, recycled.copyPixelsCalls, "recycled copyPixelsToBuffer calls");
            assertEquals(0, recycled.getPixelsCalls, "recycled getPixels calls");
        }
    }

    private static byte[] renderGrayQrPixels(String[] matrix, int moduleSize, int quietZone) {
        int dim = matrix.length;
        int side = (dim + 2 * quietZone) * moduleSize;
        byte[] buffer = new byte[side * side];
        for (int y = 0; y < side; y++) {
            int my = y / moduleSize - quietZone;
            int rowOffset = y * side;
            for (int x = 0; x < side; x++) {
                int mx = x / moduleSize - quietZone;
                boolean black = mx >= 0 && mx < dim && my >= 0 && my < dim && matrix[my].charAt(mx) == '#';
                buffer[rowOffset + x] = black ? (byte) 0 : (byte) 0xFF;
            }
        }
        return buffer;
    }

    private static byte[] renderRgbaQrPixels(String[] matrix, int moduleSize, int quietZone) {
        int dim = matrix.length;
        int side = (dim + 2 * quietZone) * moduleSize;
        byte[] buffer = new byte[side * side * 4];
        for (int y = 0; y < side; y++) {
            int my = y / moduleSize - quietZone;
            for (int x = 0; x < side; x++) {
                int mx = x / moduleSize - quietZone;
                boolean black = mx >= 0 && mx < dim && my >= 0 && my < dim && matrix[my].charAt(mx) == '#';
                int index = (y * side + x) * 4;
                byte value = black ? (byte) 0 : (byte) 0xFF;
                buffer[index] = value;
                buffer[index + 1] = value;
                buffer[index + 2] = value;
                buffer[index + 3] = (byte) 0xFF;
            }
        }
        return buffer;
    }

    private static ByteBuffer directBuffer(byte[] packed) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(packed.length);
        buffer.put(packed);
        buffer.clear();
        return buffer;
    }

    private static ByteBuffer directPadded(byte[] packed, int width, int height, int bytesPerPixel, int stride) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(stride * height);
        int packedRowBytes = width * bytesPerPixel;
        for (int row = 0; row < height; row++) {
            buffer.position(row * stride);
            buffer.put(packed, row * packedRowBytes, packedRowBytes);
        }
        buffer.clear();
        return buffer;
    }

    private static void fill(ByteBuffer buffer, byte value) {
        for (int i = 0; i < buffer.capacity(); i++) {
            buffer.put(i, value);
        }
    }

    private static byte[] snapshot(ByteBuffer buffer) {
        ByteBuffer copy = buffer.duplicate();
        copy.clear();
        byte[] bytes = new byte[copy.remaining()];
        copy.get(bytes);
        return bytes;
    }

    private static void assertHello(QrcodeResults results, String message) {
        assertNotNull(results, message + " results");
        assertEquals(QrcodeErrorCode.OK, results.errorCode, message + " errorCode");
        assertNotNull(results.qrcodeResults, message + " result array");
        assertEquals(1, results.qrcodeResults.length, message + " result count");
        assertEquals("HELLO", results.qrcodeResults[0].text, message + " text");
    }

    private static void assertError(QrcodeErrorCode expected, QrcodeResults results, String message) {
        assertNotNull(results, message + " results");
        assertEquals(expected, results.errorCode, message + " errorCode");
    }

    private static void assertBufferUnchanged(ByteBuffer buffer, byte[] expected, int expectedPosition,
                                              int expectedLimit, String message) {
        assertEquals(expectedPosition, buffer.position(), message + " position");
        assertEquals(expectedLimit, buffer.limit(), message + " limit");
        assertBytesEqual(expected, snapshot(buffer), message + " contents");
    }

    private static void assertBytesEqual(byte[] expected, byte[] actual, String message) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError(message + ": byte arrays differ");
        }
    }

    private static void assertIntsEqual(int[] expected, int[] actual, String message) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError(message + ": int arrays differ");
        }
    }

    private static final class FakeBitmap extends Bitmap {
        private final Bitmap.Config config;
        private final int width;
        private final int height;
        private final int rowBytes;
        private final boolean recycled;
        private final byte[] bytes;
        private final int[] argb;

        private int copyPixelsCalls;
        private int getPixelsCalls;
        private byte[] lastCopiedBytes;
        private int[] lastGetPixels;

        private FakeBitmap(Bitmap.Config config, int width, int height, int rowBytes, boolean recycled,
                           byte[] bytes, int[] argb) {
            this.config = config;
            this.width = width;
            this.height = height;
            this.rowBytes = rowBytes;
            this.recycled = recycled;
            this.bytes = bytes;
            this.argb = argb;
        }

        private static FakeBitmap alpha8(byte[] gray, int width, int height) {
            return new FakeBitmap(Bitmap.Config.ALPHA_8, width, height, width, false, gray.clone(), null);
        }

        private static FakeBitmap argb8888(byte[] rgba, int width, int height, int rowBytes) {
            byte[] backing = new byte[rowBytes * height];
            int packedRowBytes = width * 4;
            for (int row = 0; row < height; row++) {
                System.arraycopy(rgba, row * packedRowBytes, backing, row * rowBytes, packedRowBytes);
            }
            return new FakeBitmap(Bitmap.Config.ARGB_8888, width, height, rowBytes, false, backing, null);
        }

        private static FakeBitmap rgb565(byte[] rgba, int width, int height) {
            int[] argb = new int[width * height];
            for (int i = 0; i < argb.length; i++) {
                int r5 = ((rgba[i * 4] & 0xFF) >> 3) & 0x1F;
                int g6 = ((rgba[i * 4 + 1] & 0xFF) >> 2) & 0x3F;
                int b5 = ((rgba[i * 4 + 2] & 0xFF) >> 3) & 0x1F;
                argb[i] = 0xFF000000
                        | (((r5 << 3) | (r5 >> 2)) << 16)
                        | (((g6 << 2) | (g6 >> 4)) << 8)
                        | ((b5 << 3) | (b5 >> 2));
            }
            return new FakeBitmap(Bitmap.Config.RGB_565, width, height, width * 2, false, null, argb);
        }

        private static FakeBitmap hardware(int width, int height) {
            return new FakeBitmap(Bitmap.Config.HARDWARE, width, height, width * 4, false, null, null);
        }

        private static FakeBitmap recycled() {
            return new FakeBitmap(Bitmap.Config.ARGB_8888, 1, 1, 4, true, null, null);
        }

        @Override
        public boolean isRecycled() {
            return recycled;
        }

        @Override
        public int getWidth() {
            return width;
        }

        @Override
        public int getHeight() {
            return height;
        }

        @Override
        public Bitmap.Config getConfig() {
            return config;
        }

        @Override
        public int getByteCount() {
            return rowBytes * height;
        }

        @Override
        public int getRowBytes() {
            return rowBytes;
        }

        @Override
        public void copyPixelsToBuffer(Buffer dst) {
            copyPixelsCalls++;
            if (!(dst instanceof ByteBuffer) || bytes == null) {
                throw new IllegalStateException("unexpected copyPixelsToBuffer call");
            }
            ByteBuffer target = (ByteBuffer) dst;
            if (target.remaining() < bytes.length) {
                throw new IllegalArgumentException("destination too small");
            }
            target.put(bytes);
            lastCopiedBytes = bytes.clone();
        }

        @Override
        public void getPixels(int[] pixels, int offset, int stride, int x, int y, int width, int height) {
            getPixelsCalls++;
            if (argb == null) {
                throw new IllegalStateException("unexpected getPixels call");
            }
            for (int row = 0; row < height; row++) {
                for (int col = 0; col < width; col++) {
                    pixels[offset + row * stride + col] = argb[(y + row) * this.width + (x + col)];
                }
            }
            lastGetPixels = pixels.clone();
        }
    }

    private static QrcodeLogEvent findEvent(List<QrcodeLogEvent> events, LogLevel level, String operation) {
        for (QrcodeLogEvent event : events) {
            if (event.getLevel() == level && Objects.equals(event.getOperation(), operation)) {
                return event;
            }
        }
        return null;
    }

    private static List<QrcodeLogEvent> findEvents(List<QrcodeLogEvent> events, LogLevel level, String operation) {
        List<QrcodeLogEvent> matched = new ArrayList<>();
        for (QrcodeLogEvent event : events) {
            if (event.getLevel() == level && Objects.equals(event.getOperation(), operation)) {
                matched.add(event);
            }
        }
        return matched;
    }

    private static boolean hasEvent(List<QrcodeLogEvent> events, long detectorId, LogLevel level, String operation) {
        for (QrcodeLogEvent event : events) {
            if (event.getDetectorId() == detectorId
                    && event.getLevel() == level
                    && Objects.equals(event.getOperation(), operation)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyEventWithDetectorId(List<QrcodeLogEvent> events, long detectorId) {
        for (QrcodeLogEvent event : events) {
            if (event.getDetectorId() == detectorId) {
                return true;
            }
        }
        return false;
    }

    private static void joinBounded(Thread thread, String name) throws InterruptedException {
        thread.join(JOIN_TIMEOUT_MS);
        if (thread.isAlive()) {
            thread.interrupt();
            throw new AssertionError("Timed out joining thread: " + name);
        }
    }

    private static void assertNoErrors(ConcurrentLinkedQueue<String> callbackErrors, ConcurrentLinkedQueue<Throwable> threadErrors) {
        if (callbackErrors != null && !callbackErrors.isEmpty()) {
            throw new AssertionError("Callback error: " + callbackErrors.peek());
        }
        if (threadErrors != null && !threadErrors.isEmpty()) {
            Throwable first = threadErrors.peek();
            if (first instanceof RuntimeException) {
                throw (RuntimeException) first;
            }
            if (first instanceof Error) {
                throw (Error) first;
            }
            throw new AssertionError("Thread failure", first);
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertNotNull(Object value, String message) {
        if (value == null) {
            throw new AssertionError(message + ": expected non-null");
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    private static void assertEquals(int expected, int actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    private static void assertEquals(long expected, long actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }
}
