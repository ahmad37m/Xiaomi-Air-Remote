package com.xiaomi.airremote

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure air-mouse motion processing: orientation deltas in, HID mouse
 * reports out. No Android dependencies, so it is unit-testable.
 *
 * Design goals (Magic-Remote-like pointing):
 * - No jump on activation: the first sample only sets the reference.
 * - No glide after the hand stops: there is no EMA tail; a two-sample
 *   average is fully compensated, so emitted totals match hand movement
 *   and output stops within one sample of the hand stopping.
 * - Hand tremor dead zone, gentle acceleration for fast swings, and
 *   fractional carry so slow precise movements are not lost.
 * - Report coalescing: at most one emit window every [MIN_EMIT_MS],
 *   large movements split into -127..127 reports with the remainder
 *   kept pending instead of dropped.
 */
class AirMouseMotion(
    private val onReport: (dx: Int, dy: Int) -> Unit
) {
    var pixelsPerRadian: Float = AirMouseSensitivity.DEFAULT

    private var hasReference = false
    private var prevYaw = 0f
    private var prevPitch = 0f
    private var prevRawX = 0f
    private var prevRawY = 0f
    private var pendingX = 0f
    private var pendingY = 0f
    private var lastSampleMs = 0L
    private var lastEmitMs = 0L

    /** Drops the reference and all pending motion; next sample re-anchors. */
    fun reset() {
        hasReference = false
        prevRawX = 0f
        prevRawY = 0f
        pendingX = 0f
        pendingY = 0f
        lastEmitMs = 0L
    }

    /**
     * Feeds one orientation sample. [yaw]/[pitch] are absolute pointing
     * angles in radians; [nowMs] is a monotonic timestamp.
     */
    fun onOrientation(yaw: Float, pitch: Float, nowMs: Long) {
        if (!hasReference) {
            prevYaw = yaw
            prevPitch = pitch
            lastSampleMs = nowMs
            hasReference = true
            return
        }
        var dYaw = yaw - prevYaw
        if (dYaw > PI_F) dYaw -= TWO_PI_F else if (dYaw < -PI_F) dYaw += TWO_PI_F
        val dPitch = pitch - prevPitch
        prevYaw = yaw
        prevPitch = pitch

        val dtSeconds = ((nowMs - lastSampleMs).coerceIn(1L, 200L)) / 1000f
        lastSampleMs = nowMs

        val rawX = softDead(dYaw) * pixelsPerRadian
        val rawY = softDead(-dPitch) * pixelsPerRadian

        // Gentle acceleration: slow = precise (gain ~1), fast swings get
        // up to ~1.9x so the cursor crosses the TV without wrist strain.
        val speed = hypot(rawX, rawY) / dtSeconds // HID units per second
        val gain = 1f + 0.9f * (speed / (speed + ACCEL_KNEE))

        // Two-sample average with full compensation: emit the average of
        // this and the previous raw delta; the other half of the current
        // delta is emitted with the next sample, so totals are conserved
        // and stopping the hand ends output after one sample.
        val outX = (rawX * gain + prevRawX) / 2f
        val outY = (rawY * gain + prevRawY) / 2f
        prevRawX = rawX * gain
        prevRawY = rawY * gain

        pendingX += outX
        pendingY += outY
        emitPending(nowMs, force = false)
    }

    /** Emits any pending integer motion immediately (e.g. before a click). */
    fun flush(nowMs: Long) = emitPending(nowMs, force = true)

    private fun emitPending(nowMs: Long, force: Boolean) {
        if (!force && nowMs - lastEmitMs < MIN_EMIT_MS &&
            abs(pendingX) < LARGE_PENDING && abs(pendingY) < LARGE_PENDING
        ) {
            return
        }
        var ix = pendingX.toInt()
        var iy = pendingY.toInt()
        if (ix == 0 && iy == 0) return
        pendingX -= ix
        pendingY -= iy
        lastEmitMs = nowMs
        var reports = 0
        while ((ix != 0 || iy != 0) && reports < MAX_REPORTS_PER_EMIT) {
            val sx = ix.coerceIn(-127, 127)
            val sy = iy.coerceIn(-127, 127)
            onReport(sx, sy)
            ix -= sx
            iy -= sy
            reports++
        }
        // Keep any remainder for the next window instead of dropping it.
        pendingX += ix
        pendingY += iy
    }

    private fun softDead(v: Float): Float = when {
        v > DEAD_ZONE -> v - DEAD_ZONE
        v < -DEAD_ZONE -> v + DEAD_ZONE
        else -> 0f
    }

    companion object {
        private val PI_F = Math.PI.toFloat()
        private val TWO_PI_F = (2 * Math.PI).toFloat()

        /** Radians per sample ignored as tremor (~0.02 degrees). */
        const val DEAD_ZONE = 0.00035f

        /** HID units/second where acceleration reaches half its boost. */
        const val ACCEL_KNEE = 900f

        /** Minimum spacing between emit windows (Bluetooth friendly). */
        const val MIN_EMIT_MS = 14L

        /** Pending motion that bypasses the emit spacing. */
        const val LARGE_PENDING = 90f

        const val MAX_REPORTS_PER_EMIT = 4
    }
}
