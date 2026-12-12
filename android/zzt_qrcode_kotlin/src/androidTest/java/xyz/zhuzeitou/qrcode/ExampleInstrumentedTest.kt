package xyz.zhuzeitou.qrcode

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
        QrcodeLog.setMinimumLevel(LogLevel.WARN)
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

    @Test
    fun customLoggerIsolatesFromRuntimeAndPropagateOptionDeliversToBoth() {
        val runtimeEvents = CopyOnWriteArrayList<QrcodeLogEvent>()
        val customEvents = CopyOnWriteArrayList<QrcodeLogEvent>()
        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.WARN))
        QrcodeLog.add { runtimeEvents.add(it) }

        QrcodeLogger(LogLevel.INFO).use { logger ->
            logger.add { customEvents.add(it) }

            QrcodeDetector(QrcodeDetectorOptions(logger, propagateToRuntime = false)).use { detector ->
                assertEquals(
                    QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED,
                    detector.detectQRCodeSync(byteArrayOf(1, 2, 3)).errorCode
                )
            }
            assertTrue(runtimeEvents.isEmpty())
            assertEquals(3, customEvents.size)
            val firstId = customEvents[0].detectorId
            assertNotEquals(0L, firstId)
            assertEquals("zzt_qrcode_create_detector_with_options", customEvents[0].operation)
            assertEquals(LogLevel.WARN, customEvents[1].level)
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, customEvents[1].errorCode)
            assertEquals(firstId, customEvents[1].detectorId)
            assertEquals(0L, customEvents[1].resultId)
            assertEquals("zzt_qrcode_release_detector", customEvents[2].operation)
            assertEquals(firstId, customEvents[2].detectorId)

            customEvents.clear()
            QrcodeDetector(QrcodeDetectorOptions(logger, propagateToRuntime = true)).use { detector ->
                assertEquals(
                    QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED,
                    detector.detectQRCodeSync(byteArrayOf(1, 2, 3)).errorCode
                )
            }
            assertEquals(1, runtimeEvents.size)
            assertEquals(LogLevel.WARN, runtimeEvents[0].level)
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, runtimeEvents[0].errorCode)
            assertEquals(3, customEvents.size)
            assertEquals(runtimeEvents[0].detectorId, customEvents[1].detectorId)
            assertNotEquals(firstId, customEvents[0].detectorId)
        }
    }

    @Test
    fun sharedLoggerDistinguishesDetectorsAndCloseNeverFallsBackToRuntime() {
        val runtimeEvents = CopyOnWriteArrayList<QrcodeLogEvent>()
        val customEvents = CopyOnWriteArrayList<QrcodeLogEvent>()
        assertEquals(0, QrcodeLog.setMinimumLevel(LogLevel.VERBOSE))
        QrcodeLog.add { runtimeEvents.add(it) }

        val logger = QrcodeLogger(LogLevel.INFO)
        logger.add { customEvents.add(it) }

        val d1 = QrcodeDetector(QrcodeDetectorOptions(logger))
        val d2 = QrcodeDetector(QrcodeDetectorOptions(logger))
        try {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, d1.detectQRCodeSync(byteArrayOf(1)).errorCode)
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, d2.detectQRCodeSync(byteArrayOf(2)).errorCode)
            val distinctIds = customEvents.map { it.detectorId }.toSet()
            assertEquals(2, distinctIds.size)
            assertTrue(distinctIds.all { it != 0L })
            assertTrue(runtimeEvents.isEmpty())

            logger.close()
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, d1.detectQRCodeSync(byteArrayOf(3)).errorCode)
        } finally {
            d1.close()
            d2.close()
        }
        assertTrue(runtimeEvents.isEmpty())

        try {
            QrcodeDetector(QrcodeDetectorOptions(logger))
            fail("Expected QrcodeInitializationException for closed logger")
        } catch (expected: QrcodeInitializationException) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.errorCode)
        }
        assertTrue(runtimeEvents.isEmpty())
    }

    @Test
    fun reentrantLoggerCloseInsideNativeCallbackDoesNotDeadlock() {
        val logger = QrcodeLogger(LogLevel.INFO)
        val closedInCallback = AtomicBoolean(false)
        val events = CopyOnWriteArrayList<QrcodeLogEvent>()
        logger.add { event ->
            events.add(event)
            if (event.operation == "zzt_qrcode_create_detector_with_options") {
                logger.close()
                closedInCallback.set(true)
            }
        }

        QrcodeDetector(QrcodeDetectorOptions(logger)).use { detector ->
            assertEquals(
                QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED,
                detector.detectQRCodeSync(byteArrayOf(1, 2, 3)).errorCode
            )
        }
        assertTrue(closedInCallback.get())
        assertEquals(1, events.size)
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value, logger.setMinimumLevel(LogLevel.WARN))
        logger.close()
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
    }
}
