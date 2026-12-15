package xyz.zhuzeitou.qrcode;

import android.graphics.Bitmap;

import java.nio.ByteBuffer;

public class NativeLib {
    static {
        System.loadLibrary("zzt_qrcode_jni");
    }

    static void dispatchLog(
            Object sink,
            int level,
            int errorCode,
            long detectorId,
            long resultId,
            String operation,
            String message
    ) {
        if (sink instanceof ManagedLogSink) {
            ((ManagedLogSink) sink).dispatchFromNative(
                    level,
                    errorCode,
                    detectorId,
                    resultId,
                    operation,
                    message
            );
        }
    }

    static void onLogSinkDestroyed(Object sink, long lifetimeToken) {
        if (sink instanceof ManagedLogSink) {
            ((ManagedLogSink) sink).onNativeSinkDestroyed(lifetimeToken);
        }
    }

    public static native long createDetector();
    static native long createDetectorWithOptions(long loggerHandle, int logFlags);
    public static native void releaseDetector(long nativeDetector);
    public static native long detectAndDecodePath(long nativeDetector, String path);
    public static native long detectAndDecodeData(long nativeDetector, byte[] data);
    public static native long detectAndDecodePixels(long nativeDetector, byte[] pixels, int format, int width, int height, int stride);
    public static native long detectAndDecodePixels(long nativeDetector, int[] pixels, int format, int width, int height, int stride);
    public static native long detectAndDecodePixels(long nativeDetector, ByteBuffer pixels, int format, int width, int height, int stride, int offset, int length);
    public static native long detectAndDecodePixelsRoi(long nativeDetector, byte[] pixels, int format, int width, int height, int stride, int x, int y, int regionWidth, int regionHeight);
    public static native long detectAndDecodePixelsRoi(long nativeDetector, int[] pixels, int format, int width, int height, int stride, int x, int y, int regionWidth, int regionHeight);
    public static native long detectAndDecodePixelsRoi(long nativeDetector, ByteBuffer pixels, int format, int width, int height, int stride, int offset, int length, int x, int y, int regionWidth, int regionHeight);
    public static native long detectAndDecodeBitmap(long nativeDetector, Bitmap bitmap);
    public static native long detectAndDecodeBitmapRoi(long nativeDetector, Bitmap bitmap, int x, int y, int regionWidth, int regionHeight);
    public static native boolean isNativeBitmapSupported();
    public static native void releaseResult(long nativeResult);
    public static native int getResultSize(long nativeResult);
    public static native String getResultText(long nativeResult, int index);
    public static native float[][] getResultPoints(long nativeResult, int index);
    public static native int getLastError();
    static native int createLogger(long[] outHandle);
    static native int releaseLogger(long loggerHandle);
    static native int addLogSink(long loggerHandle, Object sink, long lifetimeToken, int minLevel, long[] outSinkId);
    static native int removeLogSink(long loggerHandle, long sinkId);
    static native int setLogSinkLevel(long loggerHandle, long sinkId, int minLevel);
}
