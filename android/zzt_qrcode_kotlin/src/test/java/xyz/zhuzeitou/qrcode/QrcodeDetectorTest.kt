package xyz.zhuzeitou.qrcode

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import xyz.zhuzeitou.qrcode.QrcodeDetector.InputOwnership
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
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
        val logs = CopyOnWriteArrayList<QrcodeLogEvent>()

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

        override fun log(
            level: LogLevel,
            errorCode: QrcodeResults.QrcodeErrorCode,
            operation: String,
            message: String
        ) {
            logs.add(QrcodeLogEvent(level, errorCode, operation, message, 0L, 0L))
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
        assertEquals(3, bridge.logs.size)
        assertEquals(
            listOf("detectQRCodeSync(path)", "detectQRCodeSync(ByteArray)", "detectQRCodeSync(pixels)"),
            bridge.logs.map { it.operation }
        )
        bridge.logs.forEach { event ->
            assertEquals(LogLevel.WARN, event.level)
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, event.errorCode)
            assertEquals(0L, event.detectorId)
            assertEquals(0L, event.resultId)
        }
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
            bridge.logs.any { event ->
                event.level == LogLevel.ERROR &&
                    event.errorCode == expectedErrorCode &&
                    event.operation == "QrcodeDetector.init" &&
                    event.detectorId == 0L &&
                    event.resultId == 0L &&
                    event.message.contains(expectedErrorCode.name)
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
            bridge.logs.any { event ->
                event.level == LogLevel.ERROR &&
                    event.errorCode == QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL &&
                    event.operation == "QrcodeResults.parseResult" &&
                    event.detectorId == 0L &&
                    event.resultId == 0L &&
                    event.message.contains("IllegalStateException")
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
        assertTrue(
            bridge.logs.any { event ->
                event.level == LogLevel.ERROR &&
                    event.errorCode == QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL &&
                    event.operation == "QrcodeResults.parseResult" &&
                    event.detectorId == 0L &&
                    event.resultId == 0L &&
                    event.message.contains("-1")
            }
        )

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

    private fun withBlockedExecutor(
        block: (ExecutorService, ExecutorCoroutineDispatcher, CountDownLatch) -> Unit
    ) {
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
            block(executor, dispatcher, releaseBlocker)
        } finally {
            releaseBlocker.countDown()
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    private fun awaitCallback(submit: (QrcodeDetector.QrcodeCallback) -> Unit): QrcodeResults {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<QrcodeResults>()
        submit(QrcodeDetector.QrcodeCallback { res ->
            ref.set(res)
            latch.countDown()
        })
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        return ref.get()
    }

    // RGB 3x3 (row=9, stride=12), last row omits trailing 3-byte padding -> 12*2 + 9 = 33 bytes.
    private fun makePaddedRgb3x3(): ByteArray = ByteArray(33) { -1 }.apply {
        for (row in 0 until 3) {
            for (col in 0 until 9) {
                this[row * 12 + col] = (row * 9 + col + 1).toByte()
            }
        }
    }

    // RGBA 2x2 (row=8, packed=16) with 8 trailing unused bytes -> 24 bytes.
    private fun makePackedTrailingRgba2x2(): ByteArray = ByteArray(24) { 99 }.apply {
        for (i in 0 until 16) this[i] = (i + 1).toByte()
    }

    @Test
    fun encodedBytesCopySnapshotsBeforeMutationWhileBorrowSeesMutation() {
        withBlockedExecutor { executor, dispatcher, releaseBlocker ->
            val bridge = FakeNativeBridge()
            val seen = CopyOnWriteArrayList<ByteArray>()
            bridge.onDetectData = { _, data ->
                seen.add(data.copyOf())
                bridge.nextResultHandle.incrementAndGet()
            }
            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val borrowDefault = byteArrayOf(1, 2, 3, 4)
            val borrowExplicit = byteArrayOf(5, 6, 7, 8)
            val copyBytes = byteArrayOf(9, 10, 11, 12)
            val done = CountDownLatch(3)
            val results = CopyOnWriteArrayList<QrcodeResults>()
            val cb = QrcodeDetector.QrcodeCallback { res ->
                results.add(res)
                done.countDown()
            }

            detector.detectQRCode(borrowDefault, cb)
            detector.detectQRCode(borrowExplicit, InputOwnership.BORROW, cb)
            detector.detectQRCode(copyBytes, InputOwnership.COPY, cb)
            borrowDefault.fill(99)
            borrowExplicit.fill(99)
            copyBytes.fill(99)

            releaseBlocker.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(3, results.size)
            results.forEach { assertEquals(QrcodeResults.QrcodeErrorCode.OK, it.errorCode) }
            assertEquals(3, seen.size)
            assertArrayEquals(byteArrayOf(99, 99, 99, 99), seen[0])
            assertArrayEquals(byteArrayOf(99, 99, 99, 99), seen[1])
            assertArrayEquals(byteArrayOf(9, 10, 11, 12), seen[2])
        }

        withBlockedExecutor { executor, dispatcher, releaseBlocker ->
            val bridge = FakeNativeBridge()
            val seen = CopyOnWriteArrayList<ByteArray>()
            bridge.onDetectData = { _, data ->
                seen.add(data.copyOf())
                bridge.nextResultHandle.incrementAndGet()
            }
            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val borrowDefault = byteArrayOf(1, 2, 3, 4)
            val borrowExplicit = byteArrayOf(5, 6, 7, 8)
            val copyBytes = byteArrayOf(9, 10, 11, 12)

            runBlocking {
                withTimeout(5000) {
                    val d1 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(borrowDefault)
                    }
                    val d2 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(borrowExplicit, InputOwnership.BORROW)
                    }
                    val d3 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(copyBytes, InputOwnership.COPY)
                    }
                    borrowDefault.fill(0x7F)
                    borrowExplicit.fill(0x7F)
                    copyBytes.fill(0x7F)
                    releaseBlocker.countDown()

                    assertEquals(QrcodeResults.QrcodeErrorCode.OK, d1.await().errorCode)
                    assertEquals(QrcodeResults.QrcodeErrorCode.OK, d2.await().errorCode)
                    assertEquals(QrcodeResults.QrcodeErrorCode.OK, d3.await().errorCode)
                }
            }
            assertEquals(3, seen.size)
            assertArrayEquals(byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F), seen[0])
            assertArrayEquals(byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F), seen[1])
            assertArrayEquals(byteArrayOf(9, 10, 11, 12), seen[2])
        }
    }

    @Test
    fun rawPixelsCopyPacksPaddedRowsDropsTrailingBytesAndIsolatesMutation() {
        val expectedPaddedCopy = ByteArray(27) { (it + 1).toByte() }
        val expectedTrailingCopy = ByteArray(16) { (it + 1).toByte() }

        fun verifySeen(seen: List<Pair<Int, ByteArray>>) {
            assertEquals(5, seen.size)
            assertEquals(12, seen[0].first)
            assertArrayEquals(ByteArray(33), seen[0].second)
            assertEquals(12, seen[1].first)
            assertArrayEquals(ByteArray(33), seen[1].second)
            assertEquals(0, seen[2].first)
            assertArrayEquals(expectedPaddedCopy, seen[2].second)
            assertEquals(0, seen[3].first)
            assertArrayEquals(expectedTrailingCopy, seen[3].second)
            assertEquals(0, seen[4].first)
            assertArrayEquals(expectedTrailingCopy, seen[4].second)
        }

        withBlockedExecutor { executor, dispatcher, releaseBlocker ->
            val bridge = FakeNativeBridge()
            val seen = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
            bridge.onDetectPixelsByte = { _, pixels, _, _, _, stride ->
                seen.add(stride to pixels.copyOf())
                bridge.nextResultHandle.incrementAndGet()
            }
            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val borrowDefault = makePaddedRgb3x3()
            val borrowExplicit = makePaddedRgb3x3()
            val paddedCopy = makePaddedRgb3x3()
            val packedZeroCopy = makePackedTrailingRgba2x2()
            val packedExactCopy = makePackedTrailingRgba2x2()
            val done = CountDownLatch(5)
            val results = CopyOnWriteArrayList<QrcodeResults>()
            val cb = QrcodeDetector.QrcodeCallback { res ->
                results.add(res)
                done.countDown()
            }

            detector.detectQRCode(borrowDefault, PixelFormat.RGB, 3, 3, 12, cb)
            detector.detectQRCode(borrowExplicit, PixelFormat.RGB, 3, 3, 12, InputOwnership.BORROW, cb)
            detector.detectQRCode(paddedCopy, PixelFormat.RGB, 3, 3, 12, InputOwnership.COPY, cb)
            detector.detectQRCode(packedZeroCopy, PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY, cb)
            detector.detectQRCode(packedExactCopy, PixelFormat.RGBA, 2, 2, 8, InputOwnership.COPY, cb)
            borrowDefault.fill(0)
            borrowExplicit.fill(0)
            paddedCopy.fill(0)
            packedZeroCopy.fill(0)
            packedExactCopy.fill(0)

            releaseBlocker.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(5, results.size)
            results.forEach { assertEquals(QrcodeResults.QrcodeErrorCode.OK, it.errorCode) }
            verifySeen(seen)
        }

        withBlockedExecutor { executor, dispatcher, releaseBlocker ->
            val bridge = FakeNativeBridge()
            val seen = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
            bridge.onDetectPixelsByte = { _, pixels, _, _, _, stride ->
                seen.add(stride to pixels.copyOf())
                bridge.nextResultHandle.incrementAndGet()
            }
            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val borrowDefault = makePaddedRgb3x3()
            val borrowExplicit = makePaddedRgb3x3()
            val paddedCopy = makePaddedRgb3x3()
            val packedZeroCopy = makePackedTrailingRgba2x2()
            val packedExactCopy = makePackedTrailingRgba2x2()

            runBlocking {
                withTimeout(5000) {
                    val d1 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(borrowDefault, PixelFormat.RGB, 3, 3, 12)
                    }
                    val d2 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(borrowExplicit, PixelFormat.RGB, 3, 3, 12, InputOwnership.BORROW)
                    }
                    val d3 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(paddedCopy, PixelFormat.RGB, 3, 3, 12, InputOwnership.COPY)
                    }
                    val d4 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(packedZeroCopy, PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY)
                    }
                    val d5 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(packedExactCopy, PixelFormat.RGBA, 2, 2, 8, InputOwnership.COPY)
                    }
                    borrowDefault.fill(0)
                    borrowExplicit.fill(0)
                    paddedCopy.fill(0)
                    packedZeroCopy.fill(0)
                    packedExactCopy.fill(0)
                    releaseBlocker.countDown()

                    listOf(d1, d2, d3, d4, d5).forEach {
                        assertEquals(QrcodeResults.QrcodeErrorCode.OK, it.await().errorCode)
                    }
                }
            }
            verifySeen(seen)
        }
    }

    @Test
    fun copyInvalidArgumentsReturnInvalidArgumentWithoutCallingNative() {
        val bridge = FakeNativeBridge()
        val dispatches = AtomicInteger(0)
        val executor = Executor { task ->
            dispatches.incrementAndGet()
            task.run()
        }
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val encodedInvalid = listOf<ByteArray?>(null, ByteArray(0))
            val rawInvalid = listOf(
                arrayOf<Any?>(null, PixelFormat.GRAY, 1, 1, 0),
                arrayOf<Any?>(ByteArray(0), PixelFormat.GRAY, 1, 1, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, 0, 1, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, -1, 1, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, 1, 0, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, 1, -1, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, 2, 2, -1),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, 2, 1, 7),
                arrayOf<Any?>(ByteArray(32), PixelFormat.RGB, 3, 3, 12),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, 30_000, 30_000, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, Int.MAX_VALUE, 1, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, 1, Int.MAX_VALUE, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, Int.MAX_VALUE, Int.MAX_VALUE, 0),
                arrayOf<Any?>(ByteArray(16), PixelFormat.RGBA, 1, 2, Int.MAX_VALUE)
            )

            runBlocking {
                withTimeout(5000) {
                    for (bytes in encodedInvalid) {
                        assertEquals(
                            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                            awaitCallback { cb ->
                                detector.detectQRCode(bytes, InputOwnership.COPY, cb)
                            }.errorCode
                        )
                        assertEquals(
                            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                            detector.detectQRCode(bytes, InputOwnership.COPY).errorCode
                        )
                    }
                    for (case in rawInvalid) {
                        val pixels = case[0] as ByteArray?
                        val format = case[1] as PixelFormat
                        val width = case[2] as Int
                        val height = case[3] as Int
                        val stride = case[4] as Int
                        assertEquals(
                            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                            awaitCallback { cb ->
                                detector.detectQRCode(pixels, format, width, height, stride, InputOwnership.COPY, cb)
                            }.errorCode
                        )
                        assertEquals(
                            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                            detector.detectQRCode(pixels, format, width, height, stride, InputOwnership.COPY).errorCode
                        )
                    }
                }
            }

            assertEquals(encodedInvalid.size + rawInvalid.size, dispatches.get())
            assertEquals(0, bridge.decodeCallCount.get())
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun copyAfterCloseAndQueuedCopyBeforeCloseReturnInvalidHandleWithoutCallingNative() {
        val closedBridge = FakeNativeBridge()
        val closedDispatches = AtomicInteger(0)
        val closedExecutor = Executor { task ->
            closedDispatches.incrementAndGet()
            task.run()
        }
        val closedDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val detector = QrcodeDetector(closedBridge, closedExecutor, closedDispatcher)
            detector.close()

            runBlocking {
                withTimeout(5000) {
                    assertEquals(
                        QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                        awaitCallback { cb ->
                            detector.detectQRCode(byteArrayOf(1, 2, 3), InputOwnership.COPY, cb)
                        }.errorCode
                    )
                    assertEquals(
                        QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                        detector.detectQRCode(byteArrayOf(1, 2, 3), InputOwnership.COPY).errorCode
                    )
                    assertEquals(
                        QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                        awaitCallback { cb ->
                            detector.detectQRCode(ByteArray(16), PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY, cb)
                        }.errorCode
                    )
                    assertEquals(
                        QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
                        detector.detectQRCode(ByteArray(16), PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY).errorCode
                    )
                    assertEquals(
                        QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                        detector.detectQRCode(
                            ByteArray(16), PixelFormat.RGBA, Int.MAX_VALUE, Int.MAX_VALUE, 0, InputOwnership.COPY
                        ).errorCode
                    )
                }
            }
            assertEquals(2, closedDispatches.get())
            assertEquals(0, closedBridge.decodeCallCount.get())
        } finally {
            closedDispatcher.close()
        }

        withBlockedExecutor { executor, dispatcher, releaseBlocker ->
            val bridge = FakeNativeBridge()
            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val done = CountDownLatch(2)
            val cbResults = CopyOnWriteArrayList<QrcodeResults>()
            val cb = QrcodeDetector.QrcodeCallback { res ->
                cbResults.add(res)
                done.countDown()
            }

            runBlocking {
                withTimeout(5000) {
                    detector.detectQRCode(byteArrayOf(1, 2, 3), InputOwnership.COPY, cb)
                    detector.detectQRCode(ByteArray(16), PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY, cb)
                    val d1 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(byteArrayOf(1, 2, 3), InputOwnership.COPY)
                    }
                    val d2 = async(start = CoroutineStart.UNDISPATCHED) {
                        detector.detectQRCode(ByteArray(16), PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY)
                    }

                    detector.close()
                    releaseBlocker.countDown()

                    assertTrue(done.await(5, TimeUnit.SECONDS))
                    assertEquals(2, cbResults.size)
                    cbResults.forEach { assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, it.errorCode) }
                    assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, d1.await().errorCode)
                    assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, d2.await().errorCode)
                }
            }
            assertEquals(0, bridge.decodeCallCount.get())
        }
    }

    @Test
    fun preCancelledSuspendCopyThrowsCancellationExceptionWithoutCallingNative() {
        withBlockedExecutor { executor, dispatcher, _ ->
            val bridge = FakeNativeBridge()
            val detector = QrcodeDetector(bridge, executor, dispatcher)

            runBlocking {
                withTimeout(5000) {
                    val openEncoded = async(start = CoroutineStart.UNDISPATCHED) {
                        coroutineContext.cancel()
                        detector.detectQRCode(byteArrayOf(1, 2, 3), InputOwnership.COPY)
                    }
                    val openRaw = async(start = CoroutineStart.UNDISPATCHED) {
                        coroutineContext.cancel()
                        detector.detectQRCode(ByteArray(16), PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY)
                    }
                    detector.close()
                    val closedEncoded = async(start = CoroutineStart.UNDISPATCHED) {
                        coroutineContext.cancel()
                        detector.detectQRCode(byteArrayOf(1, 2, 3), InputOwnership.COPY)
                    }
                    val closedRaw = async(start = CoroutineStart.UNDISPATCHED) {
                        coroutineContext.cancel()
                        detector.detectQRCode(ByteArray(16), PixelFormat.RGBA, 2, 2, 0, InputOwnership.COPY)
                    }

                    for (deferred in listOf(openEncoded, openRaw, closedEncoded, closedRaw)) {
                        try {
                            deferred.await()
                            fail("Expected CancellationException")
                        } catch (_: CancellationException) {
                            // Expected
                        }
                    }
                }
            }
            assertEquals(0, bridge.decodeCallCount.get())
            assertTrue(bridge.logs.isEmpty())
        }
    }

    @Test
    fun qrcodeLogEventStoresFieldsAndSupportsValueEquality() {
        val event = QrcodeLogEvent(
            level = LogLevel.DEBUG,
            errorCode = QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED,
            operation = "zzt_qrcode_detect_and_decode_data",
            message = "decode failed",
            detectorId = Long.MIN_VALUE,
            resultId = -1L
        )
        assertEquals(LogLevel.DEBUG, event.level)
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED, event.errorCode)
        assertEquals("zzt_qrcode_detect_and_decode_data", event.operation)
        assertEquals("decode failed", event.message)
        assertEquals(Long.MIN_VALUE, event.detectorId)
        assertEquals(-1L, event.resultId)

        val identical = QrcodeLogEvent(
            level = LogLevel.DEBUG,
            errorCode = QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED,
            operation = "zzt_qrcode_detect_and_decode_data",
            message = "decode failed",
            detectorId = Long.MIN_VALUE,
            resultId = -1L
        )
        val different = event.copy(resultId = 0L)

        assertEquals(event, identical)
        assertEquals(event.hashCode(), identical.hashCode())
        assertNotEquals(event, different)
        assertTrue(event.toString().contains("zzt_qrcode_detect_and_decode_data"))
    }

    @Test
    fun unknownNativeErrorCodeMapsToErrorUnknown() {
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN,
            QrcodeResults.QrcodeErrorCode.fromValue(-999)
        )
        assertEquals(
            QrcodeResults.QrcodeErrorCode.OK,
            QrcodeResults.QrcodeErrorCode.fromValue(0)
        )
    }
}
