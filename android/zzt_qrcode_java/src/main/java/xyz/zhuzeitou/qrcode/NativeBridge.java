package xyz.zhuzeitou.qrcode;

interface NativeBridge {
    long createDetector();
    void releaseDetector(long nativeDetector);
    long detectAndDecodePath(long nativeDetector, String path);
    long detectAndDecodeData(long nativeDetector, byte[] data);
    long detectAndDecodePixels(long nativeDetector, byte[] pixels, int format, int width, int height, int stride);
    long detectAndDecodePixels(long nativeDetector, int[] pixels, int format, int width, int height, int stride);
    void releaseResult(long nativeResult);
    int getResultSize(long nativeResult);
    String getResultText(long nativeResult, int index);
    float[][] getResultPoints(long nativeResult, int index);
    int getLastError();
    void log(LogLevel level, QrcodeResults.QrcodeErrorCode errorCode, String operation, String message);

    NativeBridge DEFAULT = new NativeBridge() {
        @Override
        public long createDetector() {
            return NativeLib.createDetector();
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
        public void log(LogLevel level, QrcodeResults.QrcodeErrorCode errorCode, String operation, String message) {
            QrcodeLog.logManaged(level, errorCode, operation, message);
        }
    };
}
