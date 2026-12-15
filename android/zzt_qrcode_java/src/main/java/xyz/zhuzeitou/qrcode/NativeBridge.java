package xyz.zhuzeitou.qrcode;

import android.graphics.Bitmap;

import java.nio.ByteBuffer;

interface NativeBridge {
    long createDetector();
    long createDetectorWithOptions(long loggerHandle, int logFlags);
    void releaseDetector(long nativeDetector);
    long detectAndDecodePath(long nativeDetector, String path);
    long detectAndDecodeData(long nativeDetector, byte[] data);
    long detectAndDecodePixels(long nativeDetector, byte[] pixels, int format, int width, int height, int stride);
    long detectAndDecodePixels(long nativeDetector, int[] pixels, int format, int width, int height, int stride);
    long detectAndDecodePixels(long nativeDetector, ByteBuffer pixels, int format, int width, int height, int stride, int offset, int length);
    long detectAndDecodePixelsRoi(long nativeDetector, byte[] pixels, int format, int width, int height, int stride, int x, int y, int regionWidth, int regionHeight);
    long detectAndDecodePixelsRoi(long nativeDetector, int[] pixels, int format, int width, int height, int stride, int x, int y, int regionWidth, int regionHeight);
    long detectAndDecodePixelsRoi(long nativeDetector, ByteBuffer pixels, int format, int width, int height, int stride, int offset, int length, int x, int y, int regionWidth, int regionHeight);
    long detectAndDecodeBitmap(long nativeDetector, Bitmap bitmap);
    long detectAndDecodeBitmapRoi(long nativeDetector, Bitmap bitmap, int x, int y, int regionWidth, int regionHeight);
    boolean isNativeBitmapSupported();
    void releaseResult(long nativeResult);
    int getResultSize(long nativeResult);
    String getResultText(long nativeResult, int index);
    float[][] getResultPoints(long nativeResult, int index);
    int getLastError();
    int createLogger(long[] outHandle);
    int releaseLogger(long loggerHandle);
    int addLogSink(long loggerHandle, Object sink, long lifetimeToken, int minLevel, long[] outSinkId);
    int removeLogSink(long loggerHandle, long sinkId);
    int setLogSinkLevel(long loggerHandle, long sinkId, int minLevel);
    void log(LogLevel level, QrcodeResults.QrcodeErrorCode errorCode, String operation, String message);

    NativeBridge DEFAULT = new NativeBridge() {
        @Override
        public long createDetector() {
            return NativeLib.createDetector();
        }

        @Override
        public long createDetectorWithOptions(long loggerHandle, int logFlags) {
            return NativeLib.createDetectorWithOptions(loggerHandle, logFlags);
        }

        @Override
        public void releaseDetector(long nativeDetector) {
            NativeLib.releaseDetector(nativeDetector);
        }

        @Override
        public long detectAndDecodePath(long nativeDetector, String path) {
            return NativeLib.detectAndDecodePath(nativeDetector, path);
        }

        @Override
        public long detectAndDecodeData(long nativeDetector, byte[] data) {
            return NativeLib.detectAndDecodeData(nativeDetector, data);
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, byte[] pixels, int format, int width, int height, int stride) {
            return NativeLib.detectAndDecodePixels(nativeDetector, pixels, format, width, height, stride);
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, int[] pixels, int format, int width, int height, int stride) {
            return NativeLib.detectAndDecodePixels(nativeDetector, pixels, format, width, height, stride);
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, ByteBuffer pixels, int format, int width, int height, int stride, int offset, int length) {
            return NativeLib.detectAndDecodePixels(nativeDetector, pixels, format, width, height, stride, offset, length);
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, byte[] pixels, int format, int width, int height, int stride, int x, int y, int regionWidth, int regionHeight) {
            return NativeLib.detectAndDecodePixelsRoi(nativeDetector, pixels, format, width, height, stride, x, y, regionWidth, regionHeight);
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, int[] pixels, int format, int width, int height, int stride, int x, int y, int regionWidth, int regionHeight) {
            return NativeLib.detectAndDecodePixelsRoi(nativeDetector, pixels, format, width, height, stride, x, y, regionWidth, regionHeight);
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, ByteBuffer pixels, int format, int width, int height, int stride, int offset, int length, int x, int y, int regionWidth, int regionHeight) {
            return NativeLib.detectAndDecodePixelsRoi(nativeDetector, pixels, format, width, height, stride, offset, length, x, y, regionWidth, regionHeight);
        }

        @Override
        public long detectAndDecodeBitmap(long nativeDetector, Bitmap bitmap) {
            return NativeLib.detectAndDecodeBitmap(nativeDetector, bitmap);
        }

        @Override
        public long detectAndDecodeBitmapRoi(long nativeDetector, Bitmap bitmap, int x, int y, int regionWidth, int regionHeight) {
            return NativeLib.detectAndDecodeBitmapRoi(nativeDetector, bitmap, x, y, regionWidth, regionHeight);
        }

        @Override
        public boolean isNativeBitmapSupported() {
            return NativeLib.isNativeBitmapSupported();
        }

        @Override
        public void releaseResult(long nativeResult) {
            NativeLib.releaseResult(nativeResult);
        }

        @Override
        public int getResultSize(long nativeResult) {
            return NativeLib.getResultSize(nativeResult);
        }

        @Override
        public String getResultText(long nativeResult, int index) {
            return NativeLib.getResultText(nativeResult, index);
        }

        @Override
        public float[][] getResultPoints(long nativeResult, int index) {
            return NativeLib.getResultPoints(nativeResult, index);
        }

        @Override
        public int getLastError() {
            return NativeLib.getLastError();
        }

        @Override
        public int createLogger(long[] outHandle) {
            return NativeLib.createLogger(outHandle);
        }

        @Override
        public int releaseLogger(long loggerHandle) {
            return NativeLib.releaseLogger(loggerHandle);
        }

        @Override
        public int addLogSink(long loggerHandle, Object sink, long lifetimeToken, int minLevel, long[] outSinkId) {
            return NativeLib.addLogSink(loggerHandle, sink, lifetimeToken, minLevel, outSinkId);
        }

        @Override
        public int removeLogSink(long loggerHandle, long sinkId) {
            return NativeLib.removeLogSink(loggerHandle, sinkId);
        }

        @Override
        public int setLogSinkLevel(long loggerHandle, long sinkId, int minLevel) {
            return NativeLib.setLogSinkLevel(loggerHandle, sinkId, minLevel);
        }

        @Override
        public void log(LogLevel level, QrcodeResults.QrcodeErrorCode errorCode, String operation, String message) {
            QrcodeLog.logManaged(level, errorCode, operation, message);
        }
    };
}
