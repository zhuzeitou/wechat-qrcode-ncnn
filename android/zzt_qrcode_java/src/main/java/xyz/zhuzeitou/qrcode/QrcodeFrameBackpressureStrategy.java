package xyz.zhuzeitou.qrcode;

/**
 * Backpressure policy applied by {@link QrcodeFrameProcessor} when a frame is submitted while
 * another frame is still queued or being decoded.
 */
public enum QrcodeFrameBackpressureStrategy {
    /**
     * Reject new frames while the processor is busy. Use this for latency-sensitive pipelines
     * that prefer fresh camera frames over queued work.
     */
    DROP_IF_BUSY,

    /**
     * Accept the newest frame and replace any pending (not yet decoding) frame. The replaced
     * frame is released immediately via its {@code onRelease} callback.
     */
    KEEP_LATEST
}
