package xyz.zhuzeitou.qrcode;

import java.util.Objects;

/**
 * Region of interest (ROI) for QR code detection.
 * <p>
 * Coordinates are in top-left full-image pixels: {@code [x, x + width) x [y, y + height)}.
 * Regions are validated against the image bounds by the detector and are never clamped.
 */
public final class QrcodeRegion {
    /** Left coordinate in full-image pixels. */
    public final int x;
    /** Top coordinate in full-image pixels. */
    public final int y;
    /** Region width in pixels. */
    public final int width;
    /** Region height in pixels. */
    public final int height;

    /**
     * Creates a region of interest.
     *
     * @param x      Left coordinate in full-image pixels.
     * @param y      Top coordinate in full-image pixels.
     * @param width  Region width in pixels.
     * @param height Region height in pixels.
     */
    public QrcodeRegion(int x, int y, int width, int height) {
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
    }

    public int getX() {
        return x;
    }

    public int getY() {
        return y;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    /**
     * Checks whether this region is strictly contained within the given image bounds.
     */
    boolean fits(int imageWidth, int imageHeight) {
        if (imageWidth <= 0 || imageHeight <= 0) {
            return false;
        }
        return x >= 0 && y >= 0 && width > 0 && height > 0
                && x <= imageWidth && y <= imageHeight
                && width <= imageWidth - x && height <= imageHeight - y;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof QrcodeRegion)) {
            return false;
        }
        QrcodeRegion that = (QrcodeRegion) other;
        return x == that.x && y == that.y && width == that.width && height == that.height;
    }

    @Override
    public int hashCode() {
        return Objects.hash(x, y, width, height);
    }

    @Override
    public String toString() {
        return "QrcodeRegion{" + "x=" + x + ", y=" + y + ", width=" + width + ", height=" + height + '}';
    }
}
