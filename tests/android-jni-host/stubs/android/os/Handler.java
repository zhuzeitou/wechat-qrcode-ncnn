package android.os;

import java.util.Objects;

public class Handler {
    private final Looper looper;

    public Handler() {
        Looper current = Looper.myLooper();
        if (current == null) {
            throw new IllegalStateException("Can't create handler inside thread that has not called Looper.prepare()");
        }
        this.looper = current;
    }

    public Handler(Looper looper) {
        this.looper = Objects.requireNonNull(looper, "looper");
    }

    public Looper getLooper() {
        return looper;
    }

    public boolean post(Runnable r) {
        return looper.enqueue(r);
    }

    public static void drainPending() {
        Looper looper = Looper.myLooper();
        if (looper == null) {
            throw new IllegalStateException("No Looper prepared for current thread");
        }
        looper.drainPending();
    }
}
