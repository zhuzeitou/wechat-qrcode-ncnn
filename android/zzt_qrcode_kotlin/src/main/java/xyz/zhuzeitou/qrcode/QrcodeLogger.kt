package xyz.zhuzeitou.qrcode

/**
 * Caller-owned per-detector logger. A native sink is installed only while listeners are present.
 *
 * Closing this logger removes its managed listeners, tears down its native sink (deferring
 * teardown if called from inside a native log callback), and releases the native logger handle
 * once all active sink lifetimes and detector creation borrows have quiesced.
 */
class QrcodeLogger internal constructor(
    minLevel: LogLevel = LogLevel.WARN,
    private val bridge: NativeBridge,
    dispatcher: MainThreadDispatcher = AndroidMainThread
) : AutoCloseable {
    @JvmOverloads
    constructor(minLevel: LogLevel = LogLevel.WARN) : this(
        minLevel,
        DefaultNativeBridge,
        AndroidMainThread
    )

    private val handleLock = Any()
    private var nativeLoggerHandle: Long
    private var closed = false
    private var activeBorrows = 0
    private val sink: ManagedLogSink

    val isClosed: Boolean
        get() = synchronized(handleLock) { closed }

    init {
        val outHandle = LongArray(1)
        val error = bridge.createLogger(outHandle)
        val handle = outHandle[0]
        if (error != QrcodeResults.QrcodeErrorCode.OK.value || handle == 0L) {
            if (handle != 0L) {
                bridge.releaseLogger(handle)
            }
            val errorCode = if (error != QrcodeResults.QrcodeErrorCode.OK.value) {
                QrcodeResults.QrcodeErrorCode.fromValue(error)
            } else {
                QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL
            }
            throw QrcodeInitializationException(
                errorCode,
                "Failed to initialize QRCode logger: $errorCode"
            )
        }
        nativeLoggerHandle = handle
        sink = ManagedLogSink(
            backend = object : SinkBackend {
                override fun addSink(
                    sink: ManagedLogSink,
                    lifetimeToken: Long,
                    minLevel: Int,
                    outSinkId: LongArray
                ): Int {
                    val loggerHandle = tryBorrowNativeHandle()
                    if (loggerHandle == 0L) {
                        return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
                    }
                    try {
                        return bridge.addLogSink(loggerHandle, sink, lifetimeToken, minLevel, outSinkId)
                    } finally {
                        endBorrowNativeHandle()
                    }
                }

                override fun removeSink(sinkId: Long): Int {
                    val loggerHandle = synchronized(handleLock) { nativeLoggerHandle }
                    if (loggerHandle == 0L) {
                        return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
                    }
                    return bridge.removeLogSink(loggerHandle, sinkId)
                }

                override fun setSinkLevel(sinkId: Long, minLevel: Int): Int {
                    val loggerHandle = synchronized(handleLock) { nativeLoggerHandle }
                    if (loggerHandle == 0L) {
                        return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
                    }
                    return bridge.setLogSinkLevel(loggerHandle, sinkId, minLevel)
                }
            },
            dispatcher = dispatcher,
            minLevel = minLevel,
            onQuiesced = ::releaseNativeHandleIfReady
        )
    }

    fun add(callback: QrcodeLogCallback) = sink.add(callback)
    fun remove(callback: QrcodeLogCallback) = sink.remove(callback)
    fun clear() = sink.clear()
    fun addMainThread(callback: QrcodeLogCallback) = sink.addMainThread(callback)
    fun removeMainThread(callback: QrcodeLogCallback) = sink.removeMainThread(callback)
    fun clearMainThread() = sink.clearMainThread()

    fun setMinimumLevel(minLevel: LogLevel): Int {
        if (isClosed) return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.value
        return sink.setMinimumLevel(minLevel)
    }

    override fun close() {
        synchronized(handleLock) {
            if (closed) return
            closed = true
        }
        sink.close()
        releaseNativeHandleIfReady()
    }

    internal fun dispatchManaged(event: QrcodeLogEvent) = sink.dispatch(event)

    internal fun tryBorrowNativeHandle(): Long {
        synchronized(handleLock) {
            if (closed || nativeLoggerHandle == 0L) return 0L
            ++activeBorrows
            return nativeLoggerHandle
        }
    }

    internal fun endBorrowNativeHandle() {
        synchronized(handleLock) {
            if (activeBorrows > 0) --activeBorrows
        }
        releaseNativeHandleIfReady()
    }

    private fun releaseNativeHandleIfReady() {
        val handleToRelease: Long
        synchronized(handleLock) {
            if (!closed || activeBorrows != 0 || nativeLoggerHandle == 0L || !sink.isClosedAndQuiesced) {
                return
            }
            handleToRelease = nativeLoggerHandle
            nativeLoggerHandle = 0L
        }
        bridge.releaseLogger(handleToRelease)
    }
}
