package xyz.zhuzeitou.qrcode;

import android.os.Handler;
import android.os.Looper;

/** Library-wide runtime logging facade. */
public final class QrcodeLog {
    static final class AndroidMainThreadDispatcher implements MainThreadDispatcher {
        static final AndroidMainThreadDispatcher INSTANCE = new AndroidMainThreadDispatcher();

        private static final class HandlerHolder {
            static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
        }

        @Override
        public boolean isMainThread() {
            Looper mainLooper = Looper.getMainLooper();
            return mainLooper != null && Looper.myLooper() == mainLooper;
        }

        @Override
        public boolean post(Runnable task) {
            return HandlerHolder.MAIN_HANDLER.post(task);
        }
    }

    static final ManagedLogSink runtimeSink = new ManagedLogSink(
            new BridgeSinkBackend(NativeBridge.DEFAULT, 0L),
            AndroidMainThreadDispatcher.INSTANCE
    );

    private QrcodeLog() {
    }

    public static void add(QrcodeLogCallback callback) {
        runtimeSink.add(callback);
    }

    public static void remove(QrcodeLogCallback callback) {
        runtimeSink.remove(callback);
    }

    public static void clear() {
        runtimeSink.clear();
    }

    public static void addMainThread(QrcodeLogCallback callback) {
        runtimeSink.addMainThread(callback);
    }

    public static void removeMainThread(QrcodeLogCallback callback) {
        runtimeSink.removeMainThread(callback);
    }

    public static void clearMainThread() {
        runtimeSink.clearMainThread();
    }

    public static int setMinimumLevel(LogLevel minLevel) {
        return minLevel == null
                ? QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue()
                : runtimeSink.setMinimumLevel(minLevel);
    }

    static void logManaged(
            LogLevel level,
            QrcodeResults.QrcodeErrorCode errorCode,
            String operation,
            String message
    ) {
        if (level == null || message == null || !runtimeSink.shouldDispatch(level)) {
            return;
        }
        runtimeSink.dispatch(new QrcodeLogEvent(level, errorCode, operation, message, 0L, 0L));
    }
}
