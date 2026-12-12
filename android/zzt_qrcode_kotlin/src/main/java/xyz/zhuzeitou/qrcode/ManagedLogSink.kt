package xyz.zhuzeitou.qrcode

import android.os.Handler
import android.os.Looper

internal interface MainThreadDispatcher {
    fun isMainThread(): Boolean
    fun post(task: Runnable): Boolean
}

internal object AndroidMainThread : MainThreadDispatcher {
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    override fun isMainThread() = Looper.myLooper() == Looper.getMainLooper()
    override fun post(task: Runnable) = handler.post(task)
}

internal interface SinkBackend {
    fun addSink(sink: ManagedLogSink, lifetimeToken: Long, minLevel: Int, outSinkId: LongArray): Int
    fun removeSink(sinkId: Long): Int
    fun setSinkLevel(sinkId: Long, minLevel: Int): Int
}

internal class ManagedLogSink(
    private val backend: SinkBackend,
    private val dispatcher: MainThreadDispatcher,
    minLevel: LogLevel = LogLevel.WARN,
    private val onQuiesced: (() -> Unit)? = null
) {
    private class Subscription(val callback: QrcodeLogCallback) {
        @Volatile var active = true
    }

    private class SinkLifetime(val token: Long) {
        var destroyed = false
    }

    private enum class CompletionOwner { INITIATOR, DESTROY_CALLBACK }
    private enum class Change { ADD, UPDATE, REMOVE }

    private class ThreadCallbackState {
        var nativeDepth = 0
        val pendingReconciles = ArrayList<ManagedLogSink>(2)
        val activeSinks = ArrayList<ManagedLogSink>(2)
    }

    private companion object {
        val threadState = ThreadLocal<ThreadCallbackState>()

        fun currentThreadState(): ThreadCallbackState =
            threadState.get() ?: ThreadCallbackState().also { threadState.set(it) }

        fun clearThreadStateIfEmpty(state: ThreadCallbackState) {
            if (state.nativeDepth == 0 && state.pendingReconciles.isEmpty() && state.activeSinks.isEmpty()) {
                threadState.remove()
            }
        }
    }

    private val lock = java.lang.Object()
    private var direct = emptyList<Subscription>()
    private var main = emptyList<Subscription>()
    private var closed = false
    private var notifyOnIdle = false
    private var transitioning = false
    private var transitionToken = 0L
    private var nextLifetimeToken = 1L
    private var completionOwner = CompletionOwner.INITIATOR
    private var desiredLevel = minLevel.nativeValue
    private var actualLevel = 0
    private var sinkId = 0L
    private var activeLifetime: SinkLifetime? = null

    val isQuiesced: Boolean
        get() = synchronized(lock) { !transitioning && activeLifetime == null }

    val isClosedAndQuiesced: Boolean
        get() = synchronized(lock) { closed && !transitioning && activeLifetime == null }

    fun add(callback: QrcodeLogCallback) = change(false, callback, true)
    fun remove(callback: QrcodeLogCallback) = change(false, callback, false)
    fun clear() = change(false, null, false)
    fun addMainThread(callback: QrcodeLogCallback) = change(true, callback, true)
    fun removeMainThread(callback: QrcodeLogCallback) = change(true, callback, false)
    fun clearMainThread() = change(true, null, false)

    // Copy on subscription changes, not on the decode path. Re-adding a callback
    // never reactivates a subscription captured by an earlier post.
    private fun change(onMain: Boolean, callback: QrcodeLogCallback?, add: Boolean) {
        synchronized(lock) {
            if (closed) return
            val old = if (onMain) main else direct
            val next = if (add) {
                if (old.any { it.callback == callback }) old else old + Subscription(checkNotNull(callback))
            } else {
                old.filterNot {
                    val remove = callback == null || callback == it.callback
                    if (remove) it.active = false
                    remove
                }
            }
            if (onMain) main = next else direct = next
        }
        schedule()
    }

    fun setMinimumLevel(minLevel: LogLevel): Int {
        synchronized(lock) {
            if (closed) return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
            desiredLevel = minLevel.nativeValue
        }
        return schedule()
    }

    fun close() {
        synchronized(lock) {
            if (!closed) notifyOnIdle = true
            closed = true
            for (entry in main) entry.active = false
            for (entry in direct) entry.active = false
            direct = emptyList()
            main = emptyList()
        }
        schedule()
    }

    private fun schedule(): Int {
        val state = threadState.get()
        if (state == null || state.nativeDepth == 0) return reconcile(false)
        if (!state.pendingReconciles.contains(this)) {
            state.pendingReconciles.add(this)
        }
        return 0
    }

    private fun nextChange(): Change? {
        if (direct.isEmpty() && main.isEmpty()) {
            return if (activeLifetime == null) null else Change.REMOVE
        }
        if (activeLifetime == null) return Change.ADD
        return if (actualLevel != desiredLevel) Change.UPDATE else null
    }

    // Only one transition may run. Never wait inside native callback user code:
    // an external remover may already be waiting for this very callback.
    private fun reconcile(callbackOrigin: Boolean): Int {
        var interrupted = false
        try {
            while (true) {
                val change: Change
                val level: Int
                val token: Long
                var id: Long
                val lifetime: SinkLifetime
                synchronized(lock) {
                    while (transitioning) {
                        if (callbackOrigin) return 0
                        try {
                            lock.wait()
                        } catch (_: InterruptedException) {
                            interrupted = true
                        }
                    }
                    change = nextChange() ?: return 0
                    level = desiredLevel
                    id = sinkId
                    token = ++transitionToken
                    transitioning = true
                    completionOwner = CompletionOwner.INITIATOR
                    if (change == Change.ADD) {
                        lifetime = SinkLifetime(nextLifetimeToken++)
                        activeLifetime = lifetime
                    } else {
                        lifetime = activeLifetime!!
                    }
                }

                var error = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.value
                try {
                    error = when (change) {
                        Change.ADD -> {
                            val outId = LongArray(1)
                            val addError = backend.addSink(this, lifetime.token, level, outId)
                            id = outId[0]
                            addError
                        }
                        Change.UPDATE -> backend.setSinkLevel(id, level)
                        Change.REMOVE -> backend.removeSink(id)
                    }
                } catch (_: OutOfMemoryError) {
                    error = QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY.value
                } catch (_: Exception) {
                    error = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.value
                } finally {
                    synchronized(lock) {
                        if (error == 0 && change == Change.REMOVE && !lifetime.destroyed) {
                            // Callback-origin removal may return before onNativeSinkDestroyed.
                            completionOwner = CompletionOwner.DESTROY_CALLBACK
                        } else {
                            if (change == Change.ADD) {
                                if (error == 0 && !lifetime.destroyed) {
                                    notifyOnIdle = true
                                    sinkId = id
                                    actualLevel = level
                                } else {
                                    activeLifetime = null
                                    sinkId = 0L
                                }
                            } else if (change == Change.REMOVE) {
                                if (error == 0 || lifetime.destroyed) {
                                    activeLifetime = null
                                    sinkId = 0L
                                }
                            } else if (error == 0) {
                                actualLevel = level
                            }
                            finishLocked(token)
                        }
                    }
                }
                if (error != 0) return error
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
            notifyIfIdle()
        }
    }

    private fun finishLocked(token: Long) {
        if (transitionToken != token) return
        transitioning = false
        lock.notifyAll()
    }

    private fun notifyIfIdle() {
        val callback = onQuiesced ?: return
        synchronized(lock) {
            if (!notifyOnIdle || transitioning || activeLifetime != null) return
            notifyOnIdle = false
        }
        try {
            callback()
        } catch (_: Exception) {
            // Keep lifecycle teardown non-throwing.
        }
    }

    fun onNativeSinkDestroyed(lifetimeToken: Long) {
        var shouldReconcile = false
        synchronized(lock) {
            val lifetime = activeLifetime
            if (lifetime == null || lifetime.token != lifetimeToken) return
            lifetime.destroyed = true
            if (completionOwner != CompletionOwner.DESTROY_CALLBACK) return
            activeLifetime = null
            sinkId = 0L
            finishLocked(transitionToken)
            shouldReconcile = true
        }
        if (shouldReconcile) {
            try {
                reconcile(true)
            } catch (_: Throwable) {
                // Never leak across JNI.
            }
        }
    }

    fun dispatchFromNative(
        level: Int,
        errorCode: Int,
        detectorId: Long,
        resultId: Long,
        operation: String?,
        message: String?
    ) {
        val state = currentThreadState()
        state.nativeDepth++
        try {
            val severity = LogLevel.fromNativeValue(level) ?: return
            dispatchEvent(
                QrcodeLogEvent(
                    severity,
                    QrcodeResults.QrcodeErrorCode.fromValue(errorCode),
                    operation.orEmpty(),
                    message.orEmpty(),
                    detectorId,
                    resultId
                )
            )
        } catch (_: Throwable) {
            // Never leak managed exceptions across JNI.
        } finally {
            exitNativeLogCallback(state)
        }
    }

    fun dispatch(event: QrcodeLogEvent) {
        dispatchEvent(event)
    }

    private fun exitNativeLogCallback(state: ThreadCallbackState) {
        if (--state.nativeDepth != 0) {
            clearThreadStateIfEmpty(state)
            return
        }
        try {
            while (state.pendingReconciles.isNotEmpty()) {
                val sink = state.pendingReconciles.removeAt(state.pendingReconciles.lastIndex)
                try {
                    sink.reconcile(true)
                } catch (_: Throwable) {
                    // Isolate reconcile errors so remaining pending sinks still drain.
                }
            }
        } finally {
            clearThreadStateIfEmpty(state)
        }
    }

    private fun dispatchEvent(event: QrcodeLogEvent) {
        val immediate: List<Subscription>
        val queued: List<Subscription>
        synchronized(lock) {
            if (closed || event.level.nativeValue < desiredLevel || (direct.isEmpty() && main.isEmpty())) {
                return
            }
            immediate = direct
            queued = main
        }
        inSinkScope {
            deliver(immediate, event)
            if (queued.isNotEmpty()) {
                if (dispatcher.isMainThread()) {
                    deliver(queued, event)
                } else {
                    try {
                        dispatcher.post { inSinkScope { deliver(queued, event) } }
                    } catch (_: Exception) {
                        // Ignore dispatcher failure on managed log delivery.
                    }
                }
            }
        }
    }

    private inline fun inSinkScope(block: () -> Unit) {
        val state = currentThreadState()
        if (state.activeSinks.contains(this)) return
        state.activeSinks.add(this)
        try {
            block()
        } finally {
            state.activeSinks.removeAt(state.activeSinks.lastIndex)
            clearThreadStateIfEmpty(state)
        }
    }

    private fun deliver(snapshot: List<Subscription>, event: QrcodeLogEvent) {
        for (index in snapshot.indices) {
            val entry = snapshot[index]
            if (!entry.active) continue
            try {
                entry.callback.onLog(event)
            } catch (_: Throwable) {
                // A listener must not change the decode result or starve its peers.
            }
        }
    }
}
