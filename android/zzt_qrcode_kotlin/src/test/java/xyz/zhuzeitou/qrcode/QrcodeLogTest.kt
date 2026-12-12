package xyz.zhuzeitou.qrcode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class QrcodeLogTest {

    private data class ConfigureCall(val enabled: Boolean, val minLevel: Int)

    private class TestSinkBackend : SinkBackend {
        val calls = CopyOnWriteArrayList<ConfigureCall>()
        private val scriptedResults = ArrayDeque<Int>()
        @Volatile
        var defaultResult: Int = 0
        @Volatile
        var onConfigure: ((Boolean, Int) -> Unit)? = null

        fun enqueueResult(result: Int) {
            synchronized(scriptedResults) {
                scriptedResults.addLast(result)
            }
        }

        override fun configure(enabled: Boolean, minLevel: Int): Int {
            calls.add(ConfigureCall(enabled, minLevel))
            val result = synchronized(scriptedResults) {
                if (scriptedResults.isEmpty()) defaultResult else scriptedResults.removeFirst()
            }
            onConfigure?.invoke(enabled, minLevel)
            return result
        }
    }

    private class ManualMainThreadDispatcher(
        @Volatile var mainThread: Boolean = false
    ) : MainThreadDispatcher {
        private val queue = ArrayDeque<Runnable>()
        @Volatile
        var acceptPosts: Boolean = true
        val postCalls = AtomicInteger(0)

        override fun isMainThread(): Boolean = mainThread

        override fun post(task: Runnable): Boolean {
            postCalls.incrementAndGet()
            if (!acceptPosts) {
                return false
            }
            synchronized(queue) {
                queue.addLast(task)
            }
            return true
        }

        fun pendingCount(): Int = synchronized(queue) { queue.size }

        fun drainOne(): Boolean {
            val task = synchronized(queue) {
                if (queue.isEmpty()) null else queue.removeFirst()
            } ?: return false
            task.run()
            return true
        }

        fun drainAll(): Int {
            var count = 0
            while (drainOne()) {
                count++
            }
            return count
        }
    }

    private fun event(
        level: LogLevel,
        errorCode: QrcodeResults.QrcodeErrorCode = QrcodeResults.QrcodeErrorCode.OK,
        operation: String = "op",
        message: String = "msg",
        detectorId: Long = 0L,
        resultId: Long = 0L
    ): QrcodeLogEvent = QrcodeLogEvent(
        level = level,
        errorCode = errorCode,
        operation = operation,
        message = message,
        detectorId = detectorId,
        resultId = resultId
    )

    @Test
    fun runtimeSinkIsExposedOnQrcodeLog() {
        val runtimeSink: ManagedLogSink = QrcodeLog.runtimeSink
        assertNotNull(runtimeSink)
        val samBackend = SinkBackend { _, _ -> 0 }
        assertEquals(0, samBackend.configure(false, LogLevel.WARN.nativeValue))
    }

    @Test
    fun lazyEnableOnFirstListenerAndDisableOnLastListener() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val sink = ManagedLogSink(backend, dispatcher)

        val direct = QrcodeLogCallback { }
        val main = QrcodeLogCallback { }

        assertTrue(backend.calls.isEmpty())

        sink.add(direct)
        assertEquals(listOf(ConfigureCall(true, LogLevel.WARN.nativeValue)), backend.calls.toList())

        sink.remove(direct)
        assertEquals(
            listOf(
                ConfigureCall(true, LogLevel.WARN.nativeValue),
                ConfigureCall(false, LogLevel.WARN.nativeValue)
            ),
            backend.calls.toList()
        )

        sink.addMainThread(main)
        assertEquals(3, backend.calls.size)
        assertEquals(ConfigureCall(true, LogLevel.WARN.nativeValue), backend.calls[2])

        sink.removeMainThread(main)
        assertEquals(4, backend.calls.size)
        assertEquals(ConfigureCall(false, LogLevel.WARN.nativeValue), backend.calls[3])
    }

    @Test
    fun clearAndClearMainThreadOnlyDisableWhenAllListenersGone() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val sink = ManagedLogSink(backend, dispatcher)

        sink.add(QrcodeLogCallback { })
        sink.addMainThread(QrcodeLogCallback { })
        assertEquals(listOf(ConfigureCall(true, LogLevel.WARN.nativeValue)), backend.calls.toList())

        sink.clear()
        assertEquals(1, backend.calls.size)

        sink.clearMainThread()
        assertEquals(
            listOf(
                ConfigureCall(true, LogLevel.WARN.nativeValue),
                ConfigureCall(false, LogLevel.WARN.nativeValue)
            ),
            backend.calls.toList()
        )

        backend.calls.clear()
        sink.addMainThread(QrcodeLogCallback { })
        sink.add(QrcodeLogCallback { })
        assertEquals(1, backend.calls.size)

        sink.clearMainThread()
        assertEquals(1, backend.calls.size)

        sink.clear()
        assertEquals(
            listOf(
                ConfigureCall(true, LogLevel.WARN.nativeValue),
                ConfigureCall(false, LogLevel.WARN.nativeValue)
            ),
            backend.calls.toList()
        )
    }

    @Test
    fun duplicateAddAndEqualsEquivalentCallbacksAreSuppressed() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val sink = ManagedLogSink(backend, dispatcher)

        val directEvents = CopyOnWriteArrayList<QrcodeLogEvent>()
        val mainEvents = CopyOnWriteArrayList<QrcodeLogEvent>()

        data class KeyedCallback(val id: String, val target: MutableList<QrcodeLogEvent>) : QrcodeLogCallback {
            override fun onLog(event: QrcodeLogEvent) {
                target.add(event)
            }
        }

        val direct1 = KeyedCallback("d", directEvents)
        val direct2 = KeyedCallback("d", directEvents)
        val main1 = KeyedCallback("m", mainEvents)
        val main2 = KeyedCallback("m", mainEvents)

        sink.add(direct1)
        sink.add(direct1)
        sink.add(direct2)
        sink.addMainThread(main1)
        sink.addMainThread(main1)
        sink.addMainThread(main2)

        assertEquals(1, backend.calls.size)

        sink.dispatch(event(LogLevel.WARN, message = "once"))
        assertEquals(1, directEvents.size)
        assertEquals(1, dispatcher.drainAll())
        assertEquals(1, mainEvents.size)

        sink.remove(direct2)
        sink.removeMainThread(main2)
        assertEquals(2, backend.calls.size)
        assertEquals(ConfigureCall(false, LogLevel.WARN.nativeValue), backend.calls[1])
    }

    @Test
    fun setMinimumLevelBeforeAndAfterListeners() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val sink = ManagedLogSink(backend, dispatcher)

        assertEquals(0, sink.setMinimumLevel(LogLevel.DEBUG))
        assertTrue(backend.calls.isEmpty())

        val cb = QrcodeLogCallback { }
        sink.add(cb)
        assertEquals(listOf(ConfigureCall(true, LogLevel.DEBUG.nativeValue)), backend.calls.toList())

        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO))
        assertEquals(
            listOf(
                ConfigureCall(true, LogLevel.DEBUG.nativeValue),
                ConfigureCall(true, LogLevel.INFO.nativeValue)
            ),
            backend.calls.toList()
        )

        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO))
        assertEquals(2, backend.calls.size)
    }

    @Test
    fun backendFailureRecoveryAndRetry() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val sink = ManagedLogSink(backend, dispatcher)

        backend.enqueueResult(-7)
        val cb = QrcodeLogCallback { }
        sink.add(cb)
        assertEquals(listOf(ConfigureCall(true, LogLevel.WARN.nativeValue)), backend.calls.toList())

        backend.enqueueResult(-7)
        assertEquals(-7, sink.setMinimumLevel(LogLevel.DEBUG))

        assertEquals(0, sink.setMinimumLevel(LogLevel.DEBUG))
        assertEquals(
            listOf(
                ConfigureCall(true, LogLevel.WARN.nativeValue),
                ConfigureCall(true, LogLevel.DEBUG.nativeValue),
                ConfigureCall(true, LogLevel.DEBUG.nativeValue)
            ),
            backend.calls.toList()
        )

        backend.enqueueResult(-1)
        sink.remove(cb)
        assertEquals(4, backend.calls.size)
        assertEquals(ConfigureCall(false, LogLevel.DEBUG.nativeValue), backend.calls[3])

        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO))
        assertEquals(5, backend.calls.size)
        assertEquals(ConfigureCall(false, LogLevel.INFO.nativeValue), backend.calls[4])
    }

    @Test
    fun dispatchAppliesLevelFilterAndDispatchFromNativeMapsFields() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val sink = ManagedLogSink(backend, dispatcher)
        val received = CopyOnWriteArrayList<QrcodeLogEvent>()

        sink.add(QrcodeLogCallback { received.add(it) })

        sink.dispatch(event(LogLevel.VERBOSE, message = "v"))
        sink.dispatch(event(LogLevel.DEBUG, message = "d"))
        sink.dispatch(event(LogLevel.INFO, message = "i"))
        sink.dispatch(event(LogLevel.WARN, message = "w"))
        sink.dispatch(event(LogLevel.ERROR, message = "e"))

        assertEquals(listOf("w", "e"), received.map { it.message })

        received.clear()
        assertEquals(0, sink.setMinimumLevel(LogLevel.DEBUG))
        sink.dispatch(event(LogLevel.VERBOSE, message = "v2"))
        sink.dispatch(event(LogLevel.DEBUG, message = "d2"))
        sink.dispatch(event(LogLevel.INFO, message = "i2"))
        assertEquals(listOf("d2", "i2"), received.map { it.message })

        received.clear()
        sink.dispatchFromNative(-1, 0, 10L, 20L, "bad", "low")
        sink.dispatchFromNative(5, 0, 10L, 20L, "bad", "high")
        assertTrue(received.isEmpty())

        sink.dispatchFromNative(
            LogLevel.ERROR.nativeValue,
            -999,
            Long.MIN_VALUE,
            42L,
            "nativeOp",
            "unknownErr"
        )
        sink.dispatchFromNative(
            LogLevel.WARN.nativeValue,
            QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED.value,
            99L,
            0L,
            "zzt_qrcode_detect_and_decode_data",
            "decode failed"
        )

        assertEquals(2, received.size)
        assertEquals(
            QrcodeLogEvent(
                level = LogLevel.ERROR,
                errorCode = QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN,
                operation = "nativeOp",
                message = "unknownErr",
                detectorId = Long.MIN_VALUE,
                resultId = 42L
            ),
            received[0]
        )
        assertEquals(
            QrcodeLogEvent(
                level = LogLevel.WARN,
                errorCode = QrcodeResults.QrcodeErrorCode.ERROR_DECODE_FAILED,
                operation = "zzt_qrcode_detect_and_decode_data",
                message = "decode failed",
                detectorId = 99L,
                resultId = 0L
            ),
            received[1]
        )
    }

    @Test
    fun listenerExceptionsAreIsolatedAcrossDirectAndMainThreadCallbacks() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val sink = ManagedLogSink(backend, dispatcher)

        val directReceived = CopyOnWriteArrayList<String>()
        val mainReceived = CopyOnWriteArrayList<String>()

        sink.add(QrcodeLogCallback { throw IllegalStateException("boom runtime") })
        sink.add(QrcodeLogCallback { throw AssertionError("boom error") })
        sink.add(QrcodeLogCallback { directReceived.add(it.message) })

        sink.addMainThread(QrcodeLogCallback { throw IllegalArgumentException("main boom") })
        sink.addMainThread(QrcodeLogCallback { mainReceived.add(it.message) })

        sink.dispatch(event(LogLevel.ERROR, message = "survived"))
        assertEquals(listOf("survived"), directReceived.toList())
        assertTrue(mainReceived.isEmpty())

        assertEquals(1, dispatcher.drainAll())
        assertEquals(listOf("survived"), mainReceived.toList())
    }

    @Test
    fun snapshotsCapturedTogetherBeforeCallbacksAndInactiveSubscriptionsDropCurrentEvent() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher()
        val sink = ManagedLogSink(backend, dispatcher)

        val log = CopyOnWriteArrayList<String>()
        val removedDirect = QrcodeLogCallback { log.add("removedDirect:${it.message}") }
        val keptDirect = QrcodeLogCallback { log.add("keptDirect:${it.message}") }
        val addedDirect = QrcodeLogCallback { log.add("addedDirect:${it.message}") }

        val removedMain = QrcodeLogCallback { log.add("removedMain:${it.message}") }
        val keptMain = QrcodeLogCallback { log.add("keptMain:${it.message}") }
        val addedMain = QrcodeLogCallback { log.add("addedMain:${it.message}") }

        val mutator = QrcodeLogCallback {
            log.add("mutator:${it.message}")
            sink.remove(removedDirect)
            sink.removeMainThread(removedMain)
            sink.add(addedDirect)
            sink.addMainThread(addedMain)
        }

        sink.add(mutator)
        sink.add(removedDirect)
        sink.add(keptDirect)
        sink.addMainThread(removedMain)
        sink.addMainThread(keptMain)

        sink.dispatch(event(LogLevel.WARN, message = "first"))
        assertEquals(listOf("mutator:first", "keptDirect:first"), log.toList())

        assertEquals(1, dispatcher.drainAll())
        assertEquals(listOf("mutator:first", "keptDirect:first", "keptMain:first"), log.toList())

        log.clear()
        sink.remove(mutator)
        sink.dispatch(event(LogLevel.WARN, message = "second"))
        assertEquals(1, dispatcher.drainAll())
        assertEquals(
            listOf("keptDirect:second", "addedDirect:second", "keptMain:second", "addedMain:second"),
            log.toList()
        )
    }

    @Test
    fun mainThreadDispatchRunsInlineOnMainThreadAndQueuesOnBackgroundThread() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = true)
        val sink = ManagedLogSink(backend, dispatcher)
        val received = CopyOnWriteArrayList<String>()

        sink.addMainThread(QrcodeLogCallback { received.add(it.message) })

        sink.dispatch(event(LogLevel.WARN, message = "inline"))
        assertEquals(listOf("inline"), received.toList())
        assertEquals(0, dispatcher.postCalls.get())
        assertEquals(0, dispatcher.pendingCount())

        dispatcher.mainThread = false
        sink.dispatch(event(LogLevel.WARN, message = "queued"))
        assertEquals(listOf("inline"), received.toList())
        assertEquals(1, dispatcher.postCalls.get())
        assertEquals(1, dispatcher.pendingCount())

        assertEquals(1, dispatcher.drainAll())
        assertEquals(listOf("inline", "queued"), received.toList())
    }

    @Test
    fun inlineMainThreadCallbackDefersReconcileViaPost() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = true)
        val sink = ManagedLogSink(backend, dispatcher)

        val selfRef = AtomicReference<QrcodeLogCallback>()
        val cb = QrcodeLogCallback {
            sink.removeMainThread(selfRef.get())
        }
        selfRef.set(cb)
        sink.addMainThread(cb)
        assertEquals(listOf(ConfigureCall(true, LogLevel.WARN.nativeValue)), backend.calls.toList())

        sink.dispatch(event(LogLevel.WARN, message = "inline-remove"))
        assertEquals(1, backend.calls.size)
        assertEquals(1, dispatcher.pendingCount())

        assertTrue(dispatcher.drainOne())
        assertEquals(
            listOf(
                ConfigureCall(true, LogLevel.WARN.nativeValue),
                ConfigureCall(false, LogLevel.WARN.nativeValue)
            ),
            backend.calls.toList()
        )
    }

    @Test
    fun queuedMainThreadCancellationOnRemoveReAddPartialUnsubscribeAndClear() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = false)
        val sink = ManagedLogSink(backend, dispatcher)

        val cb1Events = CopyOnWriteArrayList<String>()
        val cb2Events = CopyOnWriteArrayList<String>()
        val cb1 = QrcodeLogCallback { cb1Events.add(it.message) }
        val cb2 = QrcodeLogCallback { cb2Events.add(it.message) }

        // Partial unsubscribe: cb1 removed before drain, cb2 still receives.
        sink.addMainThread(cb1)
        sink.addMainThread(cb2)
        sink.dispatch(event(LogLevel.WARN, message = "e1"))
        sink.removeMainThread(cb1)
        assertEquals(1, dispatcher.drainAll())
        assertTrue(cb1Events.isEmpty())
        assertEquals(listOf("e1"), cb2Events.toList())

        // Remove + re-add same callback: stale queued e2 dropped, fresh e3 delivered.
        cb1Events.clear()
        cb2Events.clear()
        sink.addMainThread(cb1)
        sink.dispatch(event(LogLevel.WARN, message = "e2"))
        sink.removeMainThread(cb1)
        sink.addMainThread(cb1)
        sink.dispatch(event(LogLevel.WARN, message = "e3"))
        assertEquals(2, dispatcher.drainAll())
        assertEquals(listOf("e3"), cb1Events.toList())
        assertEquals(listOf("e2", "e3"), cb2Events.toList())

        // clearMainThread drops all queued deliveries.
        cb1Events.clear()
        cb2Events.clear()
        sink.dispatch(event(LogLevel.WARN, message = "e4"))
        sink.clearMainThread()
        assertEquals(1, dispatcher.drainAll())
        assertTrue(cb1Events.isEmpty())
        assertTrue(cb2Events.isEmpty())
        assertEquals(ConfigureCall(false, LogLevel.WARN.nativeValue), backend.calls.last())
    }

    @Test
    fun selfRecursionIsSuppressedAcrossDirectAndQueuedMainThreadDispatch() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = false)
        val sink = ManagedLogSink(backend, dispatcher)

        val directMessages = CopyOnWriteArrayList<String>()
        val mainMessages = CopyOnWriteArrayList<String>()

        sink.add(QrcodeLogCallback {
            directMessages.add(it.message)
            sink.dispatch(event(LogLevel.ERROR, message = "self-direct"))
            sink.dispatchFromNative(LogLevel.ERROR.nativeValue, 0, 1L, 0L, "op", "self-native")
        })
        sink.addMainThread(QrcodeLogCallback {
            mainMessages.add(it.message)
            sink.dispatch(event(LogLevel.ERROR, message = "self-from-main"))
            sink.dispatchFromNative(LogLevel.ERROR.nativeValue, 0, 2L, 0L, "op", "self-from-main-native")
        })

        sink.dispatch(event(LogLevel.WARN, message = "outer"))
        assertEquals(listOf("outer"), directMessages.toList())
        assertEquals(1, dispatcher.pendingCount())

        assertEquals(1, dispatcher.drainAll())
        assertEquals(listOf("outer"), directMessages.toList())
        assertEquals(listOf("outer"), mainMessages.toList())
        assertEquals(0, dispatcher.pendingCount())
    }

    @Test
    fun nestedDispatchDepthAcrossTwoSinksDefersReconcileUntilOutermostExit() {
        val backend1 = TestSinkBackend()
        val dispatcher1 = ManualMainThreadDispatcher(mainThread = false)
        val sink1 = ManagedLogSink(backend1, dispatcher1)

        val backend2 = TestSinkBackend()
        val dispatcher2 = ManualMainThreadDispatcher(mainThread = false)
        val sink2 = ManagedLogSink(backend2, dispatcher2)

        val sink1CallsAtInnerEntry = AtomicInteger(-1)
        val sink2CallsAfterInnerMutation = AtomicInteger(-1)
        val sink1CallsAfterOuterMutation = AtomicInteger(-1)
        val sink2Events = CopyOnWriteArrayList<String>()

        val cb2Ref = AtomicReference<QrcodeLogCallback>()
        val cb2 = QrcodeLogCallback {
            sink2Events.add(it.message)
            sink2.setMinimumLevel(LogLevel.INFO)
            sink2.remove(cb2Ref.get())
            sink2CallsAfterInnerMutation.set(backend2.calls.size)
        }
        cb2Ref.set(cb2)
        sink2.add(cb2)

        sink1.add(QrcodeLogCallback {
            sink1CallsAtInnerEntry.set(backend1.calls.size)
            sink2.dispatch(event(LogLevel.WARN, message = "inner"))
            // sink2 exited, but sink1 is still inside dispatch (depth == 1),
            // so mutating sink1 must still defer reconcile via dispatcher1.post.
            sink1.setMinimumLevel(LogLevel.VERBOSE)
            sink1CallsAfterOuterMutation.set(backend1.calls.size)
        })

        assertEquals(1, backend1.calls.size)
        assertEquals(1, backend2.calls.size)

        sink1.dispatch(event(LogLevel.WARN, message = "outer"))

        assertEquals(1, sink1CallsAtInnerEntry.get())
        assertEquals(1, sink2CallsAfterInnerMutation.get())
        assertEquals(1, sink1CallsAfterOuterMutation.get())
        assertEquals(listOf("inner"), sink2Events.toList())
        assertEquals(1, backend1.calls.size)
        assertEquals(1, backend2.calls.size)
        assertEquals(1, dispatcher1.pendingCount())
        assertEquals(1, dispatcher2.pendingCount())

        assertEquals(1, dispatcher2.drainAll())
        assertEquals(2, backend2.calls.size)
        assertEquals(ConfigureCall(false, LogLevel.INFO.nativeValue), backend2.calls[1])

        assertEquals(1, dispatcher1.drainAll())
        assertEquals(2, backend1.calls.size)
        assertEquals(ConfigureCall(true, LogLevel.VERBOSE.nativeValue), backend1.calls[1])
    }

    @Test
    fun queuedMainThreadCallbackGuardsReconcileDeferralAndCrossSinkNesting() {
        val backend1 = TestSinkBackend()
        val dispatcher1 = ManualMainThreadDispatcher(mainThread = false)
        val sink1 = ManagedLogSink(backend1, dispatcher1)

        val backend2 = TestSinkBackend()
        val dispatcher2 = ManualMainThreadDispatcher(mainThread = false)
        val sink2 = ManagedLogSink(backend2, dispatcher2)

        val sink2Events = CopyOnWriteArrayList<String>()
        val backend1CallsDuringQueuedCb = AtomicInteger(-1)
        val backend2CallsDuringQueuedCb = AtomicInteger(-1)

        val cb2Ref = AtomicReference<QrcodeLogCallback>()
        val cb2 = QrcodeLogCallback {
            sink2Events.add(it.message)
            sink2.remove(cb2Ref.get())
            backend2CallsDuringQueuedCb.set(backend2.calls.size)
        }
        cb2Ref.set(cb2)
        sink2.add(cb2)

        val main1Ref = AtomicReference<QrcodeLogCallback>()
        val main1 = QrcodeLogCallback {
            sink1.removeMainThread(main1Ref.get())
            backend1CallsDuringQueuedCb.set(backend1.calls.size)
            sink2.dispatch(event(LogLevel.WARN, message = "from-queued-main"))
        }
        main1Ref.set(main1)
        sink1.addMainThread(main1)

        sink1.dispatch(event(LogLevel.WARN, message = "trigger"))
        assertEquals(1, dispatcher1.pendingCount())

        assertTrue(dispatcher1.drainOne())
        assertEquals(1, backend1CallsDuringQueuedCb.get())
        assertEquals(1, backend2CallsDuringQueuedCb.get())
        assertEquals(listOf("from-queued-main"), sink2Events.toList())
        assertEquals(1, dispatcher1.pendingCount())
        assertEquals(1, dispatcher2.pendingCount())

        assertTrue(dispatcher1.drainOne())
        assertTrue(dispatcher2.drainOne())
        assertEquals(ConfigureCall(false, LogLevel.WARN.nativeValue), backend1.calls.last())
        assertEquals(ConfigureCall(false, LogLevel.WARN.nativeValue), backend2.calls.last())
    }

    @Test
    fun postRejectionDoesNotPreventFutureReconcile() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = false)
        val sink = ManagedLogSink(backend, dispatcher)

        sink.add(QrcodeLogCallback {
            dispatcher.acceptPosts = false
            sink.setMinimumLevel(LogLevel.DEBUG)
        })

        sink.dispatch(event(LogLevel.WARN, message = "rejected-post"))
        assertEquals(1, backend.calls.size)
        assertEquals(0, dispatcher.pendingCount())

        dispatcher.acceptPosts = true
        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO))
        assertEquals(2, backend.calls.size)
        assertEquals(ConfigureCall(true, LogLevel.INFO.nativeValue), backend.calls[1])
    }

    @Test
    fun callbacksAndBackendConfigureDoNotHoldLockAndReentrantBackendDoesNotDeadlock() {
        val backend = TestSinkBackend()
        val dispatcher = ManualMainThreadDispatcher(mainThread = false)
        val sink = ManagedLogSink(backend, dispatcher)

        // 1. User callback does not hold sink lock.
        val enteredCallback = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val slowDirect = QrcodeLogCallback {
            enteredCallback.countDown()
            releaseCallback.await(5, TimeUnit.SECONDS)
        }
        sink.add(slowDirect)

        val callbackThread = Thread {
            sink.dispatch(event(LogLevel.WARN, message = "slow"))
        }
        callbackThread.start()
        assertTrue(enteredCallback.await(5, TimeUnit.SECONDS))

        val extraCb = QrcodeLogCallback { }
        val completedWhileBlocked = AtomicBoolean(false)
        val helperThread = Thread {
            sink.add(extraCb)
            sink.setMinimumLevel(LogLevel.DEBUG)
            completedWhileBlocked.set(true)
        }
        helperThread.start()
        helperThread.join(5000)
        assertFalse(helperThread.isAlive)
        assertTrue(completedWhileBlocked.get())

        releaseCallback.countDown()
        callbackThread.join(5000)
        assertFalse(callbackThread.isAlive)

        // 2. Backend configure does not hold dispatch lock.
        val enteredBackend = CountDownLatch(1)
        val releaseBackend = CountDownLatch(1)
        val dispatchMessages = CopyOnWriteArrayList<String>()
        sink.clear()
        sink.add(QrcodeLogCallback { dispatchMessages.add(it.message) })

        backend.onConfigure = { enabled, minLevel ->
            if (enabled && minLevel == LogLevel.INFO.nativeValue) {
                enteredBackend.countDown()
                releaseBackend.await(5, TimeUnit.SECONDS)
            }
        }
        val configureThread = Thread {
            sink.setMinimumLevel(LogLevel.INFO)
        }
        configureThread.start()
        assertTrue(enteredBackend.await(5, TimeUnit.SECONDS))

        val dispatchCompletedDuringConfigure = AtomicBoolean(false)
        val dispatchThread = Thread {
            sink.dispatch(event(LogLevel.ERROR, message = "concurrent-dispatch"))
            dispatchCompletedDuringConfigure.set(true)
        }
        dispatchThread.start()
        dispatchThread.join(5000)
        assertFalse(dispatchThread.isAlive)
        assertTrue(dispatchCompletedDuringConfigure.get())
        assertEquals(listOf("concurrent-dispatch"), dispatchMessages.toList())

        releaseBackend.countDown()
        configureThread.join(5000)
        assertFalse(configureThread.isAlive)

        // 3. Reentrant dispatchFromNative inside backend.configure that removes the last listener
        //    must not deadlock against reconciling == true.
        backend.onConfigure = null
        sink.clear()
        val reentrantMessages = CopyOnWriteArrayList<String>()
        val reentrantCbRef = AtomicReference<QrcodeLogCallback>()
        val reentrantCb = QrcodeLogCallback {
            reentrantMessages.add(it.message)
            sink.remove(reentrantCbRef.get())
        }
        reentrantCbRef.set(reentrantCb)

        val triggered = AtomicBoolean(false)
        backend.onConfigure = { enabled, _ ->
            if (enabled && triggered.compareAndSet(false, true)) {
                sink.dispatchFromNative(
                    LogLevel.ERROR.nativeValue,
                    0,
                    77L,
                    0L,
                    "configure",
                    "during-configure"
                )
            }
        }

        sink.add(reentrantCb)
        dispatcher.drainAll()

        assertEquals(listOf("during-configure"), reentrantMessages.toList())
        assertEquals(ConfigureCall(false, LogLevel.INFO.nativeValue), backend.calls.last())
    }
}
