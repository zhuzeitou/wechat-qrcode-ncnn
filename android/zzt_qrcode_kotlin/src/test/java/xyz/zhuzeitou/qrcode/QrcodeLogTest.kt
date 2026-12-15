package xyz.zhuzeitou.qrcode

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class QrcodeLogTest {

    private data class MethodSignature(
        val name: String,
        val params: List<Class<*>>,
        val returnType: Class<*>
    )

    private class FakeSinkBackend : SinkBackend {
        private data class Entry(val sink: ManagedLogSink, val token: Long, var minLevel: Int)

        private val lock = Any()
        private val entries = LinkedHashMap<Long, Entry>()
        private val pendingDestroys = ArrayDeque<Pair<ManagedLogSink, Long>>()
        private var nextSinkId = 1L
        private var callbackDepth = 0

        val addCalls = AtomicInteger(0)
        val removeCalls = AtomicInteger(0)
        val setLevelCalls = AtomicInteger(0)
        @Volatile var lastMinLevel: Int = -1
        @Volatile var addError: Int = 0
        @Volatile var removeError: Int = 0
        @Volatile var setLevelError: Int = 0
        @Volatile var delayDestroyInCallback: Boolean = false
        @Volatile var onAdd: (() -> Unit)? = null
        @Volatile var onRemove: (() -> Unit)? = null

        fun activeCount(): Int = synchronized(lock) { entries.size }

        override fun addSink(sink: ManagedLogSink, lifetimeToken: Long, minLevel: Int, outSinkId: LongArray): Int {
            addCalls.incrementAndGet()
            lastMinLevel = minLevel
            onAdd?.invoke()
            val err = addError
            if (err != 0) return err
            synchronized(lock) {
                val id = nextSinkId++
                entries[id] = Entry(sink, lifetimeToken, minLevel)
                outSinkId[0] = id
            }
            return 0
        }

        override fun removeSink(sinkId: Long): Int {
            removeCalls.incrementAndGet()
            onRemove?.invoke()
            val err = removeError
            if (err != 0) return err
            val removed: Entry
            val defer: Boolean
            synchronized(lock) {
                removed = entries.remove(sinkId)
                    ?: return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
                defer = delayDestroyInCallback && callbackDepth > 0
                if (defer) pendingDestroys.addLast(removed.sink to removed.token)
            }
            if (!defer) {
                removed.sink.onNativeSinkDestroyed(removed.token)
            }
            return 0
        }

        override fun setSinkLevel(sinkId: Long, minLevel: Int): Int {
            setLevelCalls.incrementAndGet()
            lastMinLevel = minLevel
            val err = setLevelError
            if (err != 0) return err
            synchronized(lock) {
                val entry = entries[sinkId]
                    ?: return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
                entry.minLevel = minLevel
            }
            return 0
        }

        fun dispatchNative(sink: ManagedLogSink, event: QrcodeLogEvent) {
            synchronized(lock) { callbackDepth++ }
            try {
                sink.dispatchFromNative(
                    event.level.nativeValue,
                    event.errorCode.value,
                    event.detectorId,
                    event.resultId,
                    event.operation,
                    event.message
                )
            } finally {
                val destroys = ArrayList<Pair<ManagedLogSink, Long>>()
                synchronized(lock) {
                    if (--callbackDepth == 0) {
                        while (pendingDestroys.isNotEmpty()) {
                            destroys.add(pendingDestroys.removeFirst())
                        }
                    }
                }
                for ((target, token) in destroys) {
                    target.onNativeSinkDestroyed(token)
                }
            }
        }
    }

    private class ManualMainThreadDispatcher(
        @Volatile var mainThread: Boolean = false
    ) : MainThreadDispatcher {
        private val queue = ArrayDeque<Runnable>()

        override fun isMainThread(): Boolean = mainThread

        override fun post(task: Runnable): Boolean {
            synchronized(queue) { queue.addLast(task) }
            return true
        }

        fun pendingCount(): Int = synchronized(queue) { queue.size }

        fun drainAll(): Int {
            var count = 0
            while (true) {
                val task = synchronized(queue) { if (queue.isEmpty()) null else queue.removeFirst() } ?: break
                task.run()
                count++
            }
            return count
        }
    }

    private class LoggerTestBridge : NativeBridge {
        private data class SinkEntry(val loggerHandle: Long, val sink: ManagedLogSink, val token: Long, var level: Int)

        private val lock = Any()
        private val sinks = LinkedHashMap<Long, SinkEntry>()
        private var nextSinkId = 1L
        private var callbackDepth = 0
        private val pendingDestroys = ArrayDeque<Pair<ManagedLogSink, Long>>()

        var nextLoggerHandle = 500L
        var createLoggerError = 0
        var releaseLoggerError = 0
        var delayDestroyInCallback = false
        val createdLoggers = CopyOnWriteArrayList<Long>()
        val releasedLoggers = CopyOnWriteArrayList<Long>()
        val addSinkLoggers = CopyOnWriteArrayList<Long>()
        val removeSinkLoggers = CopyOnWriteArrayList<Long>()
        val setLevelLoggers = CopyOnWriteArrayList<Pair<Long, Int>>()

        override fun createLogger(outHandle: LongArray): Int {
            outHandle[0] = nextLoggerHandle
            if (nextLoggerHandle != 0L) createdLoggers.add(nextLoggerHandle)
            return createLoggerError
        }

        override fun releaseLogger(loggerHandle: Long): Int {
            releasedLoggers.add(loggerHandle)
            return releaseLoggerError
        }

        override fun addLogSink(
            loggerHandle: Long,
            sink: Any,
            lifetimeToken: Long,
            minLevel: Int,
            outSinkId: LongArray
        ): Int {
            addSinkLoggers.add(loggerHandle)
            synchronized(lock) {
                val id = nextSinkId++
                sinks[id] = SinkEntry(loggerHandle, sink as ManagedLogSink, lifetimeToken, minLevel)
                outSinkId[0] = id
            }
            return 0
        }

        override fun removeLogSink(loggerHandle: Long, sinkId: Long): Int {
            removeSinkLoggers.add(loggerHandle)
            val entry: SinkEntry
            val defer: Boolean
            synchronized(lock) {
                entry = sinks.remove(sinkId)
                    ?: return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
                defer = delayDestroyInCallback && callbackDepth > 0
                if (defer) pendingDestroys.addLast(entry.sink to entry.token)
            }
            if (!defer) {
                entry.sink.onNativeSinkDestroyed(entry.token)
            }
            return 0
        }

        override fun setLogSinkLevel(loggerHandle: Long, sinkId: Long, minLevel: Int): Int {
            setLevelLoggers.add(loggerHandle to minLevel)
            synchronized(lock) {
                val entry = sinks[sinkId]
                    ?: return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
                entry.level = minLevel
            }
            return 0
        }

        fun dispatchNativeToAll(level: LogLevel, operation: String, message: String, detectorId: Long = 11L) {
            val snapshot = synchronized(lock) {
                callbackDepth++
                sinks.values.toList()
            }
            try {
                for (entry in snapshot) {
                    if (level.nativeValue >= entry.level) {
                        entry.sink.dispatchFromNative(level.nativeValue, 0, detectorId, 0L, operation, message)
                    }
                }
            } finally {
                val destroys = ArrayList<Pair<ManagedLogSink, Long>>()
                synchronized(lock) {
                    if (--callbackDepth == 0) {
                        while (pendingDestroys.isNotEmpty()) {
                            destroys.add(pendingDestroys.removeFirst())
                        }
                    }
                }
                for ((target, token) in destroys) {
                    target.onNativeSinkDestroyed(token)
                }
            }
        }

        override fun createDetector(): Long = throw AssertionError("unexpected createDetector")
        override fun createDetectorWithOptions(loggerHandle: Long, logFlags: Int): Long =
            throw AssertionError("unexpected createDetectorWithOptions")
        override fun releaseDetector(nativeDetector: Long): Unit =
            throw AssertionError("unexpected releaseDetector")
        override fun detectAndDecodePath(nativeDetector: Long, path: String): Long =
            throw AssertionError("unexpected detectAndDecodePath")
        override fun detectAndDecodeData(nativeDetector: Long, data: ByteArray): Long =
            throw AssertionError("unexpected detectAndDecodeData")
        override fun detectAndDecodePixels(
            nativeDetector: Long, pixels: ByteArray, format: Int, width: Int, height: Int, stride: Int
        ): Long = throw AssertionError("unexpected detectAndDecodePixels(ByteArray)")
        override fun detectAndDecodePixels(
            nativeDetector: Long, pixels: IntArray, format: Int, width: Int, height: Int, stride: Int
        ): Long = throw AssertionError("unexpected detectAndDecodePixels(IntArray)")
        override fun detectAndDecodePixels(
            nativeDetector: Long,
            pixels: ByteBuffer,
            format: Int,
            width: Int,
            height: Int,
            stride: Int,
            offset: Int,
            length: Int
        ): Long = throw AssertionError("unexpected detectAndDecodePixels(ByteBuffer)")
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
        ): Long = throw AssertionError("unexpected detectAndDecodePixelsRoi(ByteArray)")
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
        ): Long = throw AssertionError("unexpected detectAndDecodePixelsRoi(IntArray)")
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
        ): Long = throw AssertionError("unexpected detectAndDecodePixelsRoi(ByteBuffer)")
        override fun detectAndDecodeBitmapRoi(
            nativeDetector: Long,
            bitmap: Bitmap,
            x: Int,
            y: Int,
            regionWidth: Int,
            regionHeight: Int
        ): Long = throw AssertionError("unexpected detectAndDecodeBitmapRoi")
        override fun detectAndDecodeBitmap(nativeDetector: Long, bitmap: Bitmap): Long =
            throw AssertionError("unexpected detectAndDecodeBitmap")
        override fun isNativeBitmapSupported(): Boolean =
            throw AssertionError("unexpected isNativeBitmapSupported")
        override fun releaseResult(nativeResult: Long): Unit =
            throw AssertionError("unexpected releaseResult")
        override fun getResultSize(nativeResult: Long): Int =
            throw AssertionError("unexpected getResultSize")
        override fun getResultText(nativeResult: Long, index: Int): String? =
            throw AssertionError("unexpected getResultText")
        override fun getResultPoints(nativeResult: Long, index: Int): Array<FloatArray>? =
            throw AssertionError("unexpected getResultPoints")
        override fun getLastError(): Int = throw AssertionError("unexpected getLastError")
        override fun log(
            level: LogLevel, errorCode: QrcodeResults.QrcodeErrorCode, operation: String, message: String
        ) = throw AssertionError("unexpected runtime log")
    }

    private fun event(
        level: LogLevel,
        errorCode: QrcodeResults.QrcodeErrorCode = QrcodeResults.QrcodeErrorCode.OK,
        operation: String = "op",
        message: String = "msg",
        detectorId: Long = 1L,
        resultId: Long = 0L
    ) = QrcodeLogEvent(level, errorCode, operation, message, detectorId, resultId)

    @Test
    fun nativeLibHasExact24NativeMethodsAnd2StaticCallbacksWithoutMangling() {
        val clazz = Class.forName("xyz.zhuzeitou.qrcode.NativeLib", false, QrcodeLogTest::class.java.classLoader)
        val nonSynthetic = clazz.declaredMethods.filter { !it.isSynthetic }
        assertTrue(
            "Unexpected mangled or obsolete method names: ${nonSynthetic.map { it.name }}",
            nonSynthetic.none { it.name.contains('$') || it.name == "configureLogSink" }
        )

        val expectedNative = setOf(
            MethodSignature("createDetector", emptyList(), java.lang.Long.TYPE),
            MethodSignature("createDetectorWithOptions", listOf(java.lang.Long.TYPE, Integer.TYPE), java.lang.Long.TYPE),
            MethodSignature("releaseDetector", listOf(java.lang.Long.TYPE), Void.TYPE),
            MethodSignature("detectAndDecodePath", listOf(java.lang.Long.TYPE, String::class.java), java.lang.Long.TYPE),
            MethodSignature("detectAndDecodeData", listOf(java.lang.Long.TYPE, ByteArray::class.java), java.lang.Long.TYPE),
            MethodSignature(
                "detectAndDecodePixels",
                listOf(java.lang.Long.TYPE, ByteArray::class.java, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE),
                java.lang.Long.TYPE
            ),
            MethodSignature(
                "detectAndDecodePixels",
                listOf(java.lang.Long.TYPE, IntArray::class.java, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE),
                java.lang.Long.TYPE
            ),
            MethodSignature(
                "detectAndDecodePixels",
                listOf(
                    java.lang.Long.TYPE, ByteBuffer::class.java,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE
                ),
                java.lang.Long.TYPE
            ),
            MethodSignature(
                "detectAndDecodePixelsRoi",
                listOf(
                    java.lang.Long.TYPE, ByteArray::class.java,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE
                ),
                java.lang.Long.TYPE
            ),
            MethodSignature(
                "detectAndDecodePixelsRoi",
                listOf(
                    java.lang.Long.TYPE, IntArray::class.java,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE
                ),
                java.lang.Long.TYPE
            ),
            MethodSignature(
                "detectAndDecodePixelsRoi",
                listOf(
                    java.lang.Long.TYPE, ByteBuffer::class.java,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE
                ),
                java.lang.Long.TYPE
            ),
            MethodSignature(
                "detectAndDecodeBitmapRoi",
                listOf(
                    java.lang.Long.TYPE, Bitmap::class.java,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE
                ),
                java.lang.Long.TYPE
            ),
            MethodSignature(
                "detectAndDecodeBitmap",
                listOf(java.lang.Long.TYPE, Bitmap::class.java),
                java.lang.Long.TYPE
            ),
            MethodSignature("isNativeBitmapSupported", emptyList(), java.lang.Boolean.TYPE),
            MethodSignature("releaseResult", listOf(java.lang.Long.TYPE), Void.TYPE),
            MethodSignature("getResultSize", listOf(java.lang.Long.TYPE), Integer.TYPE),
            MethodSignature("getResultText", listOf(java.lang.Long.TYPE, Integer.TYPE), String::class.java),
            MethodSignature("getResultPoints", listOf(java.lang.Long.TYPE, Integer.TYPE), Array<FloatArray>::class.java),
            MethodSignature("getLastError", emptyList(), Integer.TYPE),
            MethodSignature("createLogger", listOf(LongArray::class.java), Integer.TYPE),
            MethodSignature("releaseLogger", listOf(java.lang.Long.TYPE), Integer.TYPE),
            MethodSignature(
                "addLogSink",
                listOf(java.lang.Long.TYPE, Any::class.java, java.lang.Long.TYPE, Integer.TYPE, LongArray::class.java),
                Integer.TYPE
            ),
            MethodSignature("removeLogSink", listOf(java.lang.Long.TYPE, java.lang.Long.TYPE), Integer.TYPE),
            MethodSignature("setLogSinkLevel", listOf(java.lang.Long.TYPE, java.lang.Long.TYPE, Integer.TYPE), Integer.TYPE)
        )

        val nativeMethods = nonSynthetic.filter { Modifier.isNative(it.modifiers) }
        assertEquals(24, nativeMethods.size)
        nativeMethods.forEach { assertTrue("${it.name} must be static", Modifier.isStatic(it.modifiers)) }
        val actualNative = nativeMethods.map {
            MethodSignature(it.name, it.parameterTypes.toList(), it.returnType)
        }.toSet()
        assertEquals(expectedNative, actualNative)

        val expectedCallbacks = setOf(
            MethodSignature(
                "dispatchLog",
                listOf(
                    Any::class.java, Integer.TYPE, Integer.TYPE,
                    java.lang.Long.TYPE, java.lang.Long.TYPE,
                    String::class.java, String::class.java
                ),
                Void.TYPE
            ),
            MethodSignature("onLogSinkDestroyed", listOf(Any::class.java, java.lang.Long.TYPE), Void.TYPE)
        )
        val callbackMethods = nonSynthetic.filter { !Modifier.isNative(it.modifiers) }
        assertEquals(2, callbackMethods.size)
        callbackMethods.forEach { assertTrue("${it.name} must be static", Modifier.isStatic(it.modifiers)) }
        val actualCallbacks = callbackMethods.map {
            MethodSignature(it.name, it.parameterTypes.toList(), it.returnType)
        }.toSet()
        assertEquals(expectedCallbacks, actualCallbacks)
    }

    @Test
    fun lazyAddRemoveLevelUpdatesAndQuiescedCallback() {
        assertNotNull(QrcodeLog.runtimeSink)
        val backend = FakeSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val quiesced = AtomicInteger(0)
        val sink = ManagedLogSink(backend, dispatcher, LogLevel.WARN) { quiesced.incrementAndGet() }

        val cb1 = QrcodeLogCallback { }
        val cb2 = QrcodeLogCallback { }

        assertTrue(sink.isQuiesced)
        assertEquals(0, backend.addCalls.get())
        assertEquals(0, sink.setMinimumLevel(LogLevel.DEBUG))
        assertEquals(0, backend.addCalls.get())
        assertEquals(0, backend.setLevelCalls.get())

        sink.add(cb1)
        assertFalse(sink.isQuiesced)
        assertEquals(1, backend.addCalls.get())
        assertEquals(LogLevel.DEBUG.nativeValue, backend.lastMinLevel)

        sink.add(cb1)
        sink.addMainThread(cb2)
        assertEquals(1, backend.addCalls.get())

        assertEquals(0, sink.setMinimumLevel(LogLevel.ERROR))
        assertEquals(1, backend.setLevelCalls.get())
        assertEquals(LogLevel.ERROR.nativeValue, backend.lastMinLevel)
        assertEquals(0, sink.setMinimumLevel(LogLevel.ERROR))
        assertEquals(1, backend.setLevelCalls.get())

        sink.remove(cb1)
        assertEquals(0, backend.removeCalls.get())
        assertFalse(sink.isQuiesced)

        sink.removeMainThread(cb2)
        assertEquals(1, backend.removeCalls.get())
        assertTrue(sink.isQuiesced)
        assertEquals(1, quiesced.get())
        assertEquals(0, backend.activeCount())
    }

    @Test
    fun backendFailuresAllowCleanRecovery() {
        val backend = FakeSinkBackend()
        backend.addError = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.value
        val dispatcher = ManualMainThreadDispatcher()
        val quiesced = AtomicInteger(0)
        val sink = ManagedLogSink(backend, dispatcher, LogLevel.WARN) { quiesced.incrementAndGet() }
        val cb = QrcodeLogCallback { }

        sink.add(cb)
        assertEquals(1, backend.addCalls.get())
        assertEquals(0, backend.removeCalls.get())
        assertTrue(sink.isQuiesced)

        sink.remove(cb)
        assertEquals(0, backend.removeCalls.get())

        backend.addError = 0
        sink.add(cb)
        assertEquals(2, backend.addCalls.get())
        assertFalse(sink.isQuiesced)

        backend.setLevelError = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.value
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.value, sink.setMinimumLevel(LogLevel.INFO))
        backend.setLevelError = 0
        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO))
        assertEquals(2, backend.setLevelCalls.get())

        sink.clear()
        assertEquals(1, backend.removeCalls.get())
        assertTrue(sink.isQuiesced)
        assertEquals(1, quiesced.get())
    }

    @Test
    fun reentrantRemoveAndLevelChangeInsideNativeCallbackWithBothDestroyModes() {
        for (delayDestroy in listOf(false, true)) {
            val backend = FakeSinkBackend().apply { delayDestroyInCallback = delayDestroy }
            val dispatcher = ManualMainThreadDispatcher()
            val quiesced = AtomicInteger(0)
            val sink1 = ManagedLogSink(backend, dispatcher, LogLevel.WARN) { quiesced.incrementAndGet() }

            val selfRef = AtomicReference<QrcodeLogCallback>()
            val selfRemove = QrcodeLogCallback {
                sink1.setMinimumLevel(LogLevel.ERROR)
                sink1.remove(selfRef.get())
            }
            selfRef.set(selfRemove)
            sink1.add(selfRemove)

            backend.dispatchNative(sink1, event(LogLevel.WARN, message = "self-remove-$delayDestroy"))
            assertEquals(1, backend.removeCalls.get())
            assertTrue(sink1.isQuiesced)
            assertEquals(1, quiesced.get())

            // Stale token after destroy must be ignored safely.
            sink1.onNativeSinkDestroyed(999_999L)
            assertTrue(sink1.isQuiesced)

            val sink2 = ManagedLogSink(backend, dispatcher)
            val kept = CopyOnWriteArrayList<String>()
            val dropRef = AtomicReference<QrcodeLogCallback>()
            val dropFirst = QrcodeLogCallback {
                sink2.setMinimumLevel(LogLevel.INFO)
                sink2.remove(dropRef.get())
            }
            dropRef.set(dropFirst)
            sink2.add(dropFirst)
            sink2.add(QrcodeLogCallback { kept.add(it.message) })

            backend.dispatchNative(sink2, event(LogLevel.WARN, message = "keep-peer"))
            assertFalse(sink2.isQuiesced)
            assertEquals(LogLevel.INFO.nativeValue, backend.lastMinLevel)
            assertEquals(listOf("keep-peer"), kept.toList())
            sink2.clear()
            assertTrue(sink2.isQuiesced)
        }
    }

    @Test
    fun concurrentExternalRemoveWaitsForInFlightNativeCallback() {
        val inCallback = CountDownLatch(1)
        val allowCallbackExit = CountDownLatch(1)
        val inRemove = CountDownLatch(1)
        val allowRemoveFinish = CountDownLatch(1)

        val backend = FakeSinkBackend().apply {
            onRemove = {
                inRemove.countDown()
                assertTrue(allowRemoveFinish.await(5, TimeUnit.SECONDS))
            }
        }
        val dispatcher = ManualMainThreadDispatcher()
        val quiesced = AtomicInteger(0)
        val sink = ManagedLogSink(backend, dispatcher, LogLevel.WARN) { quiesced.incrementAndGet() }
        val cb = QrcodeLogCallback {
            inCallback.countDown()
            assertTrue(allowCallbackExit.await(5, TimeUnit.SECONDS))
        }
        sink.add(cb)

        val dispatchThread = Thread {
            try {
                backend.dispatchNative(sink, event(LogLevel.WARN, message = "inflight"))
            } finally {
                allowRemoveFinish.countDown()
            }
        }
        dispatchThread.start()
        assertTrue(inCallback.await(5, TimeUnit.SECONDS))

        val removeThread = Thread { sink.remove(cb) }
        removeThread.start()
        assertTrue(inRemove.await(5, TimeUnit.SECONDS))
        assertFalse(sink.isQuiesced)

        allowCallbackExit.countDown()
        dispatchThread.join(5000)
        removeThread.join(5000)
        assertFalse(dispatchThread.isAlive)
        assertFalse(removeThread.isAlive)
        assertTrue(sink.isQuiesced)
        assertEquals(1, quiesced.get())
        assertEquals(1, backend.removeCalls.get())
    }

    @Test
    fun nestedCallbacksAcrossSinksWorkWhileSelfRecursionIsSuppressedAndManagedDispatchDoesNotWrapDepth() {
        val backend = FakeSinkBackend().apply { delayDestroyInCallback = true }
        val dispatcher = ManualMainThreadDispatcher()
        val sinkA = ManagedLogSink(backend, dispatcher)
        val sinkB = ManagedLogSink(backend, dispatcher)
        val listA = CopyOnWriteArrayList<String>()
        val listB = CopyOnWriteArrayList<String>()

        val cbARef = AtomicReference<QrcodeLogCallback>()
        val cbA = QrcodeLogCallback {
            listA.add(it.message)
            backend.dispatchNative(sinkB, event(LogLevel.WARN, message = "inner-b"))
            backend.dispatchNative(sinkA, event(LogLevel.WARN, message = "self-native"))
            sinkA.dispatch(event(LogLevel.WARN, message = "self-managed"))
            sinkA.remove(cbARef.get())
        }
        cbARef.set(cbA)
        sinkA.add(cbA)
        sinkB.add(QrcodeLogCallback { listB.add(it.message) })

        backend.dispatchNative(sinkA, event(LogLevel.WARN, message = "outer-a"))
        assertEquals(listOf("outer-a"), listA.toList())
        assertEquals(listOf("inner-b"), listB.toList())
        assertTrue(sinkA.isQuiesced)
        assertFalse(sinkB.isQuiesced)

        // Managed-only dispatch does not increment native callback depth, so remove executes immediately.
        val managedRef = AtomicReference<QrcodeLogCallback>()
        val managedCb = QrcodeLogCallback {
            listB.add(it.message)
            sinkB.remove(managedRef.get())
        }
        managedRef.set(managedCb)
        sinkB.clear()
        sinkB.add(managedCb)
        sinkB.dispatch(event(LogLevel.WARN, message = "managed-only"))
        assertEquals(listOf("inner-b", "managed-only"), listB.toList())
        assertTrue(sinkB.isQuiesced)
    }

    @Test
    fun listenerExceptionsAreIsolatedAndDispatchFromNativeMapsFields() {
        val backend = FakeSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = true)
        val sink = ManagedLogSink(backend, dispatcher, LogLevel.DEBUG)
        val received = CopyOnWriteArrayList<QrcodeLogEvent>()

        sink.add(QrcodeLogCallback { throw IllegalStateException("boom") })
        sink.add(QrcodeLogCallback { throw AssertionError("fatal") })
        sink.add(QrcodeLogCallback { received.add(it) })
        sink.addMainThread(QrcodeLogCallback { throw IllegalArgumentException("main-boom") })
        sink.addMainThread(QrcodeLogCallback { received.add(it) })

        sink.dispatchFromNative(-1, 0, 1L, 2L, "bad", "low")
        sink.dispatchFromNative(5, 0, 1L, 2L, "bad", "high")
        sink.dispatchFromNative(LogLevel.VERBOSE.nativeValue, 0, 1L, 2L, "filtered", "verbose")
        assertTrue(received.isEmpty())

        sink.dispatchFromNative(
            LogLevel.ERROR.nativeValue,
            -999,
            Long.MIN_VALUE,
            42L,
            "nativeOp",
            "unknownErr"
        )
        assertEquals(2, received.size)
        val expected = QrcodeLogEvent(
            LogLevel.ERROR,
            QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN,
            "nativeOp",
            "unknownErr",
            Long.MIN_VALUE,
            42L
        )
        assertEquals(expected, received[0])
        assertEquals(expected, received[1])
    }

    @Test
    fun queuedMainThreadCancellationReAddClearAndCloseDropStaleEvents() {
        val backend = FakeSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = false)
        val quiesced = AtomicInteger(0)
        val sink = ManagedLogSink(backend, dispatcher, LogLevel.WARN) { quiesced.incrementAndGet() }

        val seen1 = CopyOnWriteArrayList<String>()
        val seen2 = CopyOnWriteArrayList<String>()
        val cb1 = QrcodeLogCallback { seen1.add(it.message) }
        val cb2 = QrcodeLogCallback { seen2.add(it.message) }

        sink.addMainThread(cb1)
        sink.addMainThread(cb2)
        sink.dispatch(event(LogLevel.WARN, message = "m1"))
        sink.removeMainThread(cb1)
        sink.addMainThread(cb1)
        sink.dispatch(event(LogLevel.WARN, message = "m2"))
        assertEquals(2, dispatcher.drainAll())
        assertEquals(listOf("m2"), seen1.toList())
        assertEquals(listOf("m1", "m2"), seen2.toList())

        sink.dispatch(event(LogLevel.WARN, message = "m3"))
        sink.clearMainThread()
        assertEquals(1, dispatcher.drainAll())
        assertEquals(listOf("m2"), seen1.toList())
        assertEquals(listOf("m1", "m2"), seen2.toList())
        assertTrue(sink.isQuiesced)
        assertEquals(1, quiesced.get())

        sink.addMainThread(cb1)
        sink.dispatch(event(LogLevel.WARN, message = "m4"))
        sink.close()
        assertEquals(1, dispatcher.drainAll())
        assertEquals(listOf("m2"), seen1.toList())
        assertTrue(sink.isQuiesced)
        assertEquals(2, quiesced.get())

        // Adding or changing level after close has no effect.
        sink.add(cb1)
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value, sink.setMinimumLevel(LogLevel.INFO))
        assertEquals(2, backend.addCalls.get())
    }

    @Test
    fun callbacksAndBackendCallsDoNotHoldSinkLock() {
        val backend = FakeSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = false)
        val sink = ManagedLogSink(backend, dispatcher)

        val enteredCb = CountDownLatch(1)
        val releaseCb = CountDownLatch(1)
        sink.add(QrcodeLogCallback {
            enteredCb.countDown()
            assertTrue(releaseCb.await(5, TimeUnit.SECONDS))
        })

        val cbThread = Thread { sink.dispatch(event(LogLevel.WARN, message = "slow")) }
        cbThread.start()
        assertTrue(enteredCb.await(5, TimeUnit.SECONDS))

        val helperDone = AtomicBoolean(false)
        val helper = Thread {
            sink.add(QrcodeLogCallback { })
            sink.setMinimumLevel(LogLevel.DEBUG)
            helperDone.set(true)
        }
        helper.start()
        helper.join(5000)
        assertTrue(helperDone.get())
        releaseCb.countDown()
        cbThread.join(5000)

        val enteredBackend = CountDownLatch(1)
        val releaseBackend = CountDownLatch(1)
        backend.onAdd = {
            enteredBackend.countDown()
            assertTrue(releaseBackend.await(5, TimeUnit.SECONDS))
        }
        sink.clear()
        val addThread = Thread { sink.add(QrcodeLogCallback { }) }
        addThread.start()
        assertTrue(enteredBackend.await(5, TimeUnit.SECONDS))

        val dispatchDone = AtomicBoolean(false)
        val dispatchThread = Thread {
            sink.dispatch(event(LogLevel.ERROR, message = "during-add"))
            dispatchDone.set(true)
        }
        dispatchThread.start()
        dispatchThread.join(5000)
        assertTrue(dispatchDone.get())
        releaseBackend.countDown()
        addThread.join(5000)
    }

    @Test
    fun qrcodeLoggerInitFailureAndLeakedHandleRelease() {
        val dispatcher = ManualMainThreadDispatcher()

        val zeroFailBridge = LoggerTestBridge().apply {
            nextLoggerHandle = 0L
            createLoggerError = QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY.value
        }
        try {
            QrcodeLogger(LogLevel.WARN, zeroFailBridge, dispatcher)
            fail("Expected QrcodeInitializationException")
        } catch (e: QrcodeInitializationException) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY, e.errorCode)
        }
        assertTrue(zeroFailBridge.releasedLoggers.isEmpty())

        val leakedBridge = LoggerTestBridge().apply {
            nextLoggerHandle = 88L
            createLoggerError = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.value
        }
        try {
            QrcodeLogger(LogLevel.WARN, leakedBridge, dispatcher)
            fail("Expected QrcodeInitializationException")
        } catch (e: QrcodeInitializationException) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, e.errorCode)
        }
        assertEquals(listOf(88L), leakedBridge.releasedLoggers.toList())

        val zeroOkBridge = LoggerTestBridge().apply {
            nextLoggerHandle = 0L
            createLoggerError = 0
        }
        try {
            QrcodeLogger(LogLevel.WARN, zeroOkBridge, dispatcher)
            fail("Expected QrcodeInitializationException")
        } catch (e: QrcodeInitializationException) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL, e.errorCode)
        }
    }

    @Test
    fun qrcodeLoggerLazySinkCloseWithoutSubscribersAndReentrantCloseInsideCallback() {
        val dispatcher = ManualMainThreadDispatcher()

        // Zero subscribers: no addLogSink; close() sets isClosed and releases logger handle once.
        val idleBridge = LoggerTestBridge().apply { nextLoggerHandle = 501L }
        val idleLogger = QrcodeLogger(LogLevel.VERBOSE, idleBridge, dispatcher)
        assertFalse(idleLogger.isClosed)
        assertTrue(idleBridge.addSinkLoggers.isEmpty())
        idleLogger.close()
        idleLogger.close()
        assertTrue(idleLogger.isClosed)
        assertEquals(listOf(501L), idleBridge.releasedLoggers.toList())
        assertEquals(
            QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value,
            idleLogger.setMinimumLevel(LogLevel.WARN)
        )
        idleLogger.add(QrcodeLogCallback { })
        assertTrue(idleBridge.addSinkLoggers.isEmpty())

        // Reentrant close() inside native dispatchLog callback removes sink and releases logger handle.
        val liveBridge = LoggerTestBridge().apply {
            nextLoggerHandle = 502L
            delayDestroyInCallback = true
        }
        val liveLogger = QrcodeLogger(LogLevel.INFO, liveBridge, dispatcher)
        val events = CopyOnWriteArrayList<QrcodeLogEvent>()
        liveLogger.add { ev ->
            events.add(ev)
            liveLogger.close()
        }
        assertEquals(listOf(502L), liveBridge.addSinkLoggers.toList())
        assertTrue(liveBridge.releasedLoggers.isEmpty())

        liveBridge.dispatchNativeToAll(LogLevel.INFO, "zzt_qrcode_create_detector_with_options", "detector created")
        assertEquals(1, events.size)
        assertTrue(liveLogger.isClosed)
        assertEquals(listOf(502L), liveBridge.removeSinkLoggers.toList())
        assertEquals(listOf(502L), liveBridge.releasedLoggers.toList())
    }

    @Test
    fun qrcodeLoggerDelaysNativeReleaseWhileHandleBorrowed() {
        val bridge = LoggerTestBridge().apply { nextLoggerHandle = 503L }
        val dispatcher = ManualMainThreadDispatcher()
        val logger = QrcodeLogger(LogLevel.WARN, bridge, dispatcher)

        val borrowedHandle = AtomicLong(0L)
        assertTrue(logger.tryBorrowNativeHandle().also { borrowedHandle.set(it) } == 503L)
        assertTrue(bridge.releasedLoggers.isEmpty())

        logger.close()
        assertTrue(logger.isClosed)
        assertTrue(bridge.releasedLoggers.isEmpty())
        assertEquals(0L, logger.tryBorrowNativeHandle())

        logger.endBorrowNativeHandle()
        assertEquals(listOf(503L), bridge.releasedLoggers.toList())
    }
}
