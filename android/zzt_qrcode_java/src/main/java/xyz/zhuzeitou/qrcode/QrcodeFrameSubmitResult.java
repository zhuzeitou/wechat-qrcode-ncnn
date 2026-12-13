package xyz.zhuzeitou.qrcode;

/**
 * Result of submitting a frame to a {@link QrcodeFrameProcessor}.
 * <p>
 * A frame is only ever accepted when this value is {@link #ACCEPTED}; on any other value the
 * processor does not own the frame and never invokes its {@code onRelease} callback.
 */
public enum QrcodeFrameSubmitResult {
    /** The frame was accepted and will be decoded. */
    ACCEPTED,
    /** The processor was busy and the configured strategy is {@link QrcodeFrameBackpressureStrategy#DROP_IF_BUSY}. */
    DROPPED_BUSY,
    /** The frame arrived before the configured {@code maxFps} interval elapsed. */
    DROPPED_THROTTLED,
    /** The processor or its borrowed detector was already closed. */
    DROPPED_CLOSED,
    /** The pixel buffer/arguments were invalid. */
    REJECTED_INVALID_ARGUMENT;

    /**
     * @return {@code true} only for {@link #ACCEPTED}.
     */
    public boolean isAccepted() {
        return this == ACCEPTED;
    }
}
