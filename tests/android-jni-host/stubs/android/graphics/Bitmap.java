package android.graphics;

import java.nio.Buffer;

public abstract class Bitmap {
    public enum Config {
        ALPHA_8,
        RGB_565,
        ARGB_8888,
        HARDWARE
    }

    public abstract boolean isRecycled();

    public abstract int getWidth();

    public abstract int getHeight();

    public abstract Config getConfig();

    public abstract int getByteCount();

    public abstract int getRowBytes();

    public abstract void copyPixelsToBuffer(Buffer dst);

    public abstract void getPixels(
            int[] pixels,
            int offset,
            int stride,
            int x,
            int y,
            int width,
            int height
    );
}
