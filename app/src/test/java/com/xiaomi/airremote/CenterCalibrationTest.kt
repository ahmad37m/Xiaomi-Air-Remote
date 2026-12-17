package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Test

class CenterCalibrationTest {

    @Test
    fun cornerThenHalfScreen() {
        val steps = CenterCalibration.steps(1920, 1080)
        assertEquals(-6000 to -6000, steps[0])
        assertEquals(960 to 540, steps[1])
    }

    @Test
    fun unknownSizeFallsBackToFullHd() {
        assertEquals(960 to 540, CenterCalibration.steps(0, 0)[1])
        assertEquals(1920 to 1080, CenterCalibration.steps(3840, 2160)[1])
    }
}
