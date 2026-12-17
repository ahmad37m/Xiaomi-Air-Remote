package com.xiaomi.airremote

/**
 * Estimated TV cursor position as a screen fraction, kept in sync with
 * the relative HID movement actually sent to the TV.
 *
 * HID movement is relative and the TV clamps the real cursor at the
 * screen edges, so this tracker does the same: pushing past an edge
 * snaps the estimate exactly to that edge (re-syncing it with the real
 * cursor), and calibration re-centers it. Movement that was never sent
 * (HID disconnected) must not be tracked, or the estimate drifts away
 * from the visible cursor and companion taps land elsewhere.
 */
class CursorTracker(
    var screenWidth: Int = 1920,
    var screenHeight: Int = 1080
) {
    var xFraction: Float = 0.5f
        private set
    var yFraction: Float = 0.5f
        private set

    /** True after calibration or an edge snap, when estimate == real. */
    var synced: Boolean = false
        private set

    fun onMovementSent(dx: Int, dy: Int) {
        val width = if (screenWidth > 0) screenWidth else 1920
        val height = if (screenHeight > 0) screenHeight else 1080
        val rawX = xFraction + dx.toFloat() / width
        val rawY = yFraction + dy.toFloat() / height
        xFraction = rawX.coerceIn(0f, 1f)
        yFraction = rawY.coerceIn(0f, 1f)
        // Overshooting an edge means the TV clamped the real cursor
        // there too: the estimate is exactly re-synced on that axis.
        if (rawX <= 0f || rawX >= 1f || rawY <= 0f || rawY >= 1f) {
            synced = true
        }
    }

    fun onCalibratedCenter() {
        xFraction = 0.5f
        yFraction = 0.5f
        synced = true
    }

    fun onScreenSize(width: Int, height: Int) {
        if (width > 0) screenWidth = width
        if (height > 0) screenHeight = height
    }

    /** Precise tap payload: thousandths of the screen, no truncation. */
    fun tapText(): String =
        "${(xFraction * 1000).toInt()},${(yFraction * 1000).toInt()}"
}
