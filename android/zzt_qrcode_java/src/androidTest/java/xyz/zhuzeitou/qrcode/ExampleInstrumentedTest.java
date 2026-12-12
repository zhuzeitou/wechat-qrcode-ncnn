package xyz.zhuzeitou.qrcode;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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
}
