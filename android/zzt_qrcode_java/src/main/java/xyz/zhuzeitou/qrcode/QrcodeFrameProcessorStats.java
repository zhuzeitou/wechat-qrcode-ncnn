package xyz.zhuzeitou.qrcode;

/**
 * Immutable snapshot of a {@link QrcodeFrameProcessor}'s counters.
 * <p>
 * Counters are monotonic within one processor instance. {@code submittedFrames} counts every
 * submission, including dropped frames and frames rejected with
 * {@link QrcodeFrameSubmitResult#REJECTED_INVALID_ARGUMENT}; rejected frames are reflected only in
 * {@code submittedFrames} and are not counted as dropped.
 */
public final class QrcodeFrameProcessorStats {
    private final long submittedFrames;
    private final long acceptedFrames;
    private final long processedFrames;
    private final long droppedFrames;
    private final long replacedFrames;
    private final long failedFrames;
    private final long lastProcessingDurationNanos;

    QrcodeFrameProcessorStats(
            long submittedFrames,
            long acceptedFrames,
            long processedFrames,
            long droppedFrames,
            long replacedFrames,
            long failedFrames,
            long lastProcessingDurationNanos
    ) {
        this.submittedFrames = submittedFrames;
        this.acceptedFrames = acceptedFrames;
        this.processedFrames = processedFrames;
        this.droppedFrames = droppedFrames;
        this.replacedFrames = replacedFrames;
        this.failedFrames = failedFrames;
        this.lastProcessingDurationNanos = lastProcessingDurationNanos;
    }

    /** @return total frames submitted, including rejected and dropped frames. */
    public long getSubmittedFrames() {
        return submittedFrames;
    }

    /** @return frames accepted for decoding. */
    public long getAcceptedFrames() {
        return acceptedFrames;
    }

    /** @return frames whose decode completed and whose result was eligible for delivery. */
    public long getProcessedFrames() {
        return processedFrames;
    }

    /** @return frames dropped due to backpressure, throttling, or a closed processor/detector. */
    public long getDroppedFrames() {
        return droppedFrames;
    }

    /** @return pending frames replaced by a newer frame under {@link QrcodeFrameBackpressureStrategy#KEEP_LATEST}. */
    public long getReplacedFrames() {
        return replacedFrames;
    }

    /** @return processed frames whose result reported a non-{@code OK} error code. */
    public long getFailedFrames() {
        return failedFrames;
    }

    /** @return wall time of the most recent decode in nanoseconds, or {@code 0} if none yet. */
    public long getLastProcessingDurationNanos() {
        return lastProcessingDurationNanos;
    }

    /** @return {@link #getLastProcessingDurationNanos()} converted to milliseconds. */
    public double getLastProcessingDurationMs() {
        return lastProcessingDurationNanos / 1_000_000.0;
    }

    @Override
    public String toString() {
        return "QrcodeFrameProcessorStats{" +
                "submittedFrames=" + submittedFrames +
                ", acceptedFrames=" + acceptedFrames +
                ", processedFrames=" + processedFrames +
                ", droppedFrames=" + droppedFrames +
                ", replacedFrames=" + replacedFrames +
                ", failedFrames=" + failedFrames +
                ", lastProcessingDurationNanos=" + lastProcessingDurationNanos +
                '}';
    }
}
