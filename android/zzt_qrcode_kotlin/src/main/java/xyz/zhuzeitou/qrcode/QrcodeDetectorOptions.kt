package xyz.zhuzeitou.qrcode

/**
 * Immutable options for configuring a [QrcodeDetector] instance.
 *
 * @property logger Optional caller-owned logger receiving events from this detector.
 * @property propagateToRuntime When `true` and [logger] is non-null, events also propagate to [QrcodeLog].
 */
data class QrcodeDetectorOptions @JvmOverloads constructor(
    val logger: QrcodeLogger? = null,
    val propagateToRuntime: Boolean = false
)
