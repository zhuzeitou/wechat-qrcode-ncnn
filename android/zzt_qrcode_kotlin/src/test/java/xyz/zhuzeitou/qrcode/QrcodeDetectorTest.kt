package xyz.zhuzeitou.qrcode

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class QrcodeDetectorTest {

    private class FakeNativeBridge(
        private val initialDetectorHandle: Long = 101L,
        initialErrorCode: Int = QrcodeResults.QrcodeErrorCode.OK.value
    ) : NativeBridge {
        val releasedDetectors = CopyOnWriteArrayList<Long>()
        val releasedResults = CopyOnWriteArrayList<Long>()
        val decodeCallCount = AtomicInteger(0)
        val logs = CopyOnWriteArrayList<Pair<LogLevel, String>>()

        var nextResultHandle = AtomicLong(1000L)
        var onDetectPath: (Long, String) -> Long = { _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectData: (Long, ByteArray) -> Long = { _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectPixelsByte: (Long, ByteArray, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectPixelsInt: (Long, IntArray, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }

        var lastErrorCode: Int = initialErrorCode
        var onGetResultSize: (Long) -> Int = { 0 }
        var onGetResultText: (Long, Int) -> String? = { _, _ -> "" }
        var onGetResultPoints: (Long, Int) -> Array<FloatArray>? = { _, _ -> emptyArray() }

        override fun createDetector(): Long = initialDetectorHandle

        override fun releaseDetector(nativeDetector: Long) {
            releasedDetectors.add(nativeDetector)
        }

        override fun detectAndDecodePath(nativeDetector: Long, path: String): Long {
            decodeCallCount.incrementAndGet()
            return onDetectPath(nativeDetector, path)
        }

        override fun detectAndDecodeData(nativeDetector: Long, data: ByteArray): Long {
            decodeCallCount.incrementAndGet()
            return onDetectData(nativeDetector, data)
        }

        override fun detectAndDecodePixels(
            nativeDetector: Long,
            pixels: ByteArray,
            format: Int,
            width: Int,
            height: Int,
            stride: Int
        ): Long {
            decodeCallCount.incrementAndGet()
            return onDetectPixelsByte(nativeDetector, pixels, format, width, height, stride)
        }

        override fun detectAndDecodePixels(
            nativeDetector: Long,
            pixels: IntArray,
            format: Int,
            width: Int,
            height: Int,
            stride: Int
        ): Long {
            decodeCallCount.incrementAndGet()
            return onDetectPixelsInt(nativeDetector, pixels, format, width, height, stride)
        }

        override fun releaseResult(nativeResult: Long) {
            releasedResults.add(nativeResult)
        }

        override fun getResultSize(nativeResult: Long): Int = onGetResultSize(nativeResult)

        override fun getResultText(nativeResult: Long, index: Int): String? =
            onGetResultText(nativeResult, index)

        override fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>? =
            onGetResultPoints(nativeResult, index)

        override fun getLastError(): Int = lastErrorCode

        override fun log(level: LogLevel, message: String) {
            logs.add(level to message)
        }
    }

    @Test
    fun concurrentCloseReleasesNativeDetectorExactlyOnceAndShortCircuitsFurtherCalls() {
        val bridge = FakeNativeBridge(initialDetectorHandle = 42L)
        val detector = QrcodeDetector(bridge)

        val threadCount = 16
        val startGate = CountDownLatch(1)
        val doneGate = CountDownLatch(threadCount)
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            repeat(threadCount) {
                pool.execute {
                    startGate.await()
                    detector.close()
                    doneGate.countDown()
                }
            }
            startGate.countDown()
            assertTrue(doneGate.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }

        assertEquals(listOf(42L), bridge.releasedDetectors)

        val pathResult = detector.detectQRCodeSync("/tmp/a.png")
        val dataResult = detector.detectQRCodeSync(byteArrayOf(1, 2, 3))
        val pixelResult = detector.detectQRCodeSync(
            byteArrayOf(0), QrcodeDetector.PixelFormat.GRAY, 1, 1
        )
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, pathResult.errorCode)
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, dataResult.errorCode)
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, pixelResult.errorCode)
        assertEquals(0, bridge.decodeCallCount.get())
    }

    @Test
    fun detectorCreationErrorsThrowInitializationExceptionAndDoNotReleaseZeroHandle() {
        val cases = listOf(
            QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY.value to
                QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY,
            QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.value to
                QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL,
            -999 to QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN,
            QrcodeResults.QrcodeErrorCode.OK.value to
                QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL
        )
        for ((nativeError, expectedErrorCode) in cases) {
            assertInitializationFailure(
                initialHandle = 0L,
                nativeErrorCode = nativeError,
                expectedErrorCode = expectedErrorCode,
                expectedReleasedHandles = emptyList()
            )
        }
    }

    @Test
    fun detectorCreationErrorWithNonZeroHandleReleasesLeakedHandleOnceBeforeThrowing() {
        assertInitializationFailure(
            initialHandle = 77L,
            nativeErrorCode = QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY.value,
            expectedErrorCode = QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY,
            expectedReleasedHandles = listOf(77L)
        )
    }

    private fun assertInitializationFailure(
        initialHandle: Long,
        nativeErrorCode: Int,
        expectedErrorCode: QrcodeResults.QrcodeErrorCode,
        expectedReleasedHandles: List<Long>
    ) {
        val bridge = FakeNativeBridge(
            initialDetectorHandle = initialHandle,
            initialErrorCode = nativeErrorCode
        )
        try {
            QrcodeDetector(bridge)
            fail("Expected QrcodeInitializationException for handle=$initialHandle error=$nativeErrorCode")
        } catch (e: QrcodeInitializationException) {
            assertTrue(IllegalStateException::class.java.isInstance(e))
            assertEquals(expectedErrorCode, e.errorCode)
            assertTrue(e.message?.contains(expectedErrorCode.name) == true)
        }
        assertEquals(expectedReleasedHandles, bridge.releasedDetectors)
        assertEquals(0, bridge.decodeCallCount.get())
        assertTrue(
            bridge.logs.any { (level, msg) ->
                level == LogLevel.ERROR && msg.contains(expectedErrorCode.name)
            }
        )
    }

    @Test
    fun nullInputsReturnInvalidArgumentWithoutCallingNative() {
        val bridge = FakeNativeBridge()
        val detector = QrcodeDetector(bridge)
        detector.close()

        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
            detector.detectQRCodeSync(null as String?).errorCode
        )
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
            detector.detectQRCodeSync(null as ByteArray?).errorCode
        )
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
            detector.detectQRCodeSync(null as Bitmap?).errorCode
        )
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
            detector.detectQRCodeSync(null, QrcodeDetector.PixelFormat.GRAY, 1, 1).errorCode
        )
        assertEquals(0, bridge.decodeCallCount.get())
    }

    @Test
    fun rawPixelFormatsMatchNativeAbi() {
        val byNativeValue = listOf(
            PixelFormat.GRAY, PixelFormat.RGB, PixelFormat.BGR, PixelFormat.RGBA,
            PixelFormat.BGRA, PixelFormat.ARGB, PixelFormat.ABGR
        )
        val bridge = FakeNativeBridge()
        var received = -1
        bridge.onDetectPixelsByte = { _, _, format, _, _, _ ->
            received = format
            bridge.nextResultHandle.incrementAndGet()
        }
        QrcodeDetector(bridge).use { detector ->
            val pixels = ByteArray(4)
            byNativeValue.forEachIndexed { code, format ->
                assertEquals(code, format.nativeValue)
                detector.detectQRCodeSync(pixels, format, 1, 1)
                assertEquals(code, received)
            }
        }
    }

    @Test
    fun rawPixelsSupportPaddedAndPackedRows() = runBlocking {
        val bridge = FakeNativeBridge()
        val strides = mutableListOf<Int>()
        bridge.onDetectPixelsByte = { _, _, _, width, height, stride ->
            assertEquals(12, width)
            assertEquals(2, height)
            strides.add(stride)
            bridge.nextResultHandle.incrementAndGet()
        }
        val gray = QrcodeDetector.PixelFormat.GRAY
        val pixels = ByteArray(64 + 12)
        val detector = QrcodeDetector(bridge, Executor { it.run() })
        detector.use {
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, it.detectQRCodeSync(pixels, gray, 12, 2, 64).errorCode)
            it.detectQRCodeSync(pixels, gray, 12, 2)
            var result: QrcodeResults? = null
            it.detectQRCode(pixels, gray, 12, 2, 64) { value -> result = value }
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, result?.errorCode)
            it.detectQRCode(pixels, gray, 12, 2) { value -> result = value }
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, it.detectQRCode(pixels, gray, 12, 2, 64).errorCode)
            it.detectQRCode(pixels, gray, 12, 2)
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                it.detectQRCodeSync(null, gray, 12, 2, 64).errorCode)
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
            detector.detectQRCodeSync(pixels, gray, 12, 2, 64).errorCode)
        assertEquals(listOf(64, 0, 64, 0, 64, 0), strides)
    }

    @Test
    fun unexpectedRuntimeExceptionMapsToErrorInternalLogsAndReleasesResult() {
        val bridge = FakeNativeBridge()
        bridge.onGetResultSize = { 1 }
        bridge.onGetResultText = { _, _ -> throw IllegalStateException("corrupt native state") }

        val detector = QrcodeDetector(bridge)
        val res = detector.detectQRCodeSync("/tmp/test.png")

        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, res.errorCode)
        assertNull(res.qrcodeResults)
        assertEquals(listOf(1001L), bridge.releasedResults)
        assertTrue(
            bridge.logs.any { (level, msg) ->
                level == LogLevel.ERROR && msg.contains("IllegalStateException")
            }
        )
    }

    @Test
    fun pendingJniOutOfMemoryErrorPropagatesInSyncAndCoroutineAndReleasesResult() {
        val bridge = FakeNativeBridge()
        bridge.onGetResultSize = { 1 }
        bridge.onGetResultText = { _, _ -> throw OutOfMemoryError("NewString OOM") }

        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val detector = QrcodeDetector(bridge, executor, dispatcher)

            try {
                detector.detectQRCodeSync("/tmp/oom.png")
                fail("Expected OutOfMemoryError from sync call")
            } catch (oom: OutOfMemoryError) {
                assertEquals("NewString OOM", oom.message)
            }
            assertEquals(listOf(1001L), bridge.releasedResults)

            try {
                runBlocking {
                    withTimeout(3000) {
                        detector.detectQRCode("/tmp/oom.png")
                    }
                }
                fail("Expected OutOfMemoryError from suspend call without hanging")
            } catch (oom: OutOfMemoryError) {
                assertEquals("NewString OOM", oom.message)
            }
            assertEquals(listOf(1001L, 1002L), bridge.releasedResults)
        } finally {
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun cancelledQueuedCoroutineSkipsNativeDecode() {
        val bridge = FakeNativeBridge()
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        try {
            executor.execute {
                blockerStarted.countDown()
                releaseBlocker.await(5, TimeUnit.SECONDS)
            }
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))

            val detector = QrcodeDetector(bridge, executor, dispatcher)
            runBlocking {
                val deferred = async(start = CoroutineStart.DEFAULT) {
                    detector.detectQRCode("/tmp/queued.png")
                }
                deferred.cancel()
                releaseBlocker.countDown()
                try {
                    deferred.await()
                    fail("Expected CancellationException")
                } catch (_: CancellationException) {
                    // Expected
                }
            }
            assertEquals(0, bridge.decodeCallCount.get())
        } finally {
            releaseBlocker.countDown()
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun parseResultHandlesValidDataMalformedPointsNegativeSizeAndErrorCodes() {
        val bridge = FakeNativeBridge()
        bridge.onGetResultSize = { 1 }
        bridge.onGetResultText = { _, _ -> "https://example.com" }
        bridge.onGetResultPoints = { _, _ ->
            arrayOf(
                floatArrayOf(10f, 20f),
                floatArrayOf(30f),
                floatArrayOf()
            )
        }

        val detector = QrcodeDetector(bridge)
        val okRes = detector.detectQRCodeSync(byteArrayOf(9, 8, 7))
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, okRes.errorCode)
        val items = okRes.qrcodeResults
        assertNotNull(items)
        assertEquals(1, items!!.size)
        assertEquals("https://example.com", items[0].text)
        assertEquals(3, items[0].resultPoints.size)
        assertEquals(10f, items[0].resultPoints[0].x, 0f)
        assertEquals(20f, items[0].resultPoints[0].y, 0f)
        assertEquals(30f, items[0].resultPoints[1].x, 0f)
        assertEquals(0f, items[0].resultPoints[1].y, 0f)
        assertEquals(0f, items[0].resultPoints[2].x, 0f)
        assertEquals(0f, items[0].resultPoints[2].y, 0f)
        assertEquals(listOf(1001L), bridge.releasedResults)

        bridge.onGetResultSize = { -1 }
        val negRes = detector.detectQRCodeSync(byteArrayOf(9, 8, 7))
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, negRes.errorCode)

        bridge.lastErrorCode = QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED.value
        val errRes = detector.detectQRCodeSync(byteArrayOf(9, 8, 7))
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, errRes.errorCode)
    }

    @Test
    fun asyncCallbackDeliversResultAndMapsRuntimeException() {
        val bridge = FakeNativeBridge()
        bridge.onDetectPath = { _, _ -> throw RuntimeException("boom") }

        val latch = CountDownLatch(1)
        val captured = AtomicReference<QrcodeResults>()
        val detector = QrcodeDetector(bridge, executor = Executor { runnable -> runnable.run() })

        detector.detectQRCode("/tmp/x.png") { res ->
            captured.set(res)
            latch.countDown()
        }

        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, captured.get().errorCode)
    }
}
