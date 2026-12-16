package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlModeTest {

    @Test
    fun `air mode is restored on re-entry`() {
        assertEquals(
            ControlMode.AIR,
            ControlModeStore.restore("AIR", shahidMode = false)
        )
    }

    @Test
    fun `touch and nav modes are restored too`() {
        assertEquals(
            ControlMode.TOUCH,
            ControlModeStore.restore("TOUCH", shahidMode = false)
        )
        assertEquals(
            ControlMode.NAV,
            ControlModeStore.restore("NAV", shahidMode = false)
        )
    }

    @Test
    fun `missing or corrupt value falls back to touch`() {
        assertEquals(
            ControlMode.TOUCH,
            ControlModeStore.restore(null, shahidMode = false)
        )
        assertEquals(
            ControlMode.TOUCH,
            ControlModeStore.restore("bogus", shahidMode = false)
        )
    }

    @Test
    fun `shahid mode always restores to nav`() {
        assertEquals(
            ControlMode.NAV,
            ControlModeStore.restore("AIR", shahidMode = true)
        )
    }

    @Test
    fun `stopping the sensor keeps air mode`() {
        assertEquals(
            ControlMode.AIR,
            ControlModeStore.modeAfterSensorStop(ControlMode.AIR)
        )
    }

    @Test
    fun `air sensor restarts on resume only when connected`() {
        assertTrue(
            ControlModeStore.shouldStartAirOnResume(
                ControlMode.AIR, shahidMode = false,
                hidConnected = true, airAlreadyRunning = false
            )
        )
        assertFalse(
            ControlModeStore.shouldStartAirOnResume(
                ControlMode.AIR, shahidMode = false,
                hidConnected = false, airAlreadyRunning = false
            )
        )
        assertFalse(
            ControlModeStore.shouldStartAirOnResume(
                ControlMode.TOUCH, shahidMode = false,
                hidConnected = true, airAlreadyRunning = false
            )
        )
        assertFalse(
            ControlModeStore.shouldStartAirOnResume(
                ControlMode.AIR, shahidMode = true,
                hidConnected = true, airAlreadyRunning = false
            )
        )
    }
}
