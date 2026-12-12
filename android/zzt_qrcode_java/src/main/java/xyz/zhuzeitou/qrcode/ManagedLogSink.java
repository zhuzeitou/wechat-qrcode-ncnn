package xyz.zhuzeitou.qrcode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;

/** Native backend seam for managing per-sink registration and level updates. */
interface SinkBackend {
    int addSink(ManagedLogSink sink, long token, int minLevel, long[] outId);

    int removeSink(long sinkId);

    int setSinkLevel(long sinkId, int minLevel);
}

/** Shared {@link SinkBackend} backed by {@link NativeBridge} for a runtime or custom logger handle. */
final class BridgeSinkBackend implements SinkBackend {
    private final NativeBridge bridge;
    private final long loggerHandle;

    BridgeSinkBackend(NativeBridge bridge, long loggerHandle) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.loggerHandle = loggerHandle;
    }

    @Override
    public int addSink(ManagedLogSink sink, long token, int minLevel, long[] outId) {
        return bridge.addLogSink(loggerHandle, sink, token, minLevel, outId);
    }

    @Override
    public int removeSink(long sinkId) {
        return bridge.removeLogSink(loggerHandle, sinkId);
    }

    @Override
    public int setSinkLevel(long sinkId, int minLevel) {
        return bridge.setLogSinkLevel(loggerHandle, sinkId, minLevel);
    }
}

/** Main-thread execution seam for managed log delivery. */
interface MainThreadDispatcher {
    boolean isMainThread();

    boolean post(Runnable task);
}

/**
 * Thread-safe managed log sink state machine shared by runtime and per-logger log facades.
 */
final class ManagedLogSink {
    private enum CompletionOwner {
        INITIATOR,
        DESTROY_CALLBACK
    }

    private enum Change {
        ADD,
        UPDATE,
        REMOVE
    }

    private static final class Subscription {
        final QrcodeLogCallback callback;
        volatile boolean active = true;

        Subscription(QrcodeLogCallback callback) {
            this.callback = callback;
        }
    }

    private static final class SinkAttachment {
        final long token;
        long sinkId;
        boolean destroyed;

        SinkAttachment(long token) {
            this.token = token;
        }
    }

    private static final Subscription[] EMPTY_SUBSCRIPTIONS = new Subscription[0];
    private static final ThreadLocal<int[]> NATIVE_CALLBACK_DEPTH = new ThreadLocal<>();
    private static final ThreadLocal<ArrayList<ManagedLogSink>> PENDING_RECONCILES = new ThreadLocal<>();
    private static final ThreadLocal<ArrayList<ManagedLogSink>> ACTIVE_SINKS = new ThreadLocal<>();

    private final SinkBackend backend;
    private final MainThreadDispatcher dispatcher;
    private final Runnable onQuiesced;
    private final Object lock = new Object();

    private Subscription[] directSubs = EMPTY_SUBSCRIPTIONS;
    private Subscription[] mainThreadSubs = EMPTY_SUBSCRIPTIONS;

    private boolean closed;
    private boolean notifyOnIdle;
    private boolean transitioning;
    private long transitionToken;
    private long nextLifetimeToken;
    private CompletionOwner completionOwner = CompletionOwner.INITIATOR;
    private int desiredLevel;
    private int actualLevel;
    private SinkAttachment attachment;
    private SinkAttachment inFlightAdd;

    ManagedLogSink(SinkBackend backend, MainThreadDispatcher dispatcher) {
        this(backend, dispatcher, LogLevel.WARN, null);
    }

    ManagedLogSink(SinkBackend backend, MainThreadDispatcher dispatcher, LogLevel minLevel) {
        this(backend, dispatcher, minLevel, null);
    }

    ManagedLogSink(
            SinkBackend backend,
            MainThreadDispatcher dispatcher,
            LogLevel minLevel,
            Runnable onQuiesced
    ) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        this.desiredLevel = Objects.requireNonNull(minLevel, "minLevel").nativeValue();
        this.actualLevel = this.desiredLevel;
        this.onQuiesced = onQuiesced;
    }

    boolean isQuiesced() {
        synchronized (lock) {
            return !transitioning && attachment == null;
        }
    }

    void add(QrcodeLogCallback callback) {
        editSubscription(callback, false, true);
    }

    void remove(QrcodeLogCallback callback) {
        editSubscription(callback, false, false);
    }

    void clear() {
        clearSubscriptions(false);
    }

    void addMainThread(QrcodeLogCallback callback) {
        editSubscription(callback, true, true);
    }

    void removeMainThread(QrcodeLogCallback callback) {
        editSubscription(callback, true, false);
    }

    void clearMainThread() {
        clearSubscriptions(true);
    }

    int setMinimumLevel(LogLevel minLevel) {
        if (minLevel == null) {
            return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue();
        }
        int nativeLevel = minLevel.nativeValue();
        synchronized (lock) {
            if (closed) {
                return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue();
            }
            desiredLevel = nativeLevel;
        }
        return scheduleReconcile();
    }

    void close() {
        synchronized (lock) {
            if (!closed) {
                notifyOnIdle = true;
            }
            closed = true;
            for (Subscription sub : mainThreadSubs) {
                sub.active = false;
            }
            for (Subscription sub : directSubs) {
                sub.active = false;
            }
            directSubs = EMPTY_SUBSCRIPTIONS;
            mainThreadSubs = EMPTY_SUBSCRIPTIONS;
        }
        scheduleReconcile();
    }

    boolean shouldDispatch(LogLevel level) {
        if (level == null) {
            return false;
        }
        synchronized (lock) {
            return !closed
                    && (directSubs.length > 0 || mainThreadSubs.length > 0)
                    && level.nativeValue() >= desiredLevel;
        }
    }

    void dispatchFromNative(
            int level,
            int errorCode,
            long detectorId,
            long resultId,
            String operation,
            String message
    ) {
        enterNativeLogCallback();
        try {
            LogLevel logLevel = LogLevel.fromNativeValue(level);
            if (logLevel == null) {
                return;
            }
            QrcodeResults.QrcodeErrorCode mappedError = QrcodeResults.QrcodeErrorCode.fromValue(errorCode);
            dispatch(new QrcodeLogEvent(logLevel, mappedError, operation, message, detectorId, resultId));
        } catch (Throwable ignored) {
            // Logging must not alter native QR operation or leak exceptions across JNI.
        } finally {
            exitNativeLogCallback();
        }
    }

    void dispatch(QrcodeLogEvent event) {
        if (event == null || !enterActiveSink()) {
            return;
        }
        try {
            final Subscription[] directSnapshot;
            final Subscription[] mainSnapshot;
            synchronized (lock) {
                if (closed || event.getLevel().nativeValue() < desiredLevel) {
                    return;
                }
                directSnapshot = this.directSubs;
                mainSnapshot = this.mainThreadSubs;
                if (directSnapshot.length == 0 && mainSnapshot.length == 0) {
                    return;
                }
            }
            deliverSnapshot(directSnapshot, event);
            if (hasActiveSubscription(mainSnapshot)) {
                if (dispatcher.isMainThread()) {
                    deliverSnapshot(mainSnapshot, event);
                } else {
                    try {
                        dispatcher.post(() -> {
                            if (!enterActiveSink()) {
                                return;
                            }
                            try {
                                deliverSnapshot(mainSnapshot, event);
                            } finally {
                                exitActiveSink();
                            }
                        });
                    } catch (Throwable ignored) {
                        // Isolate dispatcher failures from callers and native callbacks.
                    }
                }
            }
        } finally {
            exitActiveSink();
        }
    }

    void onNativeSinkDestroyed(long lifetimeToken) {
        boolean shouldReconcile = false;
        synchronized (lock) {
            if (inFlightAdd != null && inFlightAdd.token == lifetimeToken) {
                inFlightAdd.destroyed = true;
                return;
            }
            if (attachment == null || attachment.token != lifetimeToken) {
                return;
            }
            attachment.destroyed = true;
            if (transitioning && completionOwner != CompletionOwner.DESTROY_CALLBACK) {
                return;
            }
            attachment = null;
            finishLocked(transitionToken);
            shouldReconcile = true;
        }
        if (shouldReconcile) {
            reconcile(true);
        }
    }

    private void editSubscription(QrcodeLogCallback callback, boolean mainThread, boolean add) {
        if (callback == null) {
            return;
        }
        synchronized (lock) {
            if (closed) {
                return;
            }
            Subscription[] current = mainThread ? mainThreadSubs : directSubs;
            Subscription[] next = add ? addSubscription(current, callback) : removeSubscription(current, callback);
            if (next == current) {
                return;
            }
            if (mainThread) {
                mainThreadSubs = next;
            } else {
                directSubs = next;
            }
        }
        scheduleReconcile();
    }

    private void clearSubscriptions(boolean mainThread) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            Subscription[] current = mainThread ? mainThreadSubs : directSubs;
            if (current.length == 0) {
                return;
            }
            for (Subscription sub : current) {
                sub.active = false;
            }
            if (mainThread) {
                mainThreadSubs = EMPTY_SUBSCRIPTIONS;
            } else {
                directSubs = EMPTY_SUBSCRIPTIONS;
            }
        }
        scheduleReconcile();
    }

    private static void enterNativeLogCallback() {
        int[] depth = NATIVE_CALLBACK_DEPTH.get();
        if (depth == null) {
            NATIVE_CALLBACK_DEPTH.set(new int[]{1});
        } else {
            depth[0]++;
        }
    }

    private static void exitNativeLogCallback() {
        int[] depth = NATIVE_CALLBACK_DEPTH.get();
        if (depth == null || --depth[0] > 0) {
            return;
        }
        NATIVE_CALLBACK_DEPTH.remove();
        ArrayList<ManagedLogSink> pending = PENDING_RECONCILES.get();
        if (pending == null) {
            return;
        }
        try {
            while (!pending.isEmpty()) {
                ManagedLogSink sink = pending.remove(pending.size() - 1);
                sink.reconcile(true);
            }
        } finally {
            PENDING_RECONCILES.remove();
        }
    }

    private boolean enterActiveSink() {
        ArrayList<ManagedLogSink> active = ACTIVE_SINKS.get();
        if (active == null) {
            active = new ArrayList<>(2);
            ACTIVE_SINKS.set(active);
        } else {
            for (int i = 0, size = active.size(); i < size; i++) {
                if (active.get(i) == this) {
                    return false;
                }
            }
        }
        active.add(this);
        return true;
    }

    private static void exitActiveSink() {
        ArrayList<ManagedLogSink> active = ACTIVE_SINKS.get();
        if (active == null || active.isEmpty()) {
            ACTIVE_SINKS.remove();
            return;
        }
        active.remove(active.size() - 1);
        if (active.isEmpty()) {
            ACTIVE_SINKS.remove();
        }
    }

    private static void deliverSnapshot(Subscription[] snapshot, QrcodeLogEvent event) {
        for (Subscription sub : snapshot) {
            if (!sub.active) {
                continue;
            }
            try {
                sub.callback.onLog(event);
            } catch (Throwable ignored) {
                // Logging must not alter native QR operation.
            }
        }
    }

    private static boolean hasActiveSubscription(Subscription[] snapshot) {
        for (Subscription sub : snapshot) {
            if (sub.active) {
                return true;
            }
        }
        return false;
    }

    private static Subscription[] addSubscription(Subscription[] current, QrcodeLogCallback callback) {
        for (Subscription sub : current) {
            if (sub.active && sub.callback.equals(callback)) {
                return current;
            }
        }
        Subscription[] next = Arrays.copyOf(current, current.length + 1);
        next[current.length] = new Subscription(callback);
        return next;
    }

    private static Subscription[] removeSubscription(Subscription[] current, QrcodeLogCallback callback) {
        int index = -1;
        for (int i = 0; i < current.length; i++) {
            if (current[i].callback.equals(callback)) {
                index = i;
                break;
            }
        }
        if (index < 0) {
            return current;
        }
        current[index].active = false;
        if (current.length == 1) {
            return EMPTY_SUBSCRIPTIONS;
        }
        Subscription[] next = new Subscription[current.length - 1];
        System.arraycopy(current, 0, next, 0, index);
        System.arraycopy(current, index + 1, next, index, current.length - index - 1);
        return next;
    }

    private int scheduleReconcile() {
        int[] depth = NATIVE_CALLBACK_DEPTH.get();
        if (depth == null || depth[0] == 0) {
            return reconcile(false);
        }
        ArrayList<ManagedLogSink> pending = PENDING_RECONCILES.get();
        if (pending == null) {
            pending = new ArrayList<>(2);
            PENDING_RECONCILES.set(pending);
        }
        if (!pending.contains(this)) {
            pending.add(this);
        }
        return 0;
    }

    private Change nextChangeLocked() {
        if (directSubs.length == 0 && mainThreadSubs.length == 0) {
            return attachment == null ? null : Change.REMOVE;
        }
        if (attachment == null) {
            return Change.ADD;
        }
        return actualLevel != desiredLevel ? Change.UPDATE : null;
    }

    // Only one transition may run at a time. Never wait inside native user code:
    // an external remover may already be waiting for that very callback.
    private int reconcile(boolean callbackOrigin) {
        boolean interrupted = false;
        try {
            while (true) {
                final Change change;
                final int level;
                final long token;
                long id;
                SinkAttachment currentAttachment;
                synchronized (lock) {
                    while (transitioning) {
                        if (callbackOrigin) {
                            return 0;
                        }
                        try {
                            lock.wait();
                        } catch (InterruptedException ignored) {
                            interrupted = true;
                        }
                    }
                    change = nextChangeLocked();
                    if (change == null) {
                        break;
                    }
                    level = desiredLevel;
                    currentAttachment = attachment;
                    id = currentAttachment != null ? currentAttachment.sinkId : 0L;
                    token = ++transitionToken;
                    transitioning = true;
                    completionOwner = CompletionOwner.INITIATOR;
                    if (change == Change.ADD) {
                        currentAttachment = new SinkAttachment(++nextLifetimeToken);
                        inFlightAdd = currentAttachment;
                    }
                }

                int error = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.getValue();
                try {
                    if (change == Change.ADD) {
                        long[] outSinkId = new long[1];
                        error = backend.addSink(this, currentAttachment.token, level, outSinkId);
                        id = outSinkId[0];
                    } else if (change == Change.UPDATE) {
                        error = backend.setSinkLevel(id, level);
                    } else {
                        error = backend.removeSink(id);
                    }
                } catch (OutOfMemoryError ignored) {
                    error = QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY.getValue();
                } catch (RuntimeException ignored) {
                    error = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.getValue();
                } finally {
                    synchronized (lock) {
                        if (change == Change.ADD) {
                            inFlightAdd = null;
                        }
                        if (error == 0 && change == Change.REMOVE && !currentAttachment.destroyed) {
                            // Callback-origin removal may return before destroy_user_data runs.
                            completionOwner = CompletionOwner.DESTROY_CALLBACK;
                        } else {
                            if (error == 0) {
                                if (change == Change.REMOVE
                                        || (change == Change.ADD && currentAttachment.destroyed)) {
                                    attachment = null;
                                } else {
                                    currentAttachment.sinkId = id;
                                    attachment = currentAttachment;
                                }
                                if (change == Change.ADD) {
                                    notifyOnIdle = true;
                                }
                                actualLevel = level;
                            } else if (change == Change.REMOVE && currentAttachment.destroyed) {
                                attachment = null;
                            }
                            finishLocked(token);
                        }
                    }
                }
                if (error != 0) {
                    notifyIfIdle();
                    return error;
                }
            }
            notifyIfIdle();
            return 0;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void notifyIfIdle() {
        if (onQuiesced == null) {
            return;
        }
        synchronized (lock) {
            if (!notifyOnIdle || transitioning || attachment != null) {
                return;
            }
            notifyOnIdle = false;
        }
        try {
            onQuiesced.run();
        } catch (RuntimeException ignored) {
            // Do not leak runtime exceptions from quiescence hooks.
        }
    }

    private void finishLocked(long token) {
        if (transitionToken != token) {
            return;
        }
        transitioning = false;
        lock.notifyAll();
    }
}
