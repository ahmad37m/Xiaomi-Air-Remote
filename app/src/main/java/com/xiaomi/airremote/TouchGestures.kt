package com.xiaomi.airremote

import android.content.Context

/**
 * Customizable touchpad gestures. Each can be switched off in
 * settings; defaults keep the pad exactly as before for a plain
 * one-finger drag/tap, and only add gestures that cannot fire by
 * accident during normal cursor movement:
 * - stationary long press -> Back
 * - two-finger tap -> Home
 * - two-finger vertical swipe -> volume
 */
object TouchGestures {
    const val KEY_LONG_PRESS_BACK = "gesture_long_press_back"
    const val KEY_TWO_FINGER_TAP_HOME = "gesture_two_finger_home"
    const val KEY_TWO_FINGER_VOLUME = "gesture_two_finger_volume"

    fun enabled(context: Context, key: String): Boolean =
        context.getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
            .getBoolean(key, true)

    fun setEnabled(context: Context, key: String, value: Boolean) {
        context.getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
            .edit().putBoolean(key, value).apply()
    }

    /** Volume steps for a two-finger swipe of [dyPx] pixels. */
    fun volumeSteps(dyPx: Float, stepPx: Float = 90f): Int {
        if (stepPx <= 0f) return 0
        // Swipe up raises the volume, down lowers it.
        return (-dyPx / stepPx).toInt()
    }
}
