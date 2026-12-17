package com.xiaomi.airremote

/**
 * HID mouse movement is relative, so resetting the air-mouse reference
 * alone never moves the cursor to screen center. Calibration therefore
 * drives the cursor into the top-left corner (overshoot is clamped by
 * the TV) and then moves right/down by half the screen size.
 */
object CenterCalibration {

    /** Overshoot large enough to reach the corner from anywhere. */
    const val CORNER_OVERSHOOT = 6000

    fun steps(screenWidth: Int, screenHeight: Int): List<Pair<Int, Int>> {
        val width = if (screenWidth > 0) screenWidth else 1920
        val height = if (screenHeight > 0) screenHeight else 1080
        return listOf(
            -CORNER_OVERSHOOT to -CORNER_OVERSHOOT,
            width / 2 to height / 2
        )
    }
}
