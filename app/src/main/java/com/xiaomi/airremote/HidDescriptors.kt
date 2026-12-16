package com.xiaomi.airremote

/**
 * HID report descriptors.
 *
 * Report IDs are stable across both modes so the rest of the app does not
 * change: 1 = mouse (full mode only), 2 = keyboard, 3 = consumer control.
 */
object HidDescriptors {

    private val mouseCollection = byteArrayOf(
        0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01,
        0x85.toByte(), 0x01, 0x09, 0x01, 0xA1.toByte(), 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03,
        0x15, 0x00, 0x25, 0x01, 0x95.toByte(), 0x03,
        0x75, 0x01, 0x81.toByte(), 0x02,
        0x95.toByte(), 0x01, 0x75, 0x05, 0x81.toByte(), 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
        0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08,
        0x95.toByte(), 0x03, 0x81.toByte(), 0x06,
        0x05, 0x0C, 0x0A, 0x38, 0x02,
        0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08,
        0x95.toByte(), 0x01, 0x81.toByte(), 0x06,
        0xC0.toByte(), 0xC0.toByte()
    )

    private val keyboardCollection = byteArrayOf(
        0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01,
        0x85.toByte(), 0x02, 0x05, 0x07,
        0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(),
        0x15, 0x00, 0x25, 0x01, 0x75, 0x01,
        0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
        0x95.toByte(), 0x01, 0x75, 0x08, 0x81.toByte(), 0x01,
        0x95.toByte(), 0x06, 0x75, 0x08, 0x15, 0x00,
        0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65,
        0x81.toByte(), 0x00, 0xC0.toByte()
    )

    private val consumerCollection = byteArrayOf(
        0x05, 0x0C, 0x09, 0x01, 0xA1.toByte(), 0x01,
        0x85.toByte(), 0x03, 0x15, 0x00, 0x26,
        0xFF.toByte(), 0x03, 0x19, 0x00, 0x2A,
        0xFF.toByte(), 0x03, 0x75, 0x10,
        0x95.toByte(), 0x01, 0x81.toByte(), 0x00, 0xC0.toByte()
    )

    /** Normal mode: mouse + keyboard + consumer control. */
    fun fullDescriptor(): ByteArray =
        mouseCollection + keyboardCollection + consumerCollection

    /**
     * Shahid mode: keyboard + consumer control only, with no mouse
     * collection at all, for apps that misbehave when a HID mouse /
     * pointer is present.
     */
    fun keyboardConsumerDescriptor(): ByteArray =
        keyboardCollection + consumerCollection
}

/** Pure conversions for the Air Mouse sensitivity slider (unit-testable). */
object AirMouseSensitivity {
    const val MIN = 200f
    const val MAX = 1600f
    const val DEFAULT = 1000f
    const val SLIDER_MAX = 1400

    fun clamp(value: Float): Float = value.coerceIn(MIN, MAX)

    fun progressToSensitivity(progress: Int): Float =
        clamp(MIN + progress.coerceIn(0, SLIDER_MAX).toFloat())

    fun sensitivityToProgress(value: Float): Int =
        (clamp(value) - MIN).toInt().coerceIn(0, SLIDER_MAX)
}

/** True for Shahid TV packages (e.g. net.mbc.shahidTV, net.mbc.shahid). */
fun isShahidPackage(packageName: String): Boolean =
    packageName.contains("shahid", ignoreCase = true)
