package xyz.zhuzeitou.qrcode;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(AndroidJUnit4.class)
public class ExampleInstrumentedTest {
    private static final long TIMEOUT_SECONDS = 10;

    @After
    public void clearLogListeners() {
        QrcodeLog.clear();
        QrcodeLog.clearMainThread();
    }

    @Test
    public void directListenerReceivesInvalidHandleSynchronouslyAndDisables() {
        AtomicInteger callbacks = new AtomicInteger();
        AtomicReference<QrcodeLogEvent> capturedEvent = new AtomicReference<>();
        QrcodeLogCallback callback = event -> {
            capturedEvent.compareAndSet(null, event);
            callbacks.incrementAndGet();
        };

        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN));
        QrcodeLog.add(callback);
        NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
        assertEquals(1, callbacks.get());

        QrcodeLogEvent event = capturedEvent.get();
        assertNotNull(event);
        assertEquals(LogLevel.WARN, event.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, event.getErrorCode());
        assertEquals("zzt_qrcode_detect_and_decode_pixels", event.getOperation());
        assertEquals(0L, event.getDetectorId());
        assertEquals(0L, event.getResultId());

        QrcodeLog.remove(callback);
        NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
        assertEquals(1, callbacks.get());
    }

    @Test
    public void reentrantRemovalDoesNotDeadlockQuiescentDisable() throws Exception {
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch permitReentrantRemoval = new CountDownLatch(1);
        CountDownLatch reentrantRemovalReturned = new CountDownLatch(1);
        CountDownLatch removalStarted = new CountDownLatch(1);
        CountDownLatch emitterFinished = new CountDownLatch(1);
        CountDownLatch removerFinished = new CountDownLatch(1);
        AtomicInteger callbacks = new AtomicInteger();
        AtomicReference<QrcodeLogEvent> capturedEvent = new AtomicReference<>();
        AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
        AtomicReference<QrcodeLogCallback> callbackRef = new AtomicReference<>();

        QrcodeLogCallback callback = event -> {
            capturedEvent.compareAndSet(null, event);
            callbacks.incrementAndGet();
            callbackEntered.countDown();
            try {
                if (!permitReentrantRemoval.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    callbackFailure.compareAndSet(null, new AssertionError("Timed out waiting for reentrant removal"));
                    return;
                }
                QrcodeLog.remove(callbackRef.get());
                reentrantRemovalReturned.countDown();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                callbackFailure.compareAndSet(null, new AssertionError(exception));
            }
        };
        callbackRef.set(callback);

        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN));
        QrcodeLog.add(callback);
        Thread emitter = new Thread(() -> {
            NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
            emitterFinished.countDown();
        });
        emitter.start();
        assertTrue(callbackEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        Thread remover = new Thread(() -> {
            removalStarted.countDown();
            QrcodeLog.remove(callback);
            removerFinished.countDown();
        });
        remover.start();
        assertTrue(removalStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        permitReentrantRemoval.countDown();
        assertTrue(reentrantRemovalReturned.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(emitterFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertTrue(removerFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNull(callbackFailure.get());
        assertEquals(1, callbacks.get());

        QrcodeLogEvent event = capturedEvent.get();
        assertNotNull(event);
        assertEquals(LogLevel.WARN, event.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, event.getErrorCode());
        assertEquals("zzt_qrcode_detect_and_decode_pixels", event.getOperation());
        assertEquals(0L, event.getDetectorId());
        assertEquals(0L, event.getResultId());

        NativeLib.detectAndDecodePixels(0L, new byte[]{0}, 0, 1, 1, 1);
        assertEquals(1, callbacks.get());
    }

    @Test
    public void detectorSpecificLoggerIsolationPropagationSharingAndPostClose() {
        List<QrcodeLogEvent> eventsA = new CopyOnWriteArrayList<>();
        List<QrcodeLogEvent> eventsB = new CopyOnWriteArrayList<>();
        List<QrcodeLogEvent> runtimeEvents = new CopyOnWriteArrayList<>();

        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.INFO));
        QrcodeLog.add(runtimeEvents::add);

        try (QrcodeLogger loggerA = new QrcodeLogger(LogLevel.INFO);
             QrcodeLogger loggerB = new QrcodeLogger(LogLevel.WARN)) {
            loggerA.add(eventsA::add);
            loggerB.add(eventsB::add);

            try (QrcodeDetector detA = new QrcodeDetector(new QrcodeDetectorOptions(loggerA, false));
                 QrcodeDetector detB = new QrcodeDetector(new QrcodeDetectorOptions(loggerA, true))) {
                assertTrue(eventsB.isEmpty());
                assertEquals(2, eventsA.size());

                QrcodeLogEvent createA = eventsA.get(0);
                QrcodeLogEvent createB = eventsA.get(1);
                assertEquals(LogLevel.INFO, createA.getLevel());
                assertEquals("zzt_qrcode_create_detector_with_options", createA.getOperation());
                assertTrue(createA.getMessage().contains("detector created"));
                assertNotEquals(0L, createA.getDetectorId());
                assertEquals(0L, createA.getResultId());

                assertEquals(LogLevel.INFO, createB.getLevel());
                assertNotEquals(0L, createB.getDetectorId());
                assertNotEquals(createA.getDetectorId(), createB.getDetectorId());

                assertTrue(hasEventWithDetectorId(runtimeEvents, createB.getDetectorId()));
                assertFalse(hasEventWithDetectorId(runtimeEvents, createA.getDetectorId()));

                runtimeEvents.clear();
                loggerA.close();
                assertTrue(loggerA.isClosed());

                QrcodeResults res = detA.detectQRCodeSync(new byte[]{1, 2, 3});
                assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, res.errorCode);
                assertFalse(hasEventWithDetectorId(runtimeEvents, createA.getDetectorId()));

                try {
                    new QrcodeDetector(new QrcodeDetectorOptions(loggerA, false));
                    fail("Expected QrcodeInitializationException for closed logger");
                } catch (QrcodeInitializationException expected) {
                    assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.getErrorCode());
                }
            }
        }
    }

    @Test
    public void reentrantLoggerCloseInsideCreateCallbackDoesNotDeadlock() {
        List<QrcodeLogEvent> events = new CopyOnWriteArrayList<>();
        try (QrcodeLogger logger = new QrcodeLogger(LogLevel.INFO)) {
            logger.add(event -> {
                events.add(event);
                logger.close();
            });

            try (QrcodeDetector detector = new QrcodeDetector(new QrcodeDetectorOptions(logger, false))) {
                assertNotNull(detector);
                assertTrue(logger.isClosed());
                assertEquals(1, events.size());
                assertEquals("zzt_qrcode_create_detector_with_options", events.get(0).getOperation());
            }

            try {
                new QrcodeDetector(new QrcodeDetectorOptions(logger, false));
                fail("Expected QrcodeInitializationException for closed logger");
            } catch (QrcodeInitializationException expected) {
                assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.getErrorCode());
            }
        }
    }

    private static boolean hasEventWithDetectorId(List<QrcodeLogEvent> events, long detectorId) {
        for (QrcodeLogEvent event : events) {
            if (event.getDetectorId() == detectorId) {
                return true;
            }
        }
        return false;
    }
}
