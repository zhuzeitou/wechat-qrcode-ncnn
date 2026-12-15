package xyz.zhuzeitou.qrcode

/**
 * Rectangular region of interest in top-left full-image pixel coordinates.
 *
 * The region covers pixels `[x, x + width) x [y, y + height)` of the parent image. Regions are
 * validated strictly: every coordinate must be non-negative, dimensions must be positive, and the
 * region must lie completely inside the parent image. Invalid regions are rejected instead of
 * being clamped.
 *
 * @property x Left edge in full-image pixels.
 * @property y Top edge in full-image pixels.
 * @property width Region width in pixels.
 * @property height Region height in pixels.
 */
data class QrcodeRegion(val x: Int, val y: Int, val width: Int, val height: Int) {
    internal fun fits(imageWidth: Int, imageHeight: Int): Boolean =
        x >= 0 && y >= 0 && width > 0 && height > 0 &&
            x <= imageWidth && y <= imageHeight &&
            width <= imageWidth - x && height <= imageHeight - y
}
