package xyz.zhuzeitou.qrcode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;

/** Native backend seam for configuring a managed log sink. */
interface SinkBackend {
    int configure(boolean enabled, int minLevel);
}

/** Main-thread execution seam for managed log delivery and deferred sink reconciliation. */
interface MainThreadDispatcher {
    boolean isMainThread();

    boolean post(Runnable task);
}

/**
 * Thread-safe managed log sink state machine shared by runtime and per-logger log facades.
 */
final class ManagedLogSink {
    private static final Subscription[] EMPTY_SUBSCRIPTIONS = new Subscription[0];
    private static final ThreadLocal<ArrayList<ManagedLogSink>> ACTIVE_SINKS = new ThreadLocal<>();

    private static final class Subscription {
        final QrcodeLogCallback callback;
        volatile boolean active = true;

        Subscription(QrcodeLogCallback callback) {
            this.callback = callback;
        }
    }

    private final SinkBackend backend;
    private final MainThreadDispatcher dispatcher;
    private final Object lock = new Object();

    private Subscription[] directSubs = EMPTY_SUBSCRIPTIONS;
    private Subscription[] mainThreadSubs = EMPTY_SUBSCRIPTIONS;

    private boolean desiredEnabled;
    private boolean actualEnabled;
    private int desiredLevel = LogLevel.WARN.nativeValue();
    private int actualLevel = LogLevel.WARN.nativeValue();
    private long desiredGeneration;
    private boolean reconcilePosted;
    private boolean reconciling;
    private int lastError;

    ManagedLogSink(SinkBackend backend, MainThreadDispatcher dispatcher) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
    }

    void add(QrcodeLogCallback callback) {
        if (callback == null) {
            return;
        }
        synchronized (lock) {
            Subscription[] next = addSubscription(directSubs, callback);
            if (next == directSubs) {
                return;
            }
            directSubs = next;
            updateDesiredEnabledLocked();
        }
        scheduleReconcile();
    }

    void remove(QrcodeLogCallback callback) {
        if (callback == null) {
            return;
        }
        synchronized (lock) {
            Subscription[] next = removeSubscription(directSubs, callback);
            if (next == directSubs) {
                return;
            }
            directSubs = next;
            updateDesiredEnabledLocked();
        }
        scheduleReconcile();
    }

    void clear() {
        synchronized (lock) {
            if (directSubs.length == 0) {
                return;
            }
            directSubs = clearSubscriptions(directSubs);
            updateDesiredEnabledLocked();
        }
        scheduleReconcile();
    }

    void addMainThread(QrcodeLogCallback callback) {
        if (callback == null) {
            return;
        }
        synchronized (lock) {
            Subscription[] next = addSubscription(mainThreadSubs, callback);
            if (next == mainThreadSubs) {
                return;
            }
            mainThreadSubs = next;
            updateDesiredEnabledLocked();
        }
        scheduleReconcile();
    }

    void removeMainThread(QrcodeLogCallback callback) {
        if (callback == null) {
            return;
        }
        synchronized (lock) {
            Subscription[] next = removeSubscription(mainThreadSubs, callback);
            if (next == mainThreadSubs) {
                return;
            }
            mainThreadSubs = next;
            updateDesiredEnabledLocked();
        }
        scheduleReconcile();
    }

    void clearMainThread() {
        synchronized (lock) {
            if (mainThreadSubs.length == 0) {
                return;
            }
            mainThreadSubs = clearSubscriptions(mainThreadSubs);
            updateDesiredEnabledLocked();
        }
        scheduleReconcile();
    }

    int setMinimumLevel(LogLevel minLevel) {
        if (minLevel == null) {
            return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue();
        }
        int nativeLevel = minLevel.nativeValue();
        synchronized (lock) {
            if (nativeLevel != desiredLevel) {
                desiredLevel = nativeLevel;
                ++desiredGeneration;
            }
        }
        scheduleReconcile();
        synchronized (lock) {
            return lastError;
        }
    }

    boolean shouldDispatch(LogLevel level) {
        if (level == null) {
            return false;
        }
        synchronized (lock) {
            return (directSubs.length > 0 || mainThreadSubs.length > 0)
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
        LogLevel logLevel = LogLevel.fromNativeValue(level);
        if (logLevel == null) {
            return;
        }
        QrcodeResults.QrcodeErrorCode mappedError = QrcodeResults.QrcodeErrorCode.fromValue(errorCode);
        dispatch(new QrcodeLogEvent(logLevel, mappedError, operation, message, detectorId, resultId));
    }

    void dispatch(QrcodeLogEvent event) {
        if (event == null || !enterActiveSink()) {
            return;
        }
        try {
            final Subscription[] directSnapshot;
            final Subscription[] mainSnapshot;
            synchronized (lock) {
                if (event.getLevel().nativeValue() < desiredLevel) {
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
                }
            }
        } finally {
            exitActiveSink();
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
        active.remove(active.size() - 1);
    }

    private static boolean isDispatchingOnCurrentThread() {
        ArrayList<ManagedLogSink> active = ACTIVE_SINKS.get();
        return active != null && !active.isEmpty();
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

    private static Subscription[] clearSubscriptions(Subscription[] current) {
        for (Subscription sub : current) {
            sub.active = false;
        }
        return EMPTY_SUBSCRIPTIONS;
    }

    private void updateDesiredEnabledLocked() {
        boolean enabled = directSubs.length > 0 || mainThreadSubs.length > 0;
        if (enabled != desiredEnabled) {
            desiredEnabled = enabled;
            ++desiredGeneration;
        }
    }

    private boolean isInSyncLocked() {
        return desiredLevel >= 0
                && desiredLevel <= 4
                && actualEnabled == desiredEnabled
                && (!actualEnabled || actualLevel == desiredLevel);
    }

    private void scheduleReconcile() {
        if (isDispatchingOnCurrentThread()) {
            boolean shouldPost = false;
            synchronized (lock) {
                if (!reconciling && isInSyncLocked()) {
                    lastError = 0;
                    return;
                }
                if (!reconcilePosted) {
                    reconcilePosted = true;
                    shouldPost = true;
                }
            }
            if (shouldPost) {
                boolean posted = false;
                try {
                    posted = dispatcher.post(this::reconcile);
                } finally {
                    if (!posted) {
                        synchronized (lock) {
                            reconcilePosted = false;
                        }
                    }
                }
            }
            return;
        }
        reconcile();
    }

    private void reconcile() {
        boolean interrupted = false;
        synchronized (lock) {
            reconcilePosted = false;
            while (reconciling) {
                try {
                    lock.wait();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (isInSyncLocked()) {
                lastError = 0;
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            reconciling = true;
        }
        try {
            while (true) {
                final boolean enabled;
                final int level;
                final long generation;
                synchronized (lock) {
                    if (desiredLevel < 0 || desiredLevel > 4) {
                        break;
                    }
                    if (isInSyncLocked()) {
                        lastError = 0;
                        break;
                    }
                    enabled = desiredEnabled;
                    level = desiredLevel;
                    generation = desiredGeneration;
                }
                int error = backend.configure(enabled, level);
                synchronized (lock) {
                    lastError = error;
                    if (error == 0) {
                        actualEnabled = enabled;
                        actualLevel = level;
                    }
                    if (generation == desiredGeneration || error != 0) {
                        break;
                    }
                }
            }
        } finally {
            synchronized (lock) {
                reconciling = false;
                lock.notifyAll();
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
