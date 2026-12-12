package xyz.zhuzeitou.qrcode

/** Direct listeners may run concurrently on arbitrary calling threads. */
fun interface QrcodeLogCallback {
    fun onLog(event: QrcodeLogEvent)
}

/** Runtime logging. A native sink is installed only while listeners are present. */
object QrcodeLog {
    internal val runtimeSink = ManagedLogSink(
        SinkBackend { enabled, level -> NativeLib.configureLogSink(enabled, level) }, AndroidMainThread
    )

    fun add(callback: QrcodeLogCallback) = runtimeSink.add(callback)
    fun remove(callback: QrcodeLogCallback) = runtimeSink.remove(callback)
    fun clear() = runtimeSink.clear()
    fun addMainThread(callback: QrcodeLogCallback) = runtimeSink.addMainThread(callback)
    fun removeMainThread(callback: QrcodeLogCallback) = runtimeSink.removeMainThread(callback)
    fun clearMainThread() = runtimeSink.clearMainThread()
    fun setMinimumLevel(minLevel: LogLevel): Int = runtimeSink.setMinimumLevel(minLevel)

    internal fun logManaged(
        level: LogLevel, errorCode: QrcodeResults.QrcodeErrorCode, operation: String, message: String
    ) = runtimeSink.dispatch(QrcodeLogEvent(level, errorCode, operation, message, 0, 0))
}
