package xyz.zhuzeitou.qrcode

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import xyz.zhuzeitou.qrcode.QrcodeDetector.InputOwnership
import xyz.zhuzeitou.qrcode.QrcodeDetector.PixelFormat
import xyz.zhuzeitou.qrcode.QrcodeDetector.QrcodeCallback
import xyz.zhuzeitou.qrcode.QrcodeDetectorTest.FakeNativeBridge
import xyz.zhuzeitou.qrcode.QrcodeResults.QrcodeErrorCode
import java.nio.ByteBuffer
import java.util.concurrent.Executor

class QrcodeFrameProcessorTest {

    /** Deterministic single-threaded executor: tasks run only when the test drains them. */
    private class ManualExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) {
                tasks.removeFirst().run()
            }
        }

        val pending: Int
            get() = tasks.size
    }

    private fun FakeNativeBridge.returnSingleHello() {
        onGetResultSize = { 1 }
        onGetResultText = { _, _ -> "HELLO" }
        onGetResultPoints = { _, _ -> emptyArray() }
    }

    private fun gray2x2(b0: Int, b1: Int, b2: Int, b3: Int): ByteArray =
        byteArrayOf(b0.toByte(), b1.toByte(), b2.toByte(), b3.toByte())

    private fun newDetector(bridge: FakeNativeBridge): QrcodeDetector =
        QrcodeDetector(bridge, Executor { it.run() })

    private fun newProcessor(
        detector: QrcodeDetector,
        options: QrcodeFrameProcessorOptions = QrcodeFrameProcessorOptions(),
        callback: QrcodeCallback = QrcodeCallback { },
        workerExecutor: Executor,
        clock: () -> Long = { System.nanoTime() },
    ): QrcodeFrameProcessor =
        QrcodeFrameProcessor(detector, options, callback, workerExecutor, clock)

    @Test
    fun defaultsAndSubmitResultClassification() {
        assertTrue(QrcodeFrameSubmitResult.ACCEPTED.isAccepted)
        assertFalse(QrcodeFrameSubmitResult.DROPPED_BUSY.isAccepted)
        assertFalse(QrcodeFrameSubmitResult.DROPPED_THROTTLED.isAccepted)
        assertFalse(QrcodeFrameSubmitResult.DROPPED_CLOSED.isAccepted)
        assertFalse(QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT.isAccepted)

        val options = QrcodeFrameProcessorOptions()
        assertEquals(QrcodeFrameBackpressureStrategy.DROP_IF_BUSY, options.backpressureStrategy)
        assertEquals(0.0, options.maxFps, 0.0)
        assertNull(options.callbackExecutor)

        val bridge = FakeNativeBridge()
        val processor = newProcessor(newDetector(bridge), workerExecutor = ManualExecutor())
        val stats = processor.getStats()
        assertEquals(0L, stats.submittedFrames)
        assertEquals(0L, stats.acceptedFrames)
        assertEquals(0L, stats.processedFrames)
        assertEquals(0L, stats.droppedFrames)
        assertEquals(0L, stats.replacedFrames)
        assertEquals(0L, stats.failedFrames)
        assertEquals(0L, stats.lastProcessingDurationNanos)
        assertEquals(0.0, stats.lastProcessingDurationMs, 0.0)
        assertEquals(0, bridge.decodeCallCount.get())
    }

    @Test
    fun invalidMaxFpsIsRejected() {
        for (value in listOf(-1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            try {
                QrcodeFrameProcessorOptions(maxFps = value)
                fail("Expected IllegalArgumentException for maxFps=$value")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
        QrcodeFrameProcessorOptions(maxFps = 0.0)
        QrcodeFrameProcessorOptions(maxFps = 30.0)
    }

    @Test
    fun rejectedInputsNeverReleaseOrDecode() {
        val bridge = FakeNativeBridge()
        val worker = ManualExecutor()
        val processor = newProcessor(newDetector(bridge), workerExecutor = worker)
        val releases = mutableListOf<String>()
        val release: Runnable = Runnable { releases.add("release") }

        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(null as ByteBuffer?, PixelFormat.GRAY, 2, 2, onRelease = release),
        )
        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(ByteBuffer.allocate(4), PixelFormat.GRAY, 2, 2, onRelease = release),
        )
        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(ByteBuffer.allocateDirect(2), PixelFormat.GRAY, 2, 2, onRelease = release),
        )
        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(null as ByteArray?, PixelFormat.GRAY, 2, 2, onRelease = release),
        )
        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 0, 2, onRelease = release),
        )
        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(ByteArray(3), PixelFormat.GRAY, 2, 2, onRelease = release),
        )
        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 2, 2, stride = 1, onRelease = release),
        )

        assertTrue(releases.isEmpty())
        assertEquals(0, worker.pending)
        assertEquals(0, bridge.decodeCallCount.get())
        val stats = processor.getStats()
        assertEquals(7L, stats.submittedFrames)
        assertEquals(0L, stats.acceptedFrames)
        assertEquals(0L, stats.droppedFrames)
    }

    @Test
    fun invalidRoiIsRejectedBeforeSnapshotGateOrRelease() {
        val bridge = FakeNativeBridge()
        val worker = ManualExecutor()
        val processor = newProcessor(newDetector(bridge), workerExecutor = worker)
        val releases = mutableListOf<String>()
        val release = Runnable { releases.add("release") }
        val invalid = QrcodeRegion(3, 0, 2, 1)

        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(
                gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 2, 2, stride = 0, region = invalid,
                ownership = InputOwnership.COPY, onRelease = release,
            ),
        )
        assertEquals(
            QrcodeFrameSubmitResult.REJECTED_INVALID_ARGUMENT,
            processor.submit(
                ByteBuffer.allocateDirect(4), PixelFormat.GRAY, 2, 2, stride = 0,
                region = invalid, ownership = InputOwnership.COPY, onRelease = release,
            ),
        )
        assertTrue(releases.isEmpty())
        assertEquals(0, worker.pending)
        assertEquals(0, bridge.decodeCallCount.get())
        val stats = processor.getStats()
        assertEquals(2L, stats.submittedFrames)
        assertEquals(0L, stats.acceptedFrames)
        assertEquals(0L, stats.droppedFrames)
    }

    @Test
    fun roiCopySnapshotsOnlyRegionBytesAndReleasesBeforeDecode() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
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
        val worker = ManualExecutor()
        val events = mutableListOf<String>()
        val processor = newProcessor(
            newDetector(bridge),
            workerExecutor = worker,
            callback = QrcodeCallback { events.add("callback") },
        )
        val raw = ByteArray(92) { (it + 1).toByte() }
        val region = QrcodeRegion(1, 1, 3, 2)
        val expected = ByteArray(region.width * region.height * PixelFormat.RGBA.bytesPerPixel)
        var index = 0
        for (row in 0 until region.height) {
            for (col in 0 until region.width * PixelFormat.RGBA.bytesPerPixel) {
                expected[index++] = raw[(region.y + row) * 24 + region.x * 4 + col]
            }
        }

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(
                raw, PixelFormat.RGBA, 5, 4, stride = 24, region = region,
                ownership = InputOwnership.COPY,
                onRelease = Runnable { events.add("release") },
            ),
        )
        assertEquals(listOf("release"), events)
        raw.fill(0)
        worker.runAll()
        assertEquals(listOf("release", "callback"), events)
        assertArrayEquals(expected, seenPixels)
        assertEquals(3, seenWidth)
        assertEquals(2, seenHeight)
        assertEquals(0, seenStride)

        // BORROW keeps the caller's source and releases only after the frame decodes.
        var seenRegion: QrcodeRegion? = null
        bridge.onDetectPixelsByteRoi = { _, _, _, _, _, _, x, y, w, h ->
            seenRegion = QrcodeRegion(x, y, w, h)
            bridge.nextResultHandle.incrementAndGet()
        }
        val borrowEvents = mutableListOf<String>()
        val borrowWorker = ManualExecutor()
        val borrowProcessor = newProcessor(
            newDetector(bridge),
            workerExecutor = borrowWorker,
            callback = QrcodeCallback { borrowEvents.add("callback") },
        )
        val borrowRegion = QrcodeRegion(1, 0, 1, 2)
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            borrowProcessor.submit(
                gray2x2(5, 6, 7, 8), PixelFormat.GRAY, 2, 2, stride = 0,
                region = borrowRegion, onRelease = Runnable { borrowEvents.add("release") },
            ),
        )
        assertTrue(borrowEvents.isEmpty())
        borrowWorker.runAll()
        assertEquals(listOf("release", "callback"), borrowEvents)
        assertEquals(borrowRegion, seenRegion)
    }

    @Test
    fun roiCopyDirectBufferSnapshotsOnlyRegionBytesAndPreservesBounds() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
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
        val worker = ManualExecutor()
        val processor = newProcessor(newDetector(bridge), workerExecutor = worker)
        val raw = ByteArray(92) { (it + 1).toByte() }
        val region = QrcodeRegion(1, 1, 3, 2)
        val expected = ByteArray(region.width * region.height * PixelFormat.RGBA.bytesPerPixel)
        var index = 0
        for (row in 0 until region.height) {
            for (col in 0 until region.width * PixelFormat.RGBA.bytesPerPixel) {
                expected[index++] = raw[(region.y + row) * 24 + region.x * 4 + col]
            }
        }
        val buffer = ByteBuffer.allocateDirect(128)
        val start = 5
        for (i in raw.indices) buffer.put(start + i, raw[i])
        buffer.position(start)
        buffer.limit(start + raw.size)

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(
                buffer, PixelFormat.RGBA, 5, 4, stride = 24, region = region,
                ownership = InputOwnership.COPY,
            ),
        )
        assertEquals(start, buffer.position())
        assertEquals(start + raw.size, buffer.limit())
        for (i in raw.indices) buffer.put(start + i, 0)
        worker.runAll()
        assertArrayEquals(expected, seenPixels)
        assertEquals(3, seenWidth)
        assertEquals(2, seenHeight)
        assertEquals(0, seenStride)
    }

    @Test
    fun roiCopyIsGatedBeforeSnapshotAndRelease() {
        val busyBridge = FakeNativeBridge().apply { returnSingleHello() }
        val busyWorker = ManualExecutor()
        val busyProcessor = newProcessor(newDetector(busyBridge), workerExecutor = busyWorker)
        var busyReleased = false
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            busyProcessor.submit(
                gray2x2(1, 0, 0, 0), PixelFormat.GRAY, 2, 2, stride = 0,
                region = QrcodeRegion(0, 0, 1, 1),
            ),
        )
        assertEquals(
            QrcodeFrameSubmitResult.DROPPED_BUSY,
            busyProcessor.submit(
                gray2x2(2, 0, 0, 0), PixelFormat.GRAY, 2, 2, stride = 0,
                region = QrcodeRegion(0, 0, 2, 1), ownership = InputOwnership.COPY,
                onRelease = Runnable { busyReleased = true },
            ),
        )
        assertFalse(busyReleased)
        assertEquals(0, busyBridge.decodeCallCount.get())
        busyWorker.runAll()
        assertEquals(1, busyBridge.decodeCallCount.get())

        var clockNanos = 0L
        val throttleBridge = FakeNativeBridge().apply { returnSingleHello() }
        val throttleWorker = ManualExecutor()
        val throttleProcessor = newProcessor(
            newDetector(throttleBridge),
            QrcodeFrameProcessorOptions(maxFps = 10.0),
            workerExecutor = throttleWorker,
            clock = { clockNanos },
        )
        var throttledReleased = false
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            throttleProcessor.submit(
                gray2x2(1, 0, 0, 0), PixelFormat.GRAY, 2, 2, stride = 0,
                region = QrcodeRegion(0, 0, 1, 1),
            ),
        )
        clockNanos = 50_000_000L
        assertEquals(
            QrcodeFrameSubmitResult.DROPPED_THROTTLED,
            throttleProcessor.submit(
                gray2x2(2, 0, 0, 0), PixelFormat.GRAY, 2, 2, stride = 0,
                region = QrcodeRegion(0, 0, 2, 1), ownership = InputOwnership.COPY,
                onRelease = Runnable { throttledReleased = true },
            ),
        )
        assertFalse(throttledReleased)
        assertEquals(0, throttleBridge.decodeCallCount.get())
        throttleWorker.runAll()
        assertEquals(1, throttleBridge.decodeCallCount.get())

        val closedBridge = FakeNativeBridge()
        val closedProcessor = newProcessor(newDetector(closedBridge), workerExecutor = ManualExecutor())
        closedProcessor.close()
        var closedReleased = false
        assertEquals(
            QrcodeFrameSubmitResult.DROPPED_CLOSED,
            closedProcessor.submit(
                gray2x2(1, 0, 0, 0), PixelFormat.GRAY, 2, 2, stride = 0,
                region = QrcodeRegion(0, 0, 1, 1), ownership = InputOwnership.COPY,
                onRelease = Runnable { closedReleased = true },
            ),
        )
        assertFalse(closedReleased)
        assertEquals(0, closedBridge.decodeCallCount.get())
    }

    @Test
    fun keepLatestReplacesPendingRoiAndReleasesSuperseded() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val decodedRegions = mutableListOf<QrcodeRegion>()
        bridge.onDetectPixelsByteRoi = { _, _, _, _, _, _, x, y, w, h ->
            decodedRegions.add(QrcodeRegion(x, y, w, h))
            bridge.nextResultHandle.incrementAndGet()
        }
        val worker = ManualExecutor()
        val processor = newProcessor(
            newDetector(bridge),
            QrcodeFrameProcessorOptions(
                backpressureStrategy = QrcodeFrameBackpressureStrategy.KEEP_LATEST
            ),
            workerExecutor = worker,
        )
        val releases = mutableListOf<String>()
        val regionA = QrcodeRegion(0, 0, 1, 1)
        val regionB = QrcodeRegion(0, 0, 2, 1)
        val regionC = QrcodeRegion(0, 0, 1, 2)

        fun submit(input: ByteArray, region: QrcodeRegion, name: String) = processor.submit(
            input, PixelFormat.GRAY, 2, 2, stride = 0, region = region,
            onRelease = Runnable { releases.add(name) },
        )

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            submit(gray2x2(1, 0, 0, 0), regionA, "a"),
        )
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            submit(gray2x2(2, 0, 0, 0), regionB, "b"),
        )
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            submit(gray2x2(3, 0, 0, 0), regionC, "c"),
        )
        assertEquals(listOf("b"), releases)
        assertEquals(1, worker.pending)

        worker.runAll()
        assertEquals(listOf(regionA, regionC), decodedRegions)
        assertEquals(listOf("b", "a", "c"), releases)
        val stats = processor.getStats()
        assertEquals(3L, stats.submittedFrames)
        assertEquals(3L, stats.acceptedFrames)
        assertEquals(2L, stats.processedFrames)
        assertEquals(1L, stats.replacedFrames)
        assertEquals(0L, stats.droppedFrames)
    }

    @Test
    fun dropIfBusyDropsWithoutDecodeOrRelease() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val worker = ManualExecutor()
        val processor = newProcessor(
            newDetector(bridge),
            QrcodeFrameProcessorOptions(backpressureStrategy = QrcodeFrameBackpressureStrategy.DROP_IF_BUSY),
            workerExecutor = worker,
        )
        val releases = mutableListOf<String>()
        val release1: Runnable = Runnable { releases.add("release1") }
        val release2: Runnable = Runnable { releases.add("release2") }

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(1, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = release1),
        )
        assertEquals(
            QrcodeFrameSubmitResult.DROPPED_BUSY,
            processor.submit(gray2x2(2, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = release2),
        )
        // A dropped COPY frame is gated before snapshotting; its release is never invoked.
        assertEquals(
            QrcodeFrameSubmitResult.DROPPED_BUSY,
            processor.submit(
                ByteBuffer.allocateDirect(4),
                PixelFormat.GRAY,
                2,
                2,
                ownership = InputOwnership.COPY,
                onRelease = release2,
            ),
        )
        assertTrue(releases.isEmpty())
        assertEquals(0, bridge.decodeCallCount.get())

        worker.runAll()

        assertEquals(listOf("release1"), releases)
        val stats = processor.getStats()
        assertEquals(3L, stats.submittedFrames)
        assertEquals(1L, stats.acceptedFrames)
        assertEquals(1L, stats.processedFrames)
        assertEquals(2L, stats.droppedFrames)
        assertEquals(1, bridge.decodeCallCount.get())
    }

    @Test
    fun keepLatestReplacesPendingAndReleasesSupersededImmediately() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val events = mutableListOf<String>()
        bridge.onDetectPixelsByte = { _, pixels, _, _, _, _ ->
            events.add("decode${pixels[0]}")
            bridge.nextResultHandle.incrementAndGet()
        }
        val worker = ManualExecutor()
        val processor = newProcessor(
            newDetector(bridge),
            QrcodeFrameProcessorOptions(backpressureStrategy = QrcodeFrameBackpressureStrategy.KEEP_LATEST),
            callback = QrcodeCallback { results ->
                assertEquals(QrcodeErrorCode.OK, results.errorCode)
                events.add("callback")
            },
            workerExecutor = worker,
        )

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(1, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = Runnable { events.add("release1") }),
        )
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(2, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = Runnable { events.add("release2") }),
        )
        // Third frame supersedes the second while the first is still in flight.
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(3, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = Runnable { events.add("release3") }),
        )
        assertEquals(listOf("release2"), events)
        assertEquals(1, worker.pending)

        worker.runAll()

        assertEquals(
            listOf("release2", "decode1", "release1", "callback", "decode3", "release3", "callback"),
            events,
        )
        val stats = processor.getStats()
        assertEquals(3L, stats.submittedFrames)
        assertEquals(3L, stats.acceptedFrames)
        assertEquals(2L, stats.processedFrames)
        assertEquals(1L, stats.replacedFrames)
        assertEquals(0L, stats.droppedFrames)
    }

    @Test
    fun copyReleaseIsInvokedOnceEvenWhenPendingFrameIsReplaced() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val worker = ManualExecutor()
        val processor = newProcessor(
            newDetector(bridge),
            QrcodeFrameProcessorOptions(backpressureStrategy = QrcodeFrameBackpressureStrategy.KEEP_LATEST),
            workerExecutor = worker,
        )
        var copyReleaseCount = 0
        val copyRelease: Runnable = Runnable { copyReleaseCount++ }

        // First frame occupies the worker.
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(1, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = Runnable { }),
        )
        // COPY frame is accepted while busy; its release runs immediately on acceptance.
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(
                gray2x2(2, 0, 0, 0),
                PixelFormat.GRAY,
                2,
                2,
                ownership = InputOwnership.COPY,
                onRelease = copyRelease,
            ),
        )
        assertEquals(1, copyReleaseCount)
        // Replacing the pending COPY frame must not release it a second time.
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(3, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = Runnable { }),
        )
        worker.runAll()
        assertEquals(1, copyReleaseCount)
        assertEquals(1L, processor.getStats().replacedFrames)
    }

    @Test
    fun maxFpsThrottlesUsingMonotonicClock() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        var clockNanos = 0L
        val processor = newProcessor(
            newDetector(bridge),
            QrcodeFrameProcessorOptions(maxFps = 10.0),
            workerExecutor = Executor { it.run() },
            clock = { clockNanos },
        )
        fun submitAt(nanos: Long): QrcodeFrameSubmitResult {
            clockNanos = nanos
            return processor.submit(gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 2, 2)
        }

        assertEquals(QrcodeFrameSubmitResult.ACCEPTED, submitAt(0L))
        assertEquals(QrcodeFrameSubmitResult.DROPPED_THROTTLED, submitAt(50_000_000L))
        assertEquals(QrcodeFrameSubmitResult.ACCEPTED, submitAt(100_000_000L))
        assertEquals(QrcodeFrameSubmitResult.DROPPED_THROTTLED, submitAt(150_000_000L))
        assertEquals(QrcodeFrameSubmitResult.ACCEPTED, submitAt(200_000_000L))

        val stats = processor.getStats()
        assertEquals(5L, stats.submittedFrames)
        assertEquals(3L, stats.acceptedFrames)
        assertEquals(2L, stats.droppedFrames)
        assertEquals(3L, stats.processedFrames)
        assertEquals(3, bridge.decodeCallCount.get())
    }

    @Test
    fun copySnapshotsBeforeMutationWhileBorrowSeesMutation() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val captured = mutableListOf<ByteArray>()
        bridge.onDetectPixelsByte = { _, pixels, _, _, _, _ ->
            captured.add(pixels.copyOf())
            bridge.nextResultHandle.incrementAndGet()
        }

        // COPY: mutation after submit must not affect the snapshot; release runs before decode.
        val copyWorker = ManualExecutor()
        val copyEvents = mutableListOf<String>()
        val copyProcessor = newProcessor(
            newDetector(bridge),
            workerExecutor = copyWorker,
            callback = QrcodeCallback { copyEvents.add("callback") },
        )
        val copyInput = gray2x2(1, 2, 3, 4)
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            copyProcessor.submit(
                copyInput,
                PixelFormat.GRAY,
                2,
                2,
                ownership = InputOwnership.COPY,
                onRelease = Runnable { copyEvents.add("release") },
            ),
        )
        assertEquals(listOf("release"), copyEvents)
        copyInput.fill(9.toByte())
        copyWorker.runAll()
        assertEquals(listOf("release", "callback"), copyEvents)
        assertEquals(listOf(1, 2, 3, 4), captured.last().map { it.toInt() })

        // BORROW: mutation before the worker runs is observed by the decode.
        val borrowWorker = ManualExecutor()
        val borrowProcessor = newProcessor(newDetector(bridge), workerExecutor = borrowWorker)
        val borrowInput = gray2x2(5, 6, 7, 8)
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            borrowProcessor.submit(borrowInput, PixelFormat.GRAY, 2, 2),
        )
        borrowInput.fill(9.toByte())
        borrowWorker.runAll()
        assertEquals(listOf(9, 9, 9, 9), captured.last().map { it.toInt() })
    }

    @Test
    fun callbackExceptionDoesNotStopDrainLoop() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val worker = ManualExecutor()
        var attempts = 0
        val delivered = mutableListOf<QrcodeResults>()
        val processor = newProcessor(
            newDetector(bridge),
            QrcodeFrameProcessorOptions(backpressureStrategy = QrcodeFrameBackpressureStrategy.KEEP_LATEST),
            callback = QrcodeCallback { results ->
                attempts++
                if (attempts == 1) throw IllegalStateException("callback boom")
                delivered.add(results)
            },
            workerExecutor = worker,
        )

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(1, 0, 0, 0), PixelFormat.GRAY, 2, 2),
        )
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(2, 0, 0, 0), PixelFormat.GRAY, 2, 2),
        )
        worker.runAll()

        assertEquals(2, attempts)
        assertEquals(1, delivered.size)
        assertEquals(QrcodeErrorCode.OK, delivered.single().errorCode)
        assertEquals(2L, processor.getStats().processedFrames)
    }

    @Test
    fun closeBeforeDispatchedCallbackSuppressesResult() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val callbackExecutor = ManualExecutor()
        var delivered = 0
        val processor = newProcessor(
            newDetector(bridge),
            QrcodeFrameProcessorOptions(callbackExecutor = callbackExecutor),
            callback = QrcodeCallback { delivered++ },
            workerExecutor = Executor { it.run() },
        )

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 2, 2),
        )
        // Decode finished and posted the callback, but the executor has not run it yet.
        assertEquals(1, callbackExecutor.pending)
        assertEquals(0, delivered)

        processor.close()
        callbackExecutor.runAll()

        assertEquals(0, delivered)
        assertEquals(1L, processor.getStats().processedFrames)
    }

    @Test
    fun closeReleasesPendingFrameSuppressesInFlightCallbackAndKeepsDetectorOpen() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val worker = ManualExecutor()
        val events = mutableListOf<String>()
        bridge.onDetectPixelsByte = { _, pixels, _, _, _, _ ->
            events.add("decode${pixels[0]}")
            bridge.nextResultHandle.incrementAndGet()
        }
        val detector = newDetector(bridge)
        val processor = newProcessor(
            detector,
            QrcodeFrameProcessorOptions(backpressureStrategy = QrcodeFrameBackpressureStrategy.KEEP_LATEST),
            callback = QrcodeCallback { events.add("callback") },
            workerExecutor = worker,
        )

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(1, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = Runnable { events.add("release1") }),
        )
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(2, 0, 0, 0), PixelFormat.GRAY, 2, 2, onRelease = Runnable { events.add("release2") }),
        )

        processor.close()

        assertTrue(processor.isClosed())
        assertFalse(detector.isClosed)
        assertEquals(listOf("release2"), events)

        worker.runAll()

        // In-flight frame finishes and is released, but its callback is suppressed after close.
        assertEquals(listOf("release2", "decode1", "release1"), events)
        val stats = processor.getStats()
        assertEquals(2L, stats.submittedFrames)
        assertEquals(2L, stats.acceptedFrames)
        assertEquals(1L, stats.processedFrames)
        assertEquals(0L, stats.droppedFrames)

        // The borrowed detector remains usable.
        assertEquals(
            QrcodeErrorCode.OK,
            detector.detectQRCodeSync(gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 2, 2).errorCode,
        )
    }

    @Test
    fun closeIsIdempotentAndRejectsFurtherSubmissions() {
        val bridge = FakeNativeBridge()
        val detector = newDetector(bridge)
        val processor = newProcessor(detector, workerExecutor = ManualExecutor())
        val release = Runnable { fail("non-accepted submission must never release") }

        processor.close()
        processor.close()
        assertTrue(processor.isClosed())
        assertFalse(detector.isClosed)

        assertEquals(
            QrcodeFrameSubmitResult.DROPPED_CLOSED,
            processor.submit(gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 2, 2, onRelease = release),
        )
        assertEquals(0, bridge.decodeCallCount.get())
        assertEquals(1L, processor.getStats().droppedFrames)
        assertEquals(1L, processor.getStats().submittedFrames)
    }

    @Test
    fun closedDetectorDropsSubmissions() {
        val bridge = FakeNativeBridge()
        val detector = newDetector(bridge)
        detector.close()
        val processor = newProcessor(detector, workerExecutor = ManualExecutor())
        val release = Runnable { fail("closed submission must never release") }

        assertEquals(
            QrcodeFrameSubmitResult.DROPPED_CLOSED,
            processor.submit(gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 2, 2, onRelease = release),
        )
        assertEquals(0, bridge.decodeCallCount.get())
        assertEquals(1L, processor.getStats().droppedFrames)
    }

    @Test
    fun directByteBufferBorrowPreservesBoundsAndPassesOffset() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        val buffer = ByteBuffer.allocateDirect(8)
        buffer.position(2)
        buffer.limit(6)
        var offset = -1
        var length = -1
        var format = -1
        var stride = -1
        bridge.onDetectPixelsBuffer = { _, _, f, _, _, s, o, l ->
            format = f
            stride = s
            offset = o
            length = l
            bridge.nextResultHandle.incrementAndGet()
        }
        val worker = ManualExecutor()
        val processor = newProcessor(newDetector(bridge), workerExecutor = worker)

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(buffer, PixelFormat.GRAY, 2, 2),
        )
        // Caller bounds are untouched by submission.
        assertEquals(2, buffer.position())
        assertEquals(6, buffer.limit())

        worker.runAll()
        assertEquals(2, buffer.position())
        assertEquals(6, buffer.limit())
        assertEquals(offset, 2)
        assertEquals(length, 4)
        assertEquals(format, PixelFormat.GRAY.nativeValue)
        assertEquals(stride, 0)
    }

    @Test
    fun statsTrackDurationsAndFailures() {
        val bridge = FakeNativeBridge().apply { returnSingleHello() }
        var clockNanos = 0L
        bridge.onDetectPixelsByte = { _, _, _, _, _, _ ->
            clockNanos += 2_000_000L
            bridge.nextResultHandle.incrementAndGet()
        }
        val worker = ManualExecutor()
        val processor = newProcessor(
            newDetector(bridge),
            workerExecutor = worker,
            clock = { clockNanos },
        )

        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(1, 2, 3, 4), PixelFormat.GRAY, 2, 2),
        )
        worker.runAll()
        var stats = processor.getStats()
        assertEquals(1L, stats.processedFrames)
        assertEquals(0L, stats.failedFrames)
        assertEquals(2_000_000L, stats.lastProcessingDurationNanos)
        assertEquals(2.0, stats.lastProcessingDurationMs, 1e-9)

        bridge.lastErrorCode = QrcodeErrorCode.ERROR_INVALID_ARGUMENT.value
        assertEquals(
            QrcodeFrameSubmitResult.ACCEPTED,
            processor.submit(gray2x2(5, 6, 7, 8), PixelFormat.GRAY, 2, 2),
        )
        worker.runAll()
        stats = processor.getStats()
        assertEquals(2L, stats.submittedFrames)
        assertEquals(2L, stats.acceptedFrames)
        assertEquals(2L, stats.processedFrames)
        assertEquals(1L, stats.failedFrames)
        assertEquals(2_000_000L, stats.lastProcessingDurationNanos)
    }
}
