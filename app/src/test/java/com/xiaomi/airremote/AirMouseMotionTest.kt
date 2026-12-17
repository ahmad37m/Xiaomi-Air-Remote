package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AirMouseMotionTest {

    private class Recorder {
        val reports = mutableListOf<Pair<Int, Int>>()
        val motion = AirMouseMotion { dx, dy -> reports.add(dx to dy) }
        val totalX get() = reports.sumOf { it.first }
        val totalY get() = reports.sumOf { it.second }
    }

    @Test
    fun noJumpOnActivationOrCalibration() {
        val r = Recorder()
        r.motion.pixelsPerRadian = 1000f
        r.motion.onOrientation(0.5f, 0.2f, 0)
        assertTrue(r.reports.isEmpty())
        r.motion.onOrientation(0.51f, 0.2f, 20)
        val beforeCalibrate = r.reports.size
        r.motion.reset()
        r.motion.onOrientation(-0.4f, -0.3f, 40)
        assertEquals(beforeCalibrate, r.reports.size)
    }

    @Test
    fun noGlideAfterHandStopsAndTotalsMatchMovement() {
        val r = Recorder()
        r.motion.pixelsPerRadian = 500f
        var yaw = 0f
        var t = 0L
        r.motion.onOrientation(yaw, 0f, t)
        // Move 0.1 rad over 10 samples (slow, gain ~1).
        repeat(10) {
            yaw += 0.01f
            t += 20
            r.motion.onOrientation(yaw, 0f, t)
        }
        val movingReports = r.reports.size
        // Hand stops: at most one settling sample may emit, then silence.
        repeat(10) {
            t += 20
            r.motion.onOrientation(yaw, 0f, t)
        }
        assertTrue(r.reports.size <= movingReports + 1)
        // Total emitted approximates 0.1 rad * 500 = 50 units, plus the
        // gentle acceleration boost, minus dead zone/half-sample effects.
        assertTrue(abs(r.totalX - 50) <= 14)
        assertEquals(0, r.totalY)
    }

    @Test
    fun slowMovementFractionsAreNotLost() {
        val r = Recorder()
        r.motion.pixelsPerRadian = 1000f
        var yaw = 0f
        var t = 0L
        r.motion.onOrientation(yaw, 0f, t)
        // 0.001 rad/sample = 1 unit/sample before dead zone; over 50
        // samples the cursor must still travel a clear distance.
        repeat(50) {
            yaw += 0.001f
            t += 20
            r.motion.onOrientation(yaw, 0f, t)
        }
        t += 20
        r.motion.onOrientation(yaw, 0f, t)
        assertTrue(r.totalX >= 25)
    }

    @Test
    fun tremorInsideDeadZoneEmitsNothing() {
        val r = Recorder()
        r.motion.pixelsPerRadian = 1000f
        var t = 0L
        r.motion.onOrientation(0f, 0f, t)
        repeat(20) { i ->
            t += 20
            val jitter = if (i % 2 == 0) 0.0002f else -0.0002f
            r.motion.onOrientation(jitter, jitter, t)
        }
        assertTrue(r.reports.isEmpty())
    }

    @Test
    fun largeMovementSplitsIntoBoundedReports() {
        val r = Recorder()
        r.motion.pixelsPerRadian = 1000f
        r.motion.onOrientation(0f, 0f, 0)
        // One fast 0.6 rad swing.
        r.motion.onOrientation(0.6f, 0f, 20)
        r.motion.onOrientation(0.6f, 0f, 40)
        r.motion.flush(60)
        r.motion.flush(80)
        assertTrue(r.reports.isNotEmpty())
        assertTrue(r.reports.all { it.first in -127..127 && it.second in -127..127 })
        assertTrue(r.totalX > 400)
    }

    @Test
    fun pitchUpMovesCursorUp() {
        val r = Recorder()
        r.motion.pixelsPerRadian = 1000f
        r.motion.onOrientation(0f, 0f, 0)
        r.motion.onOrientation(0f, 0.05f, 20)
        r.motion.onOrientation(0f, 0.05f, 40)
        assertTrue(r.totalY < 0)
    }
}
