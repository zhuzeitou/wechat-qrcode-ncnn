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

internal fun interface SinkBackend {
    fun configure(enabled: Boolean, minLevel: Int): Int
}

internal class ManagedLogSink(
    private val backend: SinkBackend,
    private val dispatcher: MainThreadDispatcher
) {
    private class Subscription(val callback: QrcodeLogCallback) {
        @Volatile var active = true
    }

    private companion object {
        // Shared across sinks: an inner callback must not clear the outer frame.
        val frames = ThreadLocal<ArrayList<ManagedLogSink>>()
    }

    private val lock = java.lang.Object()
    private var direct = emptyList<Subscription>()
    private var main = emptyList<Subscription>()
    private var level = LogLevel.WARN.nativeValue
    private var installedLevel: Int? = null
    private var transitioning = false
    private var posted = false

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
        synchronized(lock) { level = minLevel.nativeValue }
        return schedule()
    }

    private fun schedule(): Int {
        if (frames.get().isNullOrEmpty()) return reconcile()
        synchronized(lock) {
            val target = if (direct.isEmpty() && main.isEmpty()) null else level
            if (posted || (!transitioning && target == installedLevel)) return 0
            posted = true
        }
        if (!dispatcher.post {
                synchronized(lock) { posted = false }
                reconcile()
            }) {
            synchronized(lock) { posted = false }
            return QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.value
        }
        return 0
    }

    private fun reconcile(): Int {
        var interrupted = false
        try {
            while (true) {
                val target: Int?
                val min: Int
                synchronized(lock) {
                    while (transitioning) {
                        try { lock.wait() } catch (_: InterruptedException) { interrupted = true }
                    }
                    min = level
                    target = if (direct.isEmpty() && main.isEmpty()) null else min
                    if (target == installedLevel) return 0
                    transitioning = true
                }
                try {
                    val error = backend.configure(target != null, min)
                    if (error != 0) return error
                    synchronized(lock) { installedLevel = target }
                } finally {
                    synchronized(lock) {
                        transitioning = false
                        lock.notifyAll()
                    }
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun dispatchFromNative(
        level: Int, errorCode: Int, detectorId: Long, resultId: Long, operation: String?, message: String?
    ) {
        val severity = LogLevel.fromNativeValue(level) ?: return
        dispatch(QrcodeLogEvent(severity, QrcodeResults.QrcodeErrorCode.fromValue(errorCode),
            operation.orEmpty(), message.orEmpty(), detectorId, resultId))
    }

    fun dispatch(event: QrcodeLogEvent) {
        val immediate: List<Subscription>
        val queued: List<Subscription>
        synchronized(lock) {
            if (event.level.nativeValue < level || (direct.isEmpty() && main.isEmpty())) return
            immediate = direct
            queued = main
        }
        inFrame {
            deliver(immediate, event)
            if (queued.isNotEmpty()) {
                if (dispatcher.isMainThread()) deliver(queued, event)
                else dispatcher.post { inFrame { deliver(queued, event) } }
            }
        }
    }

    private inline fun inFrame(block: () -> Unit) {
        val stack = frames.get() ?: ArrayList<ManagedLogSink>(2).also { frames.set(it) }
        if (stack.contains(this)) return
        stack.add(this)
        try { block() } finally { stack.removeAt(stack.lastIndex) }
    }

    private fun deliver(snapshot: List<Subscription>, event: QrcodeLogEvent) {
        for (index in snapshot.indices) {
            val entry = snapshot[index]
            if (!entry.active) continue
            try { entry.callback.onLog(event) } catch (_: Throwable) {
                // A listener must not change the decode result or starve its peers.
            }
        }
    }
}
