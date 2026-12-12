package xyz.zhuzeitou.qrcode

/** Direct listeners may run concurrently on arbitrary calling threads. */
fun interface QrcodeLogCallback {
    fun onLog(event: QrcodeLogEvent)
}

/** Runtime logging. A native sink is installed only while listeners are present. */
object QrcodeLog {
    private object RuntimeSinkBackend : SinkBackend {
        override fun addSink(
            sink: ManagedLogSink,
            lifetimeToken: Long,
            minLevel: Int,
            outSinkId: LongArray
        ): Int = NativeLib.addLogSink(0L, sink, lifetimeToken, minLevel, outSinkId)

        override fun removeSink(sinkId: Long): Int = NativeLib.removeLogSink(0L, sinkId)

        override fun setSinkLevel(sinkId: Long, minLevel: Int): Int =
            NativeLib.setLogSinkLevel(0L, sinkId, minLevel)
    }

    internal val runtimeSink = ManagedLogSink(RuntimeSinkBackend, AndroidMainThread)

    fun add(callback: QrcodeLogCallback) = runtimeSink.add(callback)
    fun remove(callback: QrcodeLogCallback) = runtimeSink.remove(callback)
    fun clear() = runtimeSink.clear()
    fun addMainThread(callback: QrcodeLogCallback) = runtimeSink.addMainThread(callback)
    fun removeMainThread(callback: QrcodeLogCallback) = runtimeSink.removeMainThread(callback)
    fun clearMainThread() = runtimeSink.clearMainThread()
    fun setMinimumLevel(minLevel: LogLevel): Int = runtimeSink.setMinimumLevel(minLevel)

    internal fun logManaged(
        level: LogLevel, errorCode: QrcodeResults.QrcodeErrorCode, operation: String, message: String
    ) = runtimeSink.dispatch(QrcodeLogEvent(level, errorCode, operation, message, 0L, 0L))
}
