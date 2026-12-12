package xyz.zhuzeitou.qrcode

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ExampleInstrumentedTest {
    @After
    fun clearLogListeners() {
        QrcodeLog.clear()
        QrcodeLog.clearMainThread()
    }

    @Test
    fun directListenerReceivesInvalidHandleSynchronouslyAndDisables() {
        val events = CopyOnWriteArrayList<QrcodeLogEvent>()
        val callback = QrcodeLogCallback { event ->
            events.add(event)
        }

        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN))
        QrcodeLog.add(callback)
        NativeLib.detectAndDecodePixels(0L, byteArrayOf(0), 0, 1, 1, 1)
        assertEquals(1, events.size)
        val event = events[0]
        assertEquals(LogLevel.WARN, event.level)
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, event.errorCode)
        assertEquals("zzt_qrcode_detect_and_decode_pixels", event.operation)
        assertEquals(0L, event.detectorId)
        assertEquals(0L, event.resultId)
        assertTrue(event.message.isNotEmpty())

        QrcodeLog.remove(callback)
        NativeLib.detectAndDecodePixels(0L, byteArrayOf(0), 0, 1, 1, 1)
        assertEquals(1, events.size)
    }

    @Test
    fun reentrantRemovalDoesNotDeadlockQuiescentDisable() {
        val callbackEntered = CountDownLatch(1)
        val permitReentrantRemoval = CountDownLatch(1)
        val reentrantRemovalReturned = CountDownLatch(1)
        val removalStarted = CountDownLatch(1)
        val emitterFinished = CountDownLatch(1)
        val removerFinished = CountDownLatch(1)
        val awaitSucceeded = AtomicBoolean(false)
        val callbacks = AtomicInteger()
        val capturedEvent = AtomicReference<QrcodeLogEvent>()
        val callbackRef = AtomicReference<QrcodeLogCallback>()
        val callback = QrcodeLogCallback { event ->
            capturedEvent.compareAndSet(null, event)
            callbacks.incrementAndGet()
            callbackEntered.countDown()
            try {
                if (permitReentrantRemoval.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    awaitSucceeded.set(true)
                    QrcodeLog.remove(callbackRef.get())
                    reentrantRemovalReturned.countDown()
                }
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        callbackRef.set(callback)

        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN))
        QrcodeLog.add(callback)
        val emitter = Thread {
            NativeLib.detectAndDecodePixels(0L, byteArrayOf(0), 0, 1, 1, 1)
            emitterFinished.countDown()
        }
        emitter.start()
        assertTrue(callbackEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        val remover = Thread {
            removalStarted.countDown()
            QrcodeLog.remove(callback)
            removerFinished.countDown()
        }
        remover.start()
        assertTrue(removalStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        permitReentrantRemoval.countDown()
        assertTrue(reentrantRemovalReturned.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertTrue(emitterFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertTrue(removerFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertTrue(awaitSucceeded.get())
        assertEquals(1, callbacks.get())
        val event = capturedEvent.get()
        assertEquals(LogLevel.WARN, event.level)
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, event.errorCode)
        assertEquals("zzt_qrcode_detect_and_decode_pixels", event.operation)
        assertEquals(0L, event.detectorId)
        assertEquals(0L, event.resultId)

        NativeLib.detectAndDecodePixels(0L, byteArrayOf(0), 0, 1, 1, 1)
        assertEquals(1, callbacks.get())
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
