package android.os;

import java.util.ArrayDeque;

public final class Looper {
    private static final ThreadLocal<Looper> THREAD_LOOPER = new ThreadLocal<>();
    private static volatile Looper mainLooper;

    private final Thread thread;
    private final Object queueLock = new Object();
    private final ArrayDeque<Runnable> queue = new ArrayDeque<>();

    private Looper(Thread thread) {
        this.thread = thread;
    }

    public static void prepare() {
        if (THREAD_LOOPER.get() != null) {
            throw new IllegalStateException("Only one Looper may be created per thread");
        }
        THREAD_LOOPER.set(new Looper(Thread.currentThread()));
    }

    public static synchronized void prepareMainLooper() {
        Thread current = Thread.currentThread();
        if (mainLooper != null) {
            if (mainLooper.thread == current) {
                THREAD_LOOPER.set(mainLooper);
                return;
            }
            throw new IllegalStateException("Main Looper already prepared on another thread");
        }
        if (THREAD_LOOPER.get() != null) {
            throw new IllegalStateException("Looper already prepared on this thread");
        }
        Looper looper = new Looper(current);
        THREAD_LOOPER.set(looper);
        mainLooper = looper;
    }

    public static Looper getMainLooper() {
        return mainLooper;
    }

    public static Looper myLooper() {
        return THREAD_LOOPER.get();
    }

    public Thread getThread() {
        return thread;
    }

    boolean enqueue(Runnable task) {
        if (task == null) {
            return false;
        }
        synchronized (queueLock) {
            queue.addLast(task);
        }
        return true;
    }

    void drainPending() {
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("drainPending must be called on the Looper thread");
        }
        while (true) {
            Runnable next;
            synchronized (queueLock) {
                next = queue.pollFirst();
            }
            if (next == null) {
                return;
            }
            next.run();
        }
    }
}
