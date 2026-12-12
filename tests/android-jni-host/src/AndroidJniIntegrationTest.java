import android.os.Handler;
import android.os.Looper;
import xyz.zhuzeitou.qrcode.LogLevel;
import xyz.zhuzeitou.qrcode.NativeLib;
import xyz.zhuzeitou.qrcode.QrcodeDetector;
import xyz.zhuzeitou.qrcode.QrcodeDetectorOptions;
import xyz.zhuzeitou.qrcode.QrcodeInitializationException;
import xyz.zhuzeitou.qrcode.QrcodeLog;
import xyz.zhuzeitou.qrcode.QrcodeLogCallback;
import xyz.zhuzeitou.qrcode.QrcodeLogEvent;
import xyz.zhuzeitou.qrcode.QrcodeLogger;
import xyz.zhuzeitou.qrcode.QrcodeResults;
import xyz.zhuzeitou.qrcode.QrcodeResults.QrcodeErrorCode;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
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

    private static final int HELLO_SIDE = (QR_V1_HELLO.length + 2 * QR_QUIET_ZONE) * QR_MODULE_SIZE;
    private static final byte[] HELLO_GRAY_PIXELS = renderGrayQrPixels(QR_V1_HELLO, QR_MODULE_SIZE, QR_QUIET_ZONE);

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
