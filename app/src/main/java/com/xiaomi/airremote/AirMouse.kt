package com.xiaomi.airremote

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Air Mouse جديد: يحوّل دوران الهاتف إلى حركة مؤشر نسبية (dx, dy) ترسلها عبر Bluetooth HID.
 *
 * - يستخدم GAME_ROTATION_VECTOR (جيروسكوب + مقياس تسارع، بدون مغناطيس) فلا تحدث قفزات قرب السماعات أو التلفاز.
 *   وإن لم يتوفر يرجع إلى ROTATION_VECTOR.
 * - يرسل فرق الزاوية بين قراءتين فقط، لذلك لا يحتاج معايرة ولا إعادة تمركز ولا يتراكم فيه انحراف.
 * - المؤشر يتحرك فقط عندما تكون [active] = true (دائمًا، أو أثناء ضغط زر).
 *
 * الربط في MainActivity (انظر الشرح في آخر الملف).
 */
class AirMouse(
    private val sensorManager: SensorManager,
    private val onMove: (dx: Int, dy: Int) -> Unit
) : SensorEventListener {

    /** REMOTE: الحافة العلوية للهاتف نحو التلفاز. CAMERA: ظهر الهاتف نحو التلفاز. */
    enum class Grip { REMOTE, CAMERA }

    /** وحدات HID لكل راديان. زِد الرقم ليتحرك المؤشر أسرع. */
    @Volatile
    var pixelsPerRadian = 1500f

    @Volatile
    var grip = Grip.REMOTE

    /** المؤشر لا يتحرك إلا عندما تكون true. عند تفعيلها تبدأ الحركة من الوضع الحالي بدون قفزة. */
    var active = false
        set(value) {
            if (value != field) resetMotion()
            field = value
        }

    private val rotation = FloatArray(9)
    private var running = false
    private var hasPrev = false
    private var prevYaw = 0f
    private var prevPitch = 0f
    private var smoothX = 0f
    private var smoothY = 0f
    private var carryX = 0f
    private var carryY = 0f

    fun isAvailable(): Boolean = findSensor() != null

    fun start(): Boolean {
        if (running) return true
        val sensor = findSensor() ?: return false
        resetMotion()
        running = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        return running
    }

    fun stop() {
        active = false
        if (running) {
            sensorManager.unregisterListener(this)
            running = false
        }
        resetMotion()
    }

    /** يمسح المرجع السابق وبقايا التنعيم والكسور حتى لا تظهر حركة قديمة عند الاستئناف. */
    private fun resetMotion() {
        hasPrev = false
        smoothX = 0f
        smoothY = 0f
        carryX = 0f
        carryY = 0f
    }

    private fun findSensor(): Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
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
            resetMotion()
            return
        }

        val yaw = atan2(fx, fy)                // يزيد عند الدوران يمينًا
        val pitch = atan2(fz, horizontal)      // يزيد عند الرفع للأعلى

        if (!active) {
            hasPrev = false
            return
        }
        if (!hasPrev) {
            prevYaw = yaw
            prevPitch = pitch
            hasPrev = true
            return
        }

        var dYaw = yaw - prevYaw
        if (dYaw > PI_F) dYaw -= TWO_PI_F else if (dYaw < -PI_F) dYaw += TWO_PI_F
        val dPitch = pitch - prevPitch
        prevYaw = yaw
        prevPitch = pitch

        // منطقة ميتة ناعمة تلغي ارتعاش اليد والحسّاس
        val rawX = softDead(dYaw) * pixelsPerRadian
        val rawY = softDead(-dPitch) * pixelsPerRadian

        // تنعيم خفيف مع الحفاظ على مجموع الحركة
        smoothX += (rawX - smoothX) * SMOOTHING
        smoothY += (rawY - smoothY) * SMOOTHING

        // نجمع الأجزاء الكسرية حتى لا تضيع الحركات البطيئة
        carryX += smoothX
        carryY += smoothY
        val ix = carryX.toInt()
        val iy = carryY.toInt()
        if (ix != 0 || iy != 0) {
            carryX -= ix
            carryY -= iy
            emit(ix, iy)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** تقرير HID للماوس يحمل قيمًا بين -127 و127 فقط، فنقسّم الحركة الكبيرة على عدة تقارير. */
    private fun emit(dx: Int, dy: Int) {
        var x = dx
        var y = dy
        while (x != 0 || y != 0) {
            val sx = x.coerceIn(-127, 127)
            val sy = y.coerceIn(-127, 127)
            onMove(sx, sy)
            x -= sx
            y -= sy
        }
    }

    private fun softDead(v: Float): Float = when {
        v > DEAD_ZONE -> v - DEAD_ZONE
        v < -DEAD_ZONE -> v + DEAD_ZONE
        else -> 0f
    }

    private companion object {
        val PI_F = Math.PI.toFloat()
        val TWO_PI_F = (2 * Math.PI).toFloat()
        const val DEAD_ZONE = 0.0002f   // راديان لكل قراءة (نحو 0.01 درجة)
        const val SMOOTHING = 0.6f      // أقرب إلى 1 = أسرع استجابة، أقرب إلى 0 = أنعم
    }
}
