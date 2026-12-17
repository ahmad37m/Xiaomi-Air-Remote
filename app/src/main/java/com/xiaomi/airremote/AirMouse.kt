package com.xiaomi.airremote

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Magic-Remote-like pointing: aim the top of the phone at the TV and move
 * the hand to move the cursor. Converts phone orientation into relative
 * mouse movement via [AirMouseMotion].
 *
 * GAME_ROTATION_VECTOR is preferred; ROTATION_VECTOR is used as a fallback.
 * Movement is emitted only while [active] is true. Activating or
 * calibrating establishes a fresh orientation reference with no jump.
 * Sensor drift and accuracy depend on the device hardware and environment.
 */
class AirMouse(
    private val sensorManager: SensorManager,
    onMove: (dx: Int, dy: Int) -> Unit
) : SensorEventListener {

    /** REMOTE: الحافة العلوية للهاتف نحو التلفاز. CAMERA: ظهر الهاتف نحو التلفاز. */
    enum class Grip { REMOTE, CAMERA }

    private val motion = AirMouseMotion(onMove)

    /** وحدات HID لكل راديان. زِد الرقم ليتحرك المؤشر أسرع. */
    var pixelsPerRadian: Float
        get() = motion.pixelsPerRadian
        set(value) {
            motion.pixelsPerRadian = value
        }

    @Volatile
    var grip = Grip.REMOTE

    /** المؤشر لا يتحرك إلا عندما تكون true. عند تفعيلها تبدأ الحركة من الوضع الحالي بدون قفزة. */
    var active = false
        set(value) {
            if (value != field) motion.reset()
            field = value
        }

    private val rotation = FloatArray(9)
    private var running = false

    fun isAvailable(): Boolean = findSensor() != null

    fun start(): Boolean {
        if (running) return true
        val sensor = findSensor() ?: return false
        motion.reset()
        running = sensorManager.registerListener(
            this, sensor, SensorManager.SENSOR_DELAY_GAME
        )
        return running
    }

    fun stop() {
        active = false
        if (running) {
            sensorManager.unregisterListener(this)
            running = false
        }
        motion.reset()
    }

    /** Re-anchors the pointing reference immediately, with no cursor jump. */
    fun calibrate() {
        motion.reset()
    }

    private fun findSensor(): Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        if (!active) return
        SensorManager.getRotationMatrixFromVector(rotation, event.values)

        // اتجاه التصويب في إحداثيات العالم: x شرق، y شمال، z أعلى
        val fx: Float
        val fy: Float
        val fz: Float
        if (grip == Grip.REMOTE) {
            fx = rotation[1]; fy = rotation[4]; fz = rotation[7]      // محور y للهاتف
        } else {
            fx = -rotation[2]; fy = -rotation[5]; fz = -rotation[8]   // عكس محور z للهاتف
        }

        // عند التصويب شبه العمودي لا معنى للاتجاه الأفقي
        val horizontal = hypot(fx, fy)
        if (horizontal < 0.2f) {
            motion.reset()
            return
        }

        val yaw = atan2(fx, fy)                // يزيد عند الدوران يمينًا
        val pitch = atan2(fz, horizontal)      // يزيد عند الرفع للأعلى
        motion.onOrientation(yaw, pitch, SystemClock.uptimeMillis())
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
