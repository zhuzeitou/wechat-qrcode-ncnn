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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import xyz.zhuzeitou.qrcode.QrcodeDetector.InputOwnership
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class QrcodeDetectorTest {

    internal class FakeNativeBridge(
        private val initialDetectorHandle: Long = 101L,
        initialErrorCode: Int = QrcodeResults.QrcodeErrorCode.OK.value
    ) : NativeBridge {
        private data class SinkEntry(val loggerHandle: Long, val sink: ManagedLogSink, val token: Long, var level: Int)

        private val sinkLock = Any()
        private val loggerSinks = LinkedHashMap<Long, SinkEntry>()
        private var nextSinkId = 1L
        val nextLoggerHandle = AtomicLong(400L)

        val createdWithOptions = CopyOnWriteArrayList<Pair<Long, Int>>()
        val releasedDetectors = CopyOnWriteArrayList<Long>()
        val releasedResults = CopyOnWriteArrayList<Long>()
        val releasedLoggers = CopyOnWriteArrayList<Long>()
        val decodeCallCount = AtomicInteger(0)
        val logs = CopyOnWriteArrayList<QrcodeLogEvent>()

        var nextResultHandle = AtomicLong(1000L)
        var onCreateDetectorWithOptions: (Long, Int) -> Long = { _, _ -> initialDetectorHandle }
        var onDetectPath: (Long, String) -> Long = { _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectData: (Long, ByteArray) -> Long = { _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectPixelsByte: (Long, ByteArray, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectPixelsInt: (Long, IntArray, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectPixelsBuffer: (Long, ByteBuffer, Int, Int, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectPixelsByteRoi: (Long, ByteArray, Int, Int, Int, Int, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectPixelsIntRoi: (Long, IntArray, Int, Int, Int, Int, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectPixelsBufferRoi:
            (Long, ByteBuffer, Int, Int, Int, Int, Int, Int, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _, _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectBitmapRoi: (Long, Bitmap, Int, Int, Int, Int) -> Long =
            { _, _, _, _, _, _ -> nextResultHandle.incrementAndGet() }
        var onDetectBitmap: (Long, Bitmap) -> Long =
            { _, _ -> nextResultHandle.incrementAndGet() }

        @Volatile
        var lastRoiX: Int = 0

        @Volatile
        var lastRoiY: Int = 0

        @Volatile
        var lastRoiWidth: Int = 0

        @Volatile
        var lastRoiHeight: Int = 0

        private fun recordRegion(x: Int, y: Int, regionWidth: Int, regionHeight: Int) {
            lastRoiX = x
            lastRoiY = y
            lastRoiWidth = regionWidth
            lastRoiHeight = regionHeight
        }

        var nativeBitmapSupported = false

        var lastErrorCode: Int = initialErrorCode
        var onGetResultSize: (Long) -> Int = { 0 }
        var onGetResultText: (Long, Int) -> String? = { _, _ -> "" }
        var onGetResultPoints: (Long, Int) -> Array<FloatArray>? = { _, _ -> emptyArray() }

        override fun createDetector(): Long = initialDetectorHandle

        override fun createDetectorWithOptions(loggerHandle: Long, logFlags: Int): Long {
            createdWithOptions.add(loggerHandle to logFlags)
            return onCreateDetectorWithOptions(loggerHandle, logFlags)
        }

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

        override fun detectAndDecodePixels(
            nativeDetector: Long,
            pixels: ByteBuffer,
            format: Int,
            width: Int,
            height: Int,
            stride: Int,
            offset: Int,
            length: Int
        ): Long {
            decodeCallCount.incrementAndGet()
            return onDetectPixelsBuffer(
                nativeDetector, pixels, format, width, height, stride, offset, length
            )
        }

        override fun detectAndDecodePixelsRoi(
            nativeDetector: Long,
            pixels: ByteArray,
            format: Int,
            width: Int,
            height: Int,
            stride: Int,
            x: Int,
            y: Int,
            regionWidth: Int,
            regionHeight: Int
        ): Long {
            decodeCallCount.incrementAndGet()
            recordRegion(x, y, regionWidth, regionHeight)
            return onDetectPixelsByteRoi(
                nativeDetector, pixels, format, width, height, stride, x, y, regionWidth, regionHeight
            )
        }

        override fun detectAndDecodePixelsRoi(
            nativeDetector: Long,
            pixels: IntArray,
            format: Int,
            width: Int,
            height: Int,
            stride: Int,
            x: Int,
            y: Int,
            regionWidth: Int,
            regionHeight: Int
        ): Long {
            decodeCallCount.incrementAndGet()
            recordRegion(x, y, regionWidth, regionHeight)
            return onDetectPixelsIntRoi(
                nativeDetector, pixels, format, width, height, stride, x, y, regionWidth, regionHeight
            )
        }

        override fun detectAndDecodePixelsRoi(
            nativeDetector: Long,
            pixels: ByteBuffer,
            format: Int,
            width: Int,
            height: Int,
            stride: Int,
            offset: Int,
            length: Int,
            x: Int,
            y: Int,
            regionWidth: Int,
            regionHeight: Int
        ): Long {
            decodeCallCount.incrementAndGet()
            recordRegion(x, y, regionWidth, regionHeight)
            return onDetectPixelsBufferRoi(
                nativeDetector, pixels, format, width, height, stride, offset, length,
                x, y, regionWidth, regionHeight
            )
        }

        override fun detectAndDecodeBitmapRoi(
            nativeDetector: Long,
            bitmap: Bitmap,
            x: Int,
            y: Int,
            regionWidth: Int,
            regionHeight: Int
        ): Long {
            decodeCallCount.incrementAndGet()
            recordRegion(x, y, regionWidth, regionHeight)
            return onDetectBitmapRoi(nativeDetector, bitmap, x, y, regionWidth, regionHeight)
        }

        override fun detectAndDecodeBitmap(nativeDetector: Long, bitmap: Bitmap): Long {
            decodeCallCount.incrementAndGet()
            return onDetectBitmap(nativeDetector, bitmap)
        }

        override fun isNativeBitmapSupported(): Boolean = nativeBitmapSupported

        override fun releaseResult(nativeResult: Long) {
            releasedResults.add(nativeResult)
        }

        override fun getResultSize(nativeResult: Long): Int = onGetResultSize(nativeResult)

        override fun getResultText(nativeResult: Long, index: Int): String? =
            onGetResultText(nativeResult, index)

        override fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>? =
            onGetResultPoints(nativeResult, index)

        override fun getLastError(): Int = lastErrorCode

        override fun createLogger(outHandle: LongArray): Int {
            outHandle[0] = nextLoggerHandle.incrementAndGet()
            return 0
        }

        override fun releaseLogger(loggerHandle: Long): Int {
            releasedLoggers.add(loggerHandle)
            return 0
        }

        override fun addLogSink(
            loggerHandle: Long,
            sink: Any,
            lifetimeToken: Long,
            minLevel: Int,
            outSinkId: LongArray
        ): Int {
            synchronized(sinkLock) {
                val id = nextSinkId++
                loggerSinks[id] = SinkEntry(loggerHandle, sink as ManagedLogSink, lifetimeToken, minLevel)
                outSinkId[0] = id
            }
            return 0
        }

        override fun removeLogSink(loggerHandle: Long, sinkId: Long): Int {
            val removed = synchronized(sinkLock) { loggerSinks.remove(sinkId) }
                ?: return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
            removed.sink.onNativeSinkDestroyed(removed.token)
            return 0
        }

        override fun setLogSinkLevel(loggerHandle: Long, sinkId: Long, minLevel: Int): Int {
            synchronized(sinkLock) {
                val entry = loggerSinks[sinkId]
                    ?: return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
                entry.level = minLevel
            }
            return 0
        }

        fun emitToLogger(
            loggerHandle: Long,
            level: LogLevel,
            errorCode: QrcodeResults.QrcodeErrorCode,
            operation: String,
            message: String,
            detectorId: Long = 101L
        ) {
            val matching = synchronized(sinkLock) {
                loggerSinks.values.filter { it.loggerHandle == loggerHandle && level.nativeValue >= it.level }
            }
            for (entry in matching) {
                entry.sink.dispatchFromNative(
                    level.nativeValue,
                    errorCode.value,
                    detectorId,
                    0L,
                    operation,
                    message
                )
            }
        }

        override fun log(
            level: LogLevel,
            errorCode: QrcodeResults.QrcodeErrorCode,
            operation: String,
            message: String
        ) {
            logs.add(QrcodeLogEvent(level, errorCode, operation, message, 0L, 0L))
        }
    }

    private class DirectMainThreadDispatcher : MainThreadDispatcher {
        override fun isMainThread(): Boolean = true
        override fun post(task: Runnable): Boolean {
            task.run()
            return true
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
            detector.detectQRCodeSync(null as ByteArray?, QrcodeDetector.PixelFormat.GRAY, 1, 1).errorCode
        )
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
            detector.detectQRCodeSync(null as ByteBuffer?, QrcodeDetector.PixelFormat.GRAY, 1, 1).errorCode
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
                it.detectQRCodeSync(null as ByteArray?, gray, 12, 2, 64).errorCode)
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
            detector.detectQRCodeSync(pixels, gray, 12, 2, 64).errorCode)
        assertEquals(listOf(64, 0, 64, 0, 64, 0), strides)
    }

    @Test
    fun directByteBufferSyncPassesOffsetAndRemainingAndPreservesBounds() {
        val bridge = FakeNativeBridge()
        var format = -1
        var width = -1
        var height = -1
        var stride = -1
        var offset = -1
        var length = -1
        bridge.onDetectPixelsBuffer = { _, _, f, w, h, s, o, l ->
            format = f
            width = w
            height = h
            stride = s
            offset = o
            length = l
            bridge.nextResultHandle.incrementAndGet()
        }

        val buffer = ByteBuffer.allocateDirect(128)
        buffer.position(9)
        buffer.limit(109)
        QrcodeDetector(bridge, Executor { it.run() }).use { detector ->
            assertEquals(
                QrcodeResults.QrcodeErrorCode.OK,
                detector.detectQRCodeSync(buffer, PixelFormat.RGBA, 10, 2).errorCode
            )
        }

        assertEquals(9, buffer.position())
        assertEquals(109, buffer.limit())
        assertEquals(PixelFormat.RGBA.nativeValue, format)
        assertEquals(10, width)
        assertEquals(2, height)
        assertEquals(0, stride)
        assertEquals(9, offset)
        assertEquals(100, length)
    }

    @Test
    fun directByteBufferAsyncAndSuspendBorrowPassOffsetAndPreserveBounds() = runBlocking {
        val bridge = FakeNativeBridge()
        val seen = CopyOnWriteArrayList<IntArray>()
        bridge.onDetectPixelsBuffer = { _, _, format, _, _, stride, offset, length ->
            seen.add(intArrayOf(format, stride, offset, length))
            bridge.nextResultHandle.incrementAndGet()
        }
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val detector = QrcodeDetector(bridge, Executor { it.run() }, dispatcher)
            val buffer = ByteBuffer.allocateDirect(96)
            buffer.position(3)
            buffer.limit(91)

            val asyncResult = awaitCallback { callback ->
                detector.detectQRCode(buffer, PixelFormat.GRAY, 4, 2, 8, callback)
            }
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, asyncResult.errorCode)
            assertEquals(3, buffer.position())
            assertEquals(91, buffer.limit())

            assertEquals(
                QrcodeResults.QrcodeErrorCode.OK,
                detector.detectQRCode(buffer, PixelFormat.GRAY, 4, 2, 8).errorCode
            )
            assertEquals(3, buffer.position())
            assertEquals(91, buffer.limit())

            assertEquals(2, seen.size)
            seen.forEach { call ->
                assertEquals(PixelFormat.GRAY.nativeValue, call[0])
                assertEquals(8, call[1])
                assertEquals(3, call[2])
                assertEquals(88, call[3])
            }
            detector.close()
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun directByteBufferBorrowFreezesSubmissionBoundsBeforeWorkerRuns() {
        withBlockedExecutor { executor, dispatcher, releaseBlocker ->
            val bridge = FakeNativeBridge()
            val seen = CopyOnWriteArrayList<IntArray>()
            bridge.onDetectPixelsBuffer = { _, _, _, _, _, stride, offset, length ->
                seen.add(intArrayOf(stride, offset, length))
                bridge.nextResultHandle.incrementAndGet()
            }

            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val buffer = ByteBuffer.allocateDirect(96)
            buffer.position(5)
            buffer.limit(85)

            val done = CountDownLatch(1)
            detector.detectQRCode(buffer, PixelFormat.GRAY, 4, 2, 8) { done.countDown() }
            // Reusing the caller's bounds must not shift the already-submitted zero-copy view.
            buffer.position(40)
            buffer.limit(48)
            releaseBlocker.countDown()

            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(1, seen.size)
            assertEquals(8, seen.single()[0])
            assertEquals(5, seen.single()[1])
            assertEquals(80, seen.single()[2])
            assertEquals(40, buffer.position())
            assertEquals(48, buffer.limit())
            detector.close()
        }
    }

    @Test
    fun heapByteBufferRejectedWithoutNativeCallForSyncAsyncAndSuspend() = runBlocking {
        val bridge = FakeNativeBridge()
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val detector = QrcodeDetector(bridge, Executor { it.run() }, dispatcher)
            val heap = ByteBuffer.allocate(64)
            heap.position(2)
            heap.limit(50)

            assertEquals(
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync(heap, PixelFormat.GRAY, 4, 2).errorCode
            )
            assertEquals(
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                awaitCallback { callback ->
                    detector.detectQRCode(heap, PixelFormat.GRAY, 4, 2, callback)
                }.errorCode
            )
            assertEquals(
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                awaitCallback { callback ->
                    detector.detectQRCode(
                        heap, PixelFormat.GRAY, 4, 2, 0, InputOwnership.COPY, callback
                    )
                }.errorCode
            )
            assertEquals(
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCode(heap, PixelFormat.GRAY, 4, 2, 0, InputOwnership.COPY).errorCode
            )
            assertEquals(
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCode(heap, PixelFormat.GRAY, 4, 2).errorCode
            )

            assertEquals(2, heap.position())
            assertEquals(50, heap.limit())
            assertEquals(0, bridge.decodeCallCount.get())
            assertTrue(
                bridge.logs.any {
                    it.level == LogLevel.WARN && it.operation == "detectQRCodeSync(ByteBuffer)"
                }
            )
            detector.close()
        } finally {
            dispatcher.close()
        }
    }

    @Test
    fun directByteBufferLayoutValidationRejectsBeforeNative() {
        val bridge = FakeNativeBridge()
        QrcodeDetector(bridge, Executor { it.run() }).use { detector ->
            val buffer = ByteBuffer.allocateDirect(32)
            buffer.position(2)
            buffer.limit(30)

            val cases = listOf(
                Triple(0, 1, 0),
                Triple(1, 0, 0),
                Triple(1, 1, -1),
                Triple(8, 4, 0),
                Triple(8, 2, 7),
                Triple(1, Int.MAX_VALUE, 1)
            )
            cases.forEach { (width, height, stride) ->
                assertEquals(
                    QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                    detector.detectQRCodeSync(
                        buffer, PixelFormat.GRAY, width, height, stride
                    ).errorCode
                )
            }
            assertEquals(
                QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
                detector.detectQRCodeSync(buffer, null, 1, 1).errorCode
            )

            assertEquals(2, buffer.position())
            assertEquals(30, buffer.limit())
            assertEquals(0, bridge.decodeCallCount.get())
        }
    }

    @Test
    fun directByteBufferCopySnapshotsPackedRowsBeforeMutation() {
        withBlockedExecutor { executor, dispatcher, releaseBlocker ->
            val bridge = FakeNativeBridge()
            val seen = CopyOnWriteArrayList<ByteArray>()
            val seenStrides = CopyOnWriteArrayList<Int>()
            val seenFormats = CopyOnWriteArrayList<Int>()
            bridge.onDetectPixelsByte = { _, pixels, format, _, _, stride ->
                seen.add(pixels.copyOf())
                seenFormats.add(format)
                seenStrides.add(stride)
                bridge.nextResultHandle.incrementAndGet()
            }

            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val buffer = ByteBuffer.allocateDirect(64)
            for (i in 0 until buffer.capacity()) buffer.put(i, (i + 1).toByte())
            buffer.position(5)
            buffer.limit(37)

            val done = CountDownLatch(1)
            detector.detectQRCode(buffer, PixelFormat.RGBA, 3, 2, 20, InputOwnership.COPY) {
                done.countDown()
            }
            for (i in buffer.position() until buffer.limit()) buffer.put(i, 0)
            releaseBlocker.countDown()

            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(1, seen.size)
            assertEquals(PixelFormat.RGBA.nativeValue, seenFormats.single())
            assertEquals(0, seenStrides.single())
            val expected = ByteArray(24)
            for (y in 0 until 2) {
                for (x in 0 until 12) {
                    expected[y * 12 + x] = (5 + y * 20 + x + 1).toByte()
                }
            }
            assertArrayEquals(expected, seen.single())
            assertEquals(5, buffer.position())
            assertEquals(37, buffer.limit())
            detector.close()
        }
    }

    @Test
    fun closedDetectorRejectsDirectBufferCopyBeforeSnapshot() = runBlocking {
        val bridge = FakeNativeBridge()
        val detector = QrcodeDetector(bridge, Executor { it.run() })
        assertFalse(detector.isClosed)
        detector.close()
        assertTrue(detector.isClosed)

        val buffer = ByteBuffer.allocateDirect(32)
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
            detector.detectQRCode(buffer, PixelFormat.GRAY, 2, 2, 0, InputOwnership.COPY).errorCode
        )
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
            detector.detectQRCodeSync(buffer, PixelFormat.GRAY, 2, 2).errorCode
        )
        assertEquals(0, bridge.decodeCallCount.get())
    }

    @Test
    fun bitmapRoutingUsesNativePixelLockOnlyWhenSupported() {
        val bridge = FakeNativeBridge()
        var nativeCalls = 0
        var copyCalls = 0
        var intFallbackCalls = 0
        var copied = ByteArray(0)
        var copiedFormat = -1
        var copiedWidth = -1
        var copiedHeight = -1
        var copiedStride = -1
        bridge.onDetectPixelsByte = { _, pixels, format, width, height, stride ->
            copied = pixels.copyOf()
            copiedFormat = format
            copiedWidth = width
            copiedHeight = height
            copiedStride = stride
            bridge.nextResultHandle.incrementAndGet()
        }

        bridge.nativeBitmapSupported = true
        var result = decodeBitmapRouted(
            bridge = bridge,
            handle = 101L,
            width = 3,
            height = 2,
            byteCount = 24,
            rowStride = 12,
            nativeFormat = PixelFormat.RGBA,
            decodeNativeBitmap = { nativeCalls++; 71L },
            copyPixelsToBuffer = { copyCalls++ },
            decodeIntArray = { intFallbackCalls++; 72L }
        )
        assertEquals(71L, result)
        assertEquals(1, nativeCalls)
        assertEquals(0, copyCalls)
        assertEquals(0, intFallbackCalls)
        assertEquals(0, bridge.decodeCallCount.get())

        bridge.nativeBitmapSupported = false
        result = decodeBitmapRouted(
            bridge = bridge,
            handle = 202L,
            width = 3,
            height = 2,
            byteCount = 24,
            rowStride = 12,
            nativeFormat = PixelFormat.RGBA,
            decodeNativeBitmap = { nativeCalls++; 73L },
            copyPixelsToBuffer = { pixels ->
                copyCalls++
                pixels[0] = 42
            },
            decodeIntArray = { intFallbackCalls++; 74L }
        )
        assertEquals(1001L, result)
        assertEquals(1, copyCalls)
        assertEquals(1, nativeCalls)
        assertEquals(0, intFallbackCalls)
        assertEquals(24, copied.size)
        assertEquals(42, copied[0].toInt())
        assertEquals(PixelFormat.RGBA.nativeValue, copiedFormat)
        assertEquals(3, copiedWidth)
        assertEquals(2, copiedHeight)
        assertEquals(12, copiedStride)

        // null nativeFormat models RGB_565 and other IntArray fallback configs.
        result = decodeBitmapRouted(
            bridge = bridge,
            handle = 303L,
            width = 3,
            height = 2,
            byteCount = 0,
            rowStride = 0,
            nativeFormat = null,
            decodeNativeBitmap = { nativeCalls++; 75L },
            copyPixelsToBuffer = { copyCalls++ },
            decodeIntArray = { intFallbackCalls++; 76L }
        )
        assertEquals(76L, result)
        assertEquals(1, intFallbackCalls)
        assertEquals(1, copyCalls)
        assertEquals(1, nativeCalls)
    }

    @Test
    fun qrcodeRegionValidatesStrictFullImageBounds() {
        assertTrue(QrcodeRegion(0, 0, 10, 10).fits(10, 10))
        assertTrue(QrcodeRegion(9, 9, 1, 1).fits(10, 10))
        assertTrue(
            QrcodeRegion(0, 0, Int.MAX_VALUE, Int.MAX_VALUE).fits(Int.MAX_VALUE, Int.MAX_VALUE)
        )
        assertFalse(QrcodeRegion(-1, 0, 1, 1).fits(10, 10))
        assertFalse(QrcodeRegion(0, -1, 1, 1).fits(10, 10))
        assertFalse(QrcodeRegion(0, 0, 0, 1).fits(10, 10))
        assertFalse(QrcodeRegion(0, 0, 1, 0).fits(10, 10))
        assertFalse(QrcodeRegion(10, 0, 1, 1).fits(10, 10))
        assertFalse(QrcodeRegion(0, 10, 1, 1).fits(10, 10))
        assertFalse(QrcodeRegion(0, 0, 11, 1).fits(10, 10))
        assertFalse(QrcodeRegion(0, 0, 1, 11).fits(10, 10))
        assertEquals(QrcodeRegion(1, 2, 3, 4), QrcodeRegion(1, 2, 3, 4))
    }

    @Test
    fun syncByteArrayRoiForwardsFullLayoutAndRegion() {
        val bridge = FakeNativeBridge()
        var seenHandle = 0L
        var seenPixels: ByteArray? = null
        var seenFormat = -1
        var seenWidth = -1
        var seenHeight = -1
        var seenStride = -1
        bridge.onDetectPixelsByteRoi = { handle, pixels, format, width, height, stride, _, _, _, _ ->
            seenHandle = handle
            seenPixels = pixels
            seenFormat = format
            seenWidth = width
            seenHeight = height
            seenStride = stride
            bridge.nextResultHandle.incrementAndGet()
        }
        val detector = QrcodeDetector(bridge)
        val pixels = ByteArray(4 * 4)
        val result = detector.detectQRCodeSync(
            pixels, PixelFormat.GRAY, 4, 4, 0, QrcodeRegion(1, 1, 2, 2)
        )
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, result.errorCode)
        assertEquals(1, bridge.decodeCallCount.get())
        assertTrue(seenPixels === pixels)
        assertEquals(101L, seenHandle)
        assertEquals(PixelFormat.GRAY.nativeValue, seenFormat)
        assertEquals(4, seenWidth)
        assertEquals(4, seenHeight)
        assertEquals(0, seenStride)
        assertEquals(1, bridge.lastRoiX)
        assertEquals(1, bridge.lastRoiY)
        assertEquals(2, bridge.lastRoiWidth)
        assertEquals(2, bridge.lastRoiHeight)
        detector.close()
    }

    @Test
    fun syncDirectBufferRoiForwardsWindowAndRegionWithoutMovingBuffer() {
        val bridge = FakeNativeBridge()
        var seenOffset = -1
        var seenLength = -1
        bridge.onDetectPixelsBufferRoi = { _, _, _, _, _, _, offset, length, _, _, _, _ ->
            seenOffset = offset
            seenLength = length
            81L
        }
        val detector = QrcodeDetector(bridge)
        val buffer = ByteBuffer.allocateDirect(64)
        buffer.position(4)
        buffer.limit(20)
        val result = detector.detectQRCodeSync(
            buffer, PixelFormat.GRAY, 4, 4, 0, QrcodeRegion(1, 0, 2, 3)
        )
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, result.errorCode)
        assertEquals(1, bridge.decodeCallCount.get())
        assertEquals(4, seenOffset)
        assertEquals(16, seenLength)
        assertEquals(4, buffer.position())
        assertEquals(20, buffer.limit())
        assertEquals(listOf(81L), bridge.releasedResults)
        assertEquals(1, bridge.lastRoiX)
        assertEquals(0, bridge.lastRoiY)
        assertEquals(2, bridge.lastRoiWidth)
        assertEquals(3, bridge.lastRoiHeight)
        detector.close()
    }

    @Test
    fun syncRoiRejectsInvalidLayoutOrRegionBeforeNative() {
        val bridge = FakeNativeBridge()
        val detector = QrcodeDetector(bridge)

        val invalidRegion = detector.detectQRCodeSync(
            ByteArray(16), PixelFormat.GRAY, 4, 4, 0, QrcodeRegion(3, 0, 2, 1)
        )
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, invalidRegion.errorCode)

        val invalidLayout = detector.detectQRCodeSync(
            ByteArray(4), PixelFormat.GRAY, 4, 4, 0, QrcodeRegion(0, 0, 2, 2)
        )
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, invalidLayout.errorCode)

        val buffer = ByteBuffer.allocateDirect(16)
        val invalidBufferRegion = detector.detectQRCodeSync(
            buffer, PixelFormat.GRAY, 4, 4, 0, QrcodeRegion(4, 0, 1, 1)
        )
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT,
            invalidBufferRegion.errorCode
        )

        val nullBuffer = detector.detectQRCodeSync(
            null as ByteBuffer?, PixelFormat.GRAY, 4, 4, 0, QrcodeRegion(0, 0, 1, 1)
        )
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, nullBuffer.errorCode)

        assertEquals(0, bridge.decodeCallCount.get())
        assertTrue(
            bridge.logs.any {
                it.level == LogLevel.WARN &&
                    it.errorCode == QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT &&
                    it.operation == "detectQRCodeSync(pixels, QrcodeRegion)"
            }
        )
        assertTrue(
            bridge.logs.any {
                it.level == LogLevel.WARN &&
                    it.errorCode == QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT &&
                    it.operation == "detectQRCodeSync(ByteBuffer, QrcodeRegion)"
            }
        )
        detector.close()
    }

    @Test
    fun syncRoiNullRegionDelegatesToExistingOverloads() {
        val bridge = FakeNativeBridge()
        var byteCalls = 0
        var bufferCalls = 0
        bridge.onDetectPixelsByte = { _, _, _, _, _, _ ->
            byteCalls++
            61L
        }
        bridge.onDetectPixelsBuffer = { _, _, _, _, _, _, _, _ ->
            bufferCalls++
            62L
        }
        val detector = QrcodeDetector(bridge)

        val byteResult = detector.detectQRCodeSync(
            ByteArray(16), PixelFormat.GRAY, 4, 4, 0, null as QrcodeRegion?
        )
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, byteResult.errorCode)
        assertEquals(1, byteCalls)

        val bufferResult = detector.detectQRCodeSync(
            ByteBuffer.allocateDirect(16), PixelFormat.GRAY, 4, 4, 0, null as QrcodeRegion?
        )
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, bufferResult.errorCode)
        assertEquals(1, bufferCalls)
        assertEquals(0, bridge.lastRoiWidth)
        detector.close()
    }

    @Test
    fun bitmapRoiRoutingUsesNativeBitmapPixelCopyAndIntArrayPaths() {
        val bridge = FakeNativeBridge()
        var nativeCalls = 0
        var copyCalls = 0
        var intCalls = 0

        bridge.nativeBitmapSupported = true
        var result = decodeBitmapRouted(
            bridge = bridge,
            handle = 101L,
            width = 3,
            height = 2,
            byteCount = 24,
            rowStride = 12,
            nativeFormat = PixelFormat.RGBA,
            region = QrcodeRegion(1, 0, 2, 2),
            decodeNativeBitmap = {
                nativeCalls++
                71L
            },
            copyPixelsToBuffer = { copyCalls++ },
            decodeIntArray = {
                intCalls++
                72L
            }
        )
        assertEquals(71L, result)
        assertEquals(1, nativeCalls)
        assertEquals(0, copyCalls)
        assertEquals(0, intCalls)
        assertEquals(0, bridge.decodeCallCount.get())

        bridge.nativeBitmapSupported = false
        var copiedBytes = 0
        bridge.onDetectPixelsByteRoi = {
                handle, pixels, format, width, height, stride, x, y, regionWidth, regionHeight ->
            assertEquals(202L, handle)
            assertEquals(PixelFormat.GRAY.nativeValue, format)
            assertEquals(3, width)
            assertEquals(2, height)
            assertEquals(12, stride)
            assertEquals(1, x)
            assertEquals(0, y)
            assertEquals(2, regionWidth)
            assertEquals(2, regionHeight)
            copiedBytes = pixels.size
            81L
        }
        result = decodeBitmapRouted(
            bridge = bridge,
            handle = 202L,
            width = 3,
            height = 2,
            byteCount = 24,
            rowStride = 12,
            nativeFormat = PixelFormat.GRAY,
            region = QrcodeRegion(1, 0, 2, 2),
            decodeNativeBitmap = {
                nativeCalls++
                73L
            },
            copyPixelsToBuffer = { copyCalls++ },
            decodeIntArray = {
                intCalls++
                74L
            }
        )
        assertEquals(81L, result)
        assertEquals(24, copiedBytes)
        assertEquals(1, bridge.decodeCallCount.get())
        assertEquals(1, copyCalls)
        assertEquals(1, nativeCalls)
        assertEquals(0, intCalls)
        assertEquals(1, bridge.lastRoiX)
        assertEquals(0, bridge.lastRoiY)
        assertEquals(2, bridge.lastRoiWidth)
        assertEquals(2, bridge.lastRoiHeight)

        result = decodeBitmapRouted(
            bridge = bridge,
            handle = 303L,
            width = 5,
            height = 5,
            byteCount = 0,
            rowStride = 0,
            nativeFormat = null,
            region = QrcodeRegion(3, 4, 2, 1),
            decodeNativeBitmap = {
                nativeCalls++
                75L
            },
            copyPixelsToBuffer = { copyCalls++ },
            decodeIntArray = {
                intCalls++
                99L
            }
        )
        assertEquals(99L, result)
        assertEquals(1, intCalls)
        assertEquals(1, copyCalls)
        assertEquals(1, nativeCalls)
    }

    @Test
    fun regionOriginTranslatesNativePointsExactlyOnce() {
        val bridge = FakeNativeBridge()
        bridge.onGetResultSize = { 1 }
        bridge.onGetResultText = { _, _ -> "V2" }
        bridge.onGetResultPoints = { _, _ ->
            arrayOf(floatArrayOf(10f, 20f), floatArrayOf(30f, 40f))
        }
        val result = decodeBitmapRouted(
            bridge = bridge,
            handle = 303L,
            width = 2,
            height = 2,
            byteCount = 0,
            rowStride = 0,
            nativeFormat = null,
            region = QrcodeRegion(3, 4, 2, 2),
            decodeNativeBitmap = { 0L },
            copyPixelsToBuffer = {},
            decodeIntArray = { 99L }
        )
        val parsed = QrcodeResults.parseResult(
            result,
            0,
            bridge,
            ManagedLogRoute.RUNTIME_ONLY,
            3,
            4
        )
        val points = parsed.qrcodeResults!!.single().resultPoints
        assertEquals(13f, points[0].x)
        assertEquals(24f, points[0].y)
        assertEquals(33f, points[1].x)
        assertEquals(44f, points[1].y)
    }

    @Test
    fun roiCopySnapshotsOnlyRegionBytesAndIsolatesLateMutation() {
        val region = QrcodeRegion(1, 1, 3, 2)
        val raw = ByteArray(92) { (it + 1).toByte() }
        val expected = ByteArray(region.width * region.height * PixelFormat.RGBA.bytesPerPixel)
        var expectedIndex = 0
        for (row in 0 until region.height) {
            for (col in 0 until region.width * PixelFormat.RGBA.bytesPerPixel) {
                expected[expectedIndex++] = raw[(region.y + row) * 24 + region.x * 4 + col]
            }
        }

        withBlockedExecutor { executor, _, releaseBlocker ->
            val bridge = FakeNativeBridge()
            var seenPixels: ByteArray? = null
            var seenWidth = -1
            var seenHeight = -1
            var seenStride = -1
            bridge.onDetectPixelsByte = { _, pixels, _, width, height, stride ->
                seenPixels = pixels.copyOf()
                seenWidth = width
                seenHeight = height
                seenStride = stride
                bridge.nextResultHandle.incrementAndGet()
            }
            val detector = QrcodeDetector(bridge, executor)
            val done = CountDownLatch(1)
            val captured = AtomicReference<QrcodeResults>()
            detector.detectQRCode(
                raw, PixelFormat.RGBA, 5, 4, 24, region, InputOwnership.COPY
            ) { result ->
                captured.set(result)
                done.countDown()
            }

            raw.fill(0)
            releaseBlocker.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(QrcodeResults.QrcodeErrorCode.OK, captured.get().errorCode)
            assertArrayEquals(expected, seenPixels)
            assertEquals(3, seenWidth)
            assertEquals(2, seenHeight)
            assertEquals(0, seenStride)
            detector.close()
        }

        withBlockedExecutor { executor, _, releaseBlocker ->
            val bridge = FakeNativeBridge()
            var seenPixels: ByteArray? = null
            bridge.onDetectPixelsByte = { _, pixels, _, _, _, _ ->
                seenPixels = pixels.copyOf()
                bridge.nextResultHandle.incrementAndGet()
            }
            val detector = QrcodeDetector(bridge, executor)
            val buffer = ByteBuffer.allocateDirect(128)
            val start = 5
            for (i in raw.indices) buffer.put(start + i, (i + 1).toByte())
            buffer.position(start)
            buffer.limit(start + raw.size)
            val done = CountDownLatch(1)
            detector.detectQRCode(
                buffer, PixelFormat.RGBA, 5, 4, 24, region, InputOwnership.COPY
            ) {
                done.countDown()
            }

            for (i in raw.indices) buffer.put(start + i, 0)
            assertEquals(start, buffer.position())
            assertEquals(start + raw.size, buffer.limit())
            releaseBlocker.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertArrayEquals(expected, seenPixels)
            detector.close()
        }
    }

    @Test
    fun roiBorrowAndCopyReportSameFullImageCoordinates() {
        val region = QrcodeRegion(1, 1, 2, 2)
        val bridge = FakeNativeBridge()
        val borrowHandle = 501L
        val copyHandle = 502L
        bridge.onDetectPixelsByteRoi = {
                _, _, _, _, _, _, _, _, _, _ ->
            borrowHandle
        }
        bridge.onDetectPixelsByte = { _, pixels, _, width, height, stride ->
            assertEquals(region.width * region.height * PixelFormat.GRAY.bytesPerPixel, pixels.size)
            assertEquals(region.width, width)
            assertEquals(region.height, height)
            assertEquals(0, stride)
            copyHandle
        }
        bridge.onGetResultSize = { 1 }
        bridge.onGetResultText = { _, _ -> "QR" }
        bridge.onGetResultPoints = { handle, _ ->
            if (handle == borrowHandle) {
                arrayOf(floatArrayOf(10f, 12f))
            } else {
                arrayOf(floatArrayOf(9f, 11f))
            }
        }
        val detector = QrcodeDetector(bridge, Executor { it.run() })
        val results = CopyOnWriteArrayList<QrcodeResults>()
        val done = CountDownLatch(2)
        val callback = QrcodeDetector.QrcodeCallback { res ->
            results.add(res)
            done.countDown()
        }
        val pixels = ByteArray(5 * 4)
        detector.detectQRCode(
            pixels, PixelFormat.GRAY, 5, 4, 0, region, InputOwnership.BORROW, callback
        )
        detector.detectQRCode(
            pixels, PixelFormat.GRAY, 5, 4, 0, region, InputOwnership.COPY, callback
        )

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(2, results.size)
        results.forEach { assertEquals(QrcodeResults.QrcodeErrorCode.OK, it.errorCode) }
        val points = results.map { it.qrcodeResults!!.single().resultPoints.single() }
        assertEquals(10f, points[0].x)
        assertEquals(12f, points[0].y)
        assertEquals(points[0].x, points[1].x)
        assertEquals(points[0].y, points[1].y)
        assertEquals(2, bridge.decodeCallCount.get())
        detector.close()
    }

    @Test
    fun roiCopyRejectsClosedDetectorAndInvalidRegionBeforeNative() {
        val bridge = FakeNativeBridge()
        val detector = QrcodeDetector(bridge, Executor { it.run() })
        detector.close()
        val region = QrcodeRegion(0, 0, 1, 1)
        val canvas = ByteArray(16)

        val closedArray = awaitCallback { cb ->
            detector.detectQRCode(
                canvas, PixelFormat.GRAY, 4, 4, 0, region, InputOwnership.COPY, cb
            )
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, closedArray.errorCode)

        val closedBuffer = awaitCallback { cb ->
            detector.detectQRCode(
                ByteBuffer.allocateDirect(16),
                PixelFormat.GRAY, 4, 4, 0, region, InputOwnership.COPY, cb
            )
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, closedBuffer.errorCode)

        val invalidRegion = awaitCallback { cb ->
            detector.detectQRCode(
                canvas, PixelFormat.GRAY, 4, 4, 0, QrcodeRegion(4, 0, 1, 1),
                InputOwnership.COPY, cb
            )
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, invalidRegion.errorCode)

        val invalidLayout = awaitCallback { cb ->
            detector.detectQRCode(
                ByteArray(4), PixelFormat.GRAY, 4, 4, 0, region, InputOwnership.COPY, cb
            )
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, invalidLayout.errorCode)

        val nullBitmap = awaitCallback { cb ->
            detector.detectQRCode(null as Bitmap?, region, cb)
        }
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT, nullBitmap.errorCode)

        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
            runBlocking {
                detector.detectQRCode(
                    canvas, PixelFormat.GRAY, 4, 4, 0, region, InputOwnership.COPY
                )
            }.errorCode
        )
        assertEquals(0, bridge.decodeCallCount.get())
    }

    @Test
    fun preCancelledSuspendRoiCopyThrowsCancellationWithoutSnapshotOrNative() {
        withBlockedExecutor { executor, dispatcher, _ ->
            val bridge = FakeNativeBridge()
            val detector = QrcodeDetector(bridge, executor, dispatcher)
            val region = QrcodeRegion(1, 1, 2, 2)

            runBlocking {
                withTimeout(5000) {
                    val arrayCopy = async(start = CoroutineStart.UNDISPATCHED) {
                        coroutineContext.cancel()
                        detector.detectQRCode(
                            ByteArray(16), PixelFormat.GRAY, 4, 4, 0, region,
                            InputOwnership.COPY
                        )
                    }
                    val bufferCopy = async(start = CoroutineStart.UNDISPATCHED) {
                        coroutineContext.cancel()
                        detector.detectQRCode(
                            ByteBuffer.allocateDirect(16), PixelFormat.GRAY, 4, 4, 0,
                            region, InputOwnership.COPY
                        )
                    }

                    for (deferred in listOf(arrayCopy, bufferCopy)) {
                        try {
                            deferred.await()
                            fail("Expected CancellationException")
                        } catch (_: CancellationException) {
                            // Expected before validation or snapshot allocation.
                        }
                    }
                }
            }
            assertEquals(0, bridge.decodeCallCount.get())
            assertTrue(bridge.logs.isEmpty())
        }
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
    fun detectorOptionsAndManagedLogRouteIsolateAndPropagateWithoutRuntimeFallback() {
        val defaults = QrcodeDetectorOptions()
        assertNull(defaults.logger)
        assertFalse(defaults.propagateToRuntime)

        val bridge = FakeNativeBridge()
        val dispatcher = DirectMainThreadDispatcher()
        val isolatedLogger = QrcodeLogger(LogLevel.WARN, bridge, dispatcher)
        val isolatedEvents = CopyOnWriteArrayList<QrcodeLogEvent>()
        isolatedLogger.add { isolatedEvents.add(it) }

        bridge.onGetResultSize = { -1 }
        val isolated = QrcodeDetector(
            bridge,
            Executor { it.run() },
            options = QrcodeDetectorOptions(isolatedLogger, propagateToRuntime = false)
        )
        assertEquals(listOf(401L to 0), bridge.createdWithOptions.toList())

        // parseResult negative size & closed-handle decode & closed COPY snapshot route to custom logger only.
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, isolated.detectQRCodeSync("/tmp/a.png").errorCode)
        isolated.close()
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, isolated.detectQRCodeSync("/tmp/b.png").errorCode)
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE,
            awaitCallback { cb -> isolated.detectQRCode(byteArrayOf(1, 2), InputOwnership.COPY, cb) }.errorCode
        )
        assertTrue(bridge.logs.isEmpty())
        assertEquals(
            listOf("QrcodeResults.parseResult", "detectQRCodeSync(path)", "detectQRCode"),
            isolatedEvents.map { it.operation }
        )

        // Closing the custom logger never falls back to runtime for the existing detector.
        isolatedLogger.close()
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, isolated.detectQRCodeSync("/tmp/c.png").errorCode)
        assertTrue(bridge.logs.isEmpty())

        // propagateToRuntime = true delivers to custom logger first, then runtime bridge.log.
        val propagatedLogger = QrcodeLogger(LogLevel.WARN, bridge, dispatcher)
        val order = CopyOnWriteArrayList<String>()
        propagatedLogger.add { order.add("custom:${it.operation}") }
        val propagated = QrcodeDetector(
            bridge,
            options = QrcodeDetectorOptions(propagatedLogger, propagateToRuntime = true)
        )
        assertEquals(402L to 1, bridge.createdWithOptions.last())
        propagated.close()
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, propagated.detectQRCodeSync("/tmp/d.png").errorCode)
        assertEquals(listOf("custom:detectQRCodeSync(path)"), order.toList())
        assertEquals(1, bridge.logs.size)
        assertEquals("detectQRCodeSync(path)", bridge.logs[0].operation)

        propagatedLogger.close()
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, propagated.detectQRCodeSync("/tmp/e.png").errorCode)
        assertEquals(1, order.size)
        assertEquals(2, bridge.logs.size)
    }

    @Test
    fun sharedLoggerAndClosedLoggerRejectionRespectRouteAndNeverFallBackToRuntime() {
        val bridge = FakeNativeBridge()
        val logger = QrcodeLogger(LogLevel.INFO, bridge, DirectMainThreadDispatcher())
        val d1 = QrcodeDetector(bridge, options = QrcodeDetectorOptions(logger))
        val d2 = QrcodeDetector(bridge, options = QrcodeDetectorOptions(logger))
        assertEquals(listOf(401L to 0, 401L to 0), bridge.createdWithOptions.toList())

        d1.close()
        assertTrue(bridge.releasedLoggers.isEmpty())
        logger.close()
        assertEquals(listOf(401L), bridge.releasedLoggers.toList())

        // Existing d2 keeps working silently without falling back to runtime even when closed.
        assertEquals(QrcodeResults.QrcodeErrorCode.OK, d2.detectQRCodeSync("/tmp/ok.png").errorCode)
        d2.close()
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, d2.detectQRCodeSync("/tmp/closed.png").errorCode)
        assertTrue(bridge.logs.isEmpty())

        // New detector with closed logger throws ERROR_INVALID_HANDLE without calling createDetectorWithOptions.
        try {
            QrcodeDetector(bridge, options = QrcodeDetectorOptions(logger, propagateToRuntime = false))
            fail("Expected QrcodeInitializationException")
        } catch (expected: QrcodeInitializationException) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.errorCode)
        }
        assertEquals(2, bridge.createdWithOptions.size)
        assertTrue(bridge.logs.isEmpty())

        try {
            QrcodeDetector(bridge, options = QrcodeDetectorOptions(logger, propagateToRuntime = true))
            fail("Expected QrcodeInitializationException")
        } catch (expected: QrcodeInitializationException) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, expected.errorCode)
        }
        assertEquals(2, bridge.createdWithOptions.size)
        assertEquals(1, bridge.logs.size)
        assertEquals(LogLevel.ERROR, bridge.logs[0].level)
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, bridge.logs[0].errorCode)
        assertEquals("QrcodeDetector.init", bridge.logs[0].operation)
    }

    @Test
    fun reentrantLoggerCloseInsideCreateDetectorCallbackDefersReleaseUntilBorrowEnds() {
        val bridge = FakeNativeBridge()
        val logger = QrcodeLogger(LogLevel.INFO, bridge, DirectMainThreadDispatcher())
        val releasedInsideCreate = AtomicBoolean(true)
        val events = CopyOnWriteArrayList<QrcodeLogEvent>()

        logger.add { ev ->
            events.add(ev)
            logger.close()
        }
        bridge.onCreateDetectorWithOptions = { loggerHandle, _ ->
            bridge.emitToLogger(
                loggerHandle,
                LogLevel.INFO,
                QrcodeResults.QrcodeErrorCode.OK,
                "zzt_qrcode_create_detector_with_options",
                "detector created"
            )
            releasedInsideCreate.set(bridge.releasedLoggers.isNotEmpty())
            101L
        }

        QrcodeDetector(bridge, options = QrcodeDetectorOptions(logger)).close()
        assertFalse(releasedInsideCreate.get())
        assertTrue(logger.isClosed)
        assertEquals(1, events.size)
        assertEquals(listOf(401L), bridge.releasedLoggers.toList())
    }

    @Test
    fun concurrentLoggerCloseAndDetectorCreationRaceIsSafe() {
        val bridge = FakeNativeBridge()
        val logger = QrcodeLogger(LogLevel.WARN, bridge, DirectMainThreadDispatcher())
        val enteredCreate = CountDownLatch(1)
        val allowCreateReturn = CountDownLatch(1)
        bridge.onCreateDetectorWithOptions = { _, _ ->
            enteredCreate.countDown()
            assertTrue(allowCreateReturn.await(5, TimeUnit.SECONDS))
            202L
        }

        val creator = Thread {
            QrcodeDetector(bridge, options = QrcodeDetectorOptions(logger)).close()
        }
        creator.start()
        assertTrue(enteredCreate.await(5, TimeUnit.SECONDS))

        val closer = Thread { logger.close() }
        closer.start()
        closer.join(5000)
        assertFalse(closer.isAlive)
        assertTrue(bridge.releasedLoggers.isEmpty())

        allowCreateReturn.countDown()
        creator.join(5000)
        assertFalse(creator.isAlive)
        assertEquals(listOf(401L), bridge.releasedLoggers.toList())

        // Multi-round start-gated race between close() and QrcodeDetector(options).
        bridge.onCreateDetectorWithOptions = { _, _ -> 303L }
        repeat(12) {
            val raceLogger = QrcodeLogger(LogLevel.WARN, bridge, DirectMainThreadDispatcher())
            val expectedHandle = bridge.nextLoggerHandle.get()
            val start = CountDownLatch(1)
            val created = AtomicReference<QrcodeDetector>()
            val initError = AtomicReference<QrcodeInitializationException>()

            val tCreate = Thread {
                start.await()
                try {
                    created.set(QrcodeDetector(bridge, options = QrcodeDetectorOptions(raceLogger)))
                } catch (e: QrcodeInitializationException) {
                    initError.set(e)
                }
            }
            val tClose = Thread {
                start.await()
                raceLogger.close()
            }
            tCreate.start()
            tClose.start()
            start.countDown()
            tCreate.join(5000)
            tClose.join(5000)
            assertFalse(tCreate.isAlive)
            assertFalse(tClose.isAlive)

            if (created.get() != null) {
                created.get().close()
            } else {
                assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, initError.get()?.errorCode)
            }
            assertEquals(1, bridge.releasedLoggers.count { it == expectedHandle })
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
