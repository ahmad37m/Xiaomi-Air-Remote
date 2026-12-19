package com.xiaomi.airremote

/** The three control surfaces: touchpad, D-pad navigation, air mouse. */
enum class ControlMode { TOUCH, NAV, AIR }

/**
 * Pure save/restore logic for the last chosen control mode.
 *
 * the user reported that leaving and returning kept touch/nav but lost
 * air: stopping the air sensor on pause also switched the mode back
 * to touch. The mode itself must survive; only the sensor stops.
 */
object ControlModeStore {

    /** Mode to show on (re)entry, given the persisted value. */
    fun restore(saved: String?, shahidMode: Boolean): ControlMode {
        if (shahidMode) return ControlMode.NAV
        return runCatching { ControlMode.valueOf(saved ?: "") }
            .getOrDefault(ControlMode.TOUCH)
    }

    /** Whether the air sensor should (re)start when the app resumes. */
    fun shouldStartAirOnResume(
        mode: ControlMode,
        shahidMode: Boolean,
        hidConnected: Boolean,
        airAlreadyRunning: Boolean
    ): Boolean =
        mode == ControlMode.AIR && !shahidMode &&
            hidConnected && !airAlreadyRunning

    /**
     * Stopping the air sensor (pause, disconnect) never changes the
     * chosen mode; only an explicit mode switch does.
     */
    fun modeAfterSensorStop(current: ControlMode): ControlMode = current
}
