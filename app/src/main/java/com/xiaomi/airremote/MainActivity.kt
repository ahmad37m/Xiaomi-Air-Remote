
package com.xiaomi.airremote

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.*
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity(), SensorEventListener {

    private var hidService: BluetoothHidService? = null
    private var host: BluetoothDevice? = null
    private var registered = false
    private var serviceBound = false
    private var deviceChooserShown = false

    private var airMouseEnabled = false
    private var touchMode = true

    private lateinit var sensorManager: SensorManager
    private lateinit var status: TextView
    private lateinit var connectButton: TextView
    private lateinit var airButton: TextView
    private lateinit var touchModeButton: TextView
    private lateinit var navModeButton: TextView
    private lateinit var controlArea: FrameLayout
    private lateinit var touchPad: TextView
    private lateinit var navPad: LinearLayout
    private lateinit var sensitivityLabel: TextView
    private lateinit var volumeBar: SeekBar
    private lateinit var airState: TextView

    private var airSensitivity = 650f
    private var lastSensorTimestamp = 0L
    private var smoothX = 0f
    private var smoothY = 0f

    private var calibrationCount = 0
    private var calibrationYawSin = 0f
    private var calibrationYawCos = 0f
    private var calibrationPitch = 0f
    private var baseYaw = 0f
    private var basePitch = 0f
    private var previousTargetX = 0f
    private var previousTargetY = 0f
    private var rotationSensor: Sensor? = null

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touchMoved = false
    private var twoFingerGesture = false
    private var lastTwoFingerY = 0f
    private var touchRemainderX = 0f
    private var touchRemainderY = 0f

    private var volumeStart = 50
    private var volumeProgress = 50

    private val touchSlop by lazy {
        ViewConfiguration.get(this).scaledTouchSlop
    }

    private val backgroundColor = Color.rgb(14, 18, 27)
    private val cardColor = Color.rgb(27, 35, 49)
    private val buttonColor = Color.rgb(43, 54, 72)
    private val accentColor = Color.rgb(101, 199, 255)
    private val whiteColor = Color.rgb(245, 248, 255)
    private val mutedColor = Color.rgb(160, 174, 194)
    private val greenColor = Color.rgb(105, 210, 150)

    private val descriptor = byteArrayOf(
        0x05,0x01,0x09,0x02,0xA1.toByte(),0x01,
        0x85.toByte(),0x01,0x09,0x01,0xA1.toByte(),0x00,
        0x05,0x09,0x19,0x01,0x29,0x03,
        0x15,0x00,0x25,0x01,0x95.toByte(),0x03,
        0x75,0x01,0x81.toByte(),0x02,
        0x95.toByte(),0x01,0x75,0x05,0x81.toByte(),0x01,
        0x05,0x01,0x09,0x30,0x09,0x31,0x09,0x38,
        0x15,0x81.toByte(),0x25,0x7F,0x75,0x08,
        0x95.toByte(),0x03,0x81.toByte(),0x06,
        0xC0.toByte(),0xC0.toByte(),

        0x05,0x01,0x09,0x06,0xA1.toByte(),0x01,
        0x85.toByte(),0x02,0x05,0x07,
        0x19,0xE0.toByte(),0x29,0xE7.toByte(),
        0x15,0x00,0x25,0x01,0x75,0x01,
        0x95.toByte(),0x08,0x81.toByte(),0x02,
        0x95.toByte(),0x01,0x75,0x08,0x81.toByte(),0x01,
        0x95.toByte(),0x06,0x75,0x08,0x15,0x00,
        0x25,0x65,0x05,0x07,0x19,0x00,0x29,0x65,
        0x81.toByte(),0x00,0xC0.toByte(),

        0x05,0x0C,0x09,0x01,0xA1.toByte(),0x01,
        0x85.toByte(),0x03,0x15,0x00,0x26,
        0xFF.toByte(),0x03,0x19,0x00,0x2A,
        0xFF.toByte(),0x03,0x75,0x10,
        0x95.toByte(),0x01,0x81.toByte(),0x00,0xC0.toByte()
    )

    private val serviceConnection = object : ServiceConnection {

        override fun onServiceConnected(
            name: ComponentName?,
            binder: IBinder?
        ) {
            val local = binder as? BluetoothHidService.LocalBinder ?: return
            hidService = local.getService()

            hidService?.setListener(object : BluetoothHidService.Listener {

                override fun onRegistrationChanged(value: Boolean) {
                    runOnUiThread {
                        registered = value
                        if (value) {
                            status.text = "HID جاهز"
                            status.setTextColor(greenColor)
                            connectButton.text = "اختيار التلفزيون"
                            showBondedDevices()
                        } else {
                            status.text = "تسجيل HID غير مكتمل"
                            status.setTextColor(accentColor)
                        }
                    }
                }

                override fun onConnectionChanged(
                    device: BluetoothDevice,
                    state: Int
                ) {
                    runOnUiThread {
                        when (state) {
                            BluetoothProfile.STATE_CONNECTED -> {
                                host = device
                                status.text = "متصل بالتلفزيون"
                                status.setTextColor(greenColor)
                                connectButton.text = deviceName(device)
                                show("تم اتصال Bluetooth")
                            }

                            BluetoothProfile.STATE_CONNECTING -> {
                                status.text = "جارٍ الاتصال..."
                                status.setTextColor(accentColor)
                            }

                            BluetoothProfile.STATE_DISCONNECTED -> {
                                if (host?.address == device.address) {
                                    host = null
                                }
                                status.text = "غير متصل"
                                status.setTextColor(mutedColor)
                                connectButton.text = "الاتصال بالتلفزيون"
                            }
                        }
                    }
                }

                override fun onError(message: String) {
                    runOnUiThread {
                        status.text = message
                        show(message)
                    }
                }
            })

            registered = hidService?.isRegistered() == true

            if (!registered) {
                hidService?.startRegistration(descriptor)
            } else {
                status.text = "HID جاهز"
                showBondedDevices()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hidService?.setListener(null)
            hidService = null
            registered = false
            host = null
            status.text = "انقطع اتصال الخدمة"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        buildInterface()
        requestBluetoothPermissions()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun shape(
        color: Int,
        radius: Int = 18,
        stroke: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }
    }

    private fun makeText(
        value: String,
        size: Float,
        color: Int = whiteColor,
        bold: Boolean = false
    ): TextView {
        return TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) setTypeface(null, Typeface.BOLD)
        }
    }

    private fun makeButton(
        value: String,
        onClick: () -> Unit
    ): TextView {
        return makeText(value, 14f, whiteColor, true).apply {
            background = shape(buttonColor, 14)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    private fun horizontalRow(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
    }

    private fun weightedButton(
        parent: LinearLayout,
        value: String,
        weight: Float = 1f,
        onClick: () -> Unit
    ): TextView {
        val button = makeButton(value, onClick)
        parent.addView(
            button,
            LinearLayout.LayoutParams(0, -1, weight).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
        )
        return button
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setBackgroundColor(backgroundColor)
        }

        // Header
        val header = horizontalRow()
        header.gravity = Gravity.CENTER_VERTICAL

        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        titleColumn.addView(
            makeText("Xiaomi Air Remote", 19f, whiteColor, true).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
        )

        titleColumn.addView(
            makeText("التحكم بالتلفزيون", 10f, mutedColor).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
        )

        header.addView(
            titleColumn,
            LinearLayout.LayoutParams(0, dp(36), 1f)
        )

        status = makeText("غير متصل", 11f, mutedColor, true)
        header.addView(status)

        connectButton = makeButton("اتصال") {
            registerHid()
        }

        header.addView(
            connectButton,
            LinearLayout.LayoutParams(dp(82), dp(34)).apply {
                setMargins(dp(5), 0, 0, 0)
            }
        )

        root.addView(header)

        // Home / Back / Menu
        val systemRow = horizontalRow()
        systemRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(36)).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
            }

        weightedButton(systemRow, "⌂ الرئيسية") {
            sendConsumer(0x0223)
        }
        weightedButton(systemRow, "رجوع") {
            sendConsumer(0x0224)
        }
        weightedButton(systemRow, "القائمة") {
            sendConsumer(0x0040)
        }

        root.addView(systemRow)

        // Mode switch
        val modeRow = horizontalRow()
        modeRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(32)).apply {
                bottomMargin = dp(3)
            }

        touchModeButton = makeButton("لوحة اللمس") {
            setControlMode(true)
        }

        navModeButton = makeButton("أزرار التنقل") {
            setControlMode(false)
        }

        modeRow.addView(
            touchModeButton,
            LinearLayout.LayoutParams(0, -1, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        )

        modeRow.addView(
            navModeButton,
            LinearLayout.LayoutParams(0, -1, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        )

        root.addView(modeRow)

        // Main control area
        controlArea = FrameLayout(this).apply {
            background = shape(cardColor, 22)
        }

        touchPad = makeText(
            "منطقة التحكم\n\nحرّك إصبعك لتحريك المؤشر\nإصبعان للتمرير • نقرة للاختيار",
            14f,
            whiteColor,
            true
        ).apply {
            background = shape(Color.rgb(31, 43, 60), 20)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnTouchListener { view, event ->
                handleTouchPad(view, event)
            }
        }

        controlArea.addView(
            touchPad,
            FrameLayout.LayoutParams(-1, -1).apply {
                setMargins(dp(7), dp(7), dp(7), dp(7))
            }
        )

        navPad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }

        val upRow = horizontalRow()
        weightedButton(upRow, "", 1f) {}
        weightedButton(upRow, "▲", 1f) { sendKey(0x52) }
        weightedButton(upRow, "", 1f) {}
        navPad.addView(upRow, LinearLayout.LayoutParams(-1, 0, 1f))

        val middleRow = horizontalRow()
        weightedButton(middleRow, "◀", 1f) { sendKey(0x50) }
        weightedButton(middleRow, "OK", 1.2f) { sendKey(0x28) }
        weightedButton(middleRow, "▶", 1f) { sendKey(0x4F) }
        navPad.addView(middleRow, LinearLayout.LayoutParams(-1, 0, 1f))

        val downRow = horizontalRow()
        weightedButton(downRow, "", 1f) {}
        weightedButton(downRow, "▼", 1f) { sendKey(0x51) }
        weightedButton(downRow, "", 1f) {}
        navPad.addView(downRow, LinearLayout.LayoutParams(-1, 0, 1f))

        controlArea.addView(
            navPad,
            FrameLayout.LayoutParams(-1, -1)
        )

        root.addView(
            controlArea,
            LinearLayout.LayoutParams(-1, dp(118)).apply {
                bottomMargin = dp(4)
            }
        )

        // Air mouse controls
        val airRow = horizontalRow()
        airRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(36)).apply {
                bottomMargin = dp(2)
            }

        airButton = makeButton("تشغيل Air Mouse") {
            toggleAirMouse()
        }

        airRow.addView(
            airButton,
            LinearLayout.LayoutParams(dp(132), -1).apply {
                setMargins(dp(3), 0, dp(5), 0)
            }
        )

        val sensitivityColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }

        sensitivityLabel = makeText(
            "الحساسية 650",
            10f,
            mutedColor
        )

        sensitivityColumn.addView(sensitivityLabel)

        val sensitivity = SeekBar(this).apply {
            max = 1000
            progress = 500
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        seekBar: SeekBar?,
                        progress: Int,
                        fromUser: Boolean
                    ) {
                        airSensitivity = 150f + progress * 1.0f
                        sensitivityLabel.text =
                            "الحساسية ${airSensitivity.toInt()}"
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                }
            )
        }

        sensitivityColumn.addView(
            sensitivity,
            LinearLayout.LayoutParams(-1, dp(25))
        )

        airRow.addView(
            sensitivityColumn,
            LinearLayout.LayoutParams(0, -1, 1f)
        )

        val calibrate = makeButton("معايرة") {
            calibrateGyroscope()
        }

        airRow.addView(
            calibrate,
            LinearLayout.LayoutParams(dp(72), -1).apply {
                setMargins(dp(5), 0, dp(3), 0)
            }
        )

        root.addView(airRow)

        airState = makeText("Air Mouse متوقف", 10f, mutedColor)
        root.addView(
            airState,
            LinearLayout.LayoutParams(-1, dp(15))
        )

        // Volume
        val volumeRow = horizontalRow()
        volumeRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(32)).apply {
                topMargin = dp(1)
                bottomMargin = dp(2)
            }

        weightedButton(volumeRow, "−") {
            sendConsumer(0x00EA)
        }

        val mute = makeButton("كتم") {
            sendConsumer(0x00E2)
        }

        volumeRow.addView(
            mute,
            LinearLayout.LayoutParams(dp(55), -1).apply {
                setMargins(dp(4), dp(3), dp(4), dp(3))
            }
        )

        volumeBar = SeekBar(this).apply {
            max = 100
            progress = 50

            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {
                        volumeStart = progress
                    }

                    override fun onProgressChanged(
                        seekBar: SeekBar?,
                        progress: Int,
                        fromUser: Boolean
                    ) {
                        volumeProgress = progress
                    }

                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        val difference = volumeProgress - volumeStart
                        val steps = (abs(difference) / 5).coerceIn(0, 10)

                        repeat(steps) {
                            if (difference > 0) {
                                sendConsumer(0x00E9)
                            } else if (difference < 0) {
                                sendConsumer(0x00EA)
                            }
                        }
                    }
                }
            )
        }

        volumeRow.addView(
            volumeBar,
            LinearLayout.LayoutParams(0, -1, 2f).apply {
                setMargins(dp(5), 0, dp(5), 0)
            }
        )

        weightedButton(volumeRow, "+") {
            sendConsumer(0x00E9)
        }

        root.addView(volumeRow)

        // Media and keyboard
        val bottomRow = horizontalRow()
        bottomRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(36)).apply {
                topMargin = dp(1)
            }

        weightedButton(bottomRow, "⏮") {
            sendConsumer(0x00B6)
        }
        weightedButton(bottomRow, "▶/⏸") {
            sendConsumer(0x00CD)
        }
        weightedButton(bottomRow, "⏭") {
            sendConsumer(0x00B5)
        }
        weightedButton(bottomRow, "⌨ كتابة") {
            showKeyboardDialog()
        }

        root.addView(bottomRow)

        setContentView(root)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val topBottom = if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                Pair(bars.top, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                Pair(insets.systemWindowInsetTop, insets.systemWindowInsetBottom)
            }
            view.setPadding(
                dp(8),
                dp(2) + topBottom.first,
                dp(8),
                dp(2) + topBottom.second
            )
            insets
        }
        root.requestApplyInsets()
        setControlMode(true)
    }

    private fun setControlMode(useTouch: Boolean) {
        touchMode = useTouch

        touchPad.visibility =
            if (useTouch) View.VISIBLE else View.GONE

        navPad.visibility =
            if (useTouch) View.GONE else View.VISIBLE

        touchModeButton.setTextColor(
            if (useTouch) accentColor else whiteColor
        )

        navModeButton.setTextColor(
            if (!useTouch) accentColor else whiteColor
        )

        touchModeButton.background = shape(
            if (useTouch) Color.rgb(34, 61, 83) else buttonColor,
            14
        )

        navModeButton.background = shape(
            if (!useTouch) Color.rgb(34, 61, 83) else buttonColor,
            14
        )
    }

    private fun handleTouchPad(
        view: View,
        event: MotionEvent
    ): Boolean {
        when (event.actionMasked) {

            MotionEvent.ACTION_DOWN -> {
                view.parent.requestDisallowInterceptTouchEvent(true)
                lastTouchX = event.x
                lastTouchY = event.y
                touchMoved = false
                twoFingerGesture = false
                touchRemainderX = 0f
                touchRemainderY = 0f
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    twoFingerGesture = true
                    lastTwoFingerY = averagePointerY(event)
                    touchMoved = true
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2) {
                    twoFingerGesture = true
                    val currentY = averagePointerY(event)
                    val delta = currentY - lastTwoFingerY

                    if (abs(delta) >= dp(3)) {
                        val wheel = (-delta / dp(12)).roundToInt()
                        if (wheel != 0) {
                            sendMouse(0, 0, 0, wheel)
                            lastTwoFingerY = currentY
                        }
                    }
                    return true
                }

                if (twoFingerGesture) return true

                val rawX =
                    (event.x - lastTouchX) * 1.8f + touchRemainderX
                val rawY =
                    (event.y - lastTouchY) * 1.8f + touchRemainderY

                val dx = rawX.toInt()
                val dy = rawY.toInt()

                touchRemainderX = rawX - dx
                touchRemainderY = rawY - dy

                if (
                    abs(event.x - lastTouchX) > touchSlop ||
                    abs(event.y - lastTouchY) > touchSlop
                ) {
                    touchMoved = true
                }

                if (dx != 0 || dy != 0) {
                    sendMouse(dx, dy, 0, 0)
                }

                lastTouchX = event.x
                lastTouchY = event.y
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                twoFingerGesture = true
                return true
            }

            MotionEvent.ACTION_UP -> {
                view.parent.requestDisallowInterceptTouchEvent(false)

                if (!touchMoved && !twoFingerGesture) {
                    sendMouse(0, 0, 1, 0)
                    sendMouse(0, 0, 0, 0)
                }

                view.performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }

        return true
    }

    private fun averagePointerY(event: MotionEvent): Float {
        var total = 0f
        for (i in 0 until event.pointerCount) {
            total += event.getY(i)
        }
        return total / event.pointerCount
    }

    private fun toggleAirMouse() {
        if (!airMouseEnabled) {
            rotationSensor =
                sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                    ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

            if (rotationSensor == null) {
                show("مستشعر اتجاه الهاتف غير متاح")
                return
            }

            airMouseEnabled = true
            smoothX = 0f
            smoothY = 0f
            previousTargetX = 0f
            previousTargetY = 0f
            lastSensorTimestamp = 0L
            startGyroscope()

            airButton.text = "إيقاف Air Mouse"
            airState.text = "وجّه الهاتف نحو الشاشة ثم اضغط معايرة"
            airState.setTextColor(greenColor)
        } else {
            airMouseEnabled = false
            calibrationCount = 0
            stopGyroscope()
            airButton.text = "تشغيل Air Mouse"
            airState.text = "Air Mouse متوقف"
            airState.setTextColor(mutedColor)
        }
    }

    private fun calibrateGyroscope() {
        if (!airMouseEnabled) {
            show("شغّل Air Mouse أولاً ثم عاير الهاتف")
            return
        }

        calibrationCount = 30
        calibrationYawSin = 0f
        calibrationYawCos = 0f
        calibrationPitch = 0f
        smoothX = 0f
        smoothY = 0f
        previousTargetX = 0f
        previousTargetY = 0f
        airState.text = "وجّه الهاتف إلى منتصف الشاشة وثبّته..."
        airState.setTextColor(accentColor)
        show("ثبّت الهاتف موجهاً إلى منتصف التلفزيون لمدة ثانية")
    }

    private fun startGyroscope() {
        val sensor = rotationSensor ?: run {
            rotationSensor =
                sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                    ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            rotationSensor
        } ?: return

        lastSensorTimestamp = 0L
        sensorManager.registerListener(
            this,
            sensor,
            SensorManager.SENSOR_DELAY_GAME
        )
    }

    private fun stopGyroscope() {
        sensorManager.unregisterListener(this)
        lastSensorTimestamp = 0L
    }

    private fun normalizeAngle(angle: Float): Float {
        var value = angle
        while (value > Math.PI.toFloat()) value -= (2.0 * Math.PI).toFloat()
        while (value < -Math.PI.toFloat()) value += (2.0 * Math.PI).toFloat()
        return value
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!airMouseEnabled || event == null) return

        val matrix = FloatArray(9)
        val orientation = FloatArray(3)
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        SensorManager.getOrientation(matrix, orientation)

        val yaw = orientation[0]
        val pitch = orientation[1]

        if (calibrationCount > 0) {
            calibrationYawSin += kotlin.math.sin(yaw.toDouble()).toFloat()
            calibrationYawCos += kotlin.math.cos(yaw.toDouble()).toFloat()
            calibrationPitch += pitch
            calibrationCount--

            if (calibrationCount == 0) {
                baseYaw = kotlin.math.atan2(
                    calibrationYawSin.toDouble(),
                    calibrationYawCos.toDouble()
                ).toFloat()
                basePitch = calibrationPitch / 30f
                previousTargetX = 0f
                previousTargetY = 0f
                smoothX = 0f
                smoothY = 0f
                airState.text = "تمت المعايرة — وجّه الهاتف لتحريك المؤشر"
                airState.setTextColor(greenColor)
            }
            return
        }

        if (host == null) return

        val yawDelta = normalizeAngle(yaw - baseYaw)
        val pitchDelta = pitch - basePitch
        val targetX = -yawDelta * airSensitivity
        val targetY = -pitchDelta * airSensitivity
        val deltaX = targetX - previousTargetX
        val deltaY = targetY - previousTargetY
        previousTargetX = targetX
        previousTargetY = targetY

        smoothX = smoothX * 0.55f + deltaX * 0.45f
        smoothY = smoothY * 0.55f + deltaY * 0.45f

        val dx = smoothX.roundToInt().coerceIn(-127, 127)
        val dy = smoothY.roundToInt().coerceIn(-127, 127)
        smoothX -= dx
        smoothY -= dy

        if (dx != 0 || dy != 0) {
            sendMouse(dx, dy, 0, 0)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun showKeyboardDialog() {
        val input = EditText(this).apply {
            hint = "اكتب النص الإنجليزي أو الأرقام"
            setSingleLine(true)
            textSize = 17f
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("إرسال نص إلى التلفزيون")
            .setView(input)
            .setPositiveButton("إرسال", null)
            .setNegativeButton("إلغاء", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString()
                if (value.isNotEmpty()) {
                    sendText(value)
                    dialog.dismiss()
                }
            }
        }

        dialog.show()
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            val permissions = mutableListOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )

            if (Build.VERSION.SDK_INT >= 33) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }

            val missing = permissions.filter {
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }

            if (missing.isNotEmpty()) {
                requestPermissions(missing.toTypedArray(), 100)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == 100) {
            val granted =
                Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

            if (!granted) {
                show("يلزم السماح بصلاحية Bluetooth")
            }
        }
    }

    private fun registerHid() {
        if (Build.VERSION.SDK_INT < 28) {
            show("يتطلب Android 9 أو أحدث")
            return
        }

        if (
            Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestBluetoothPermissions()
            show("اسمح بصلاحيات Bluetooth أولاً")
            return
        }

        try {
            val adapter = BluetoothAdapter.getDefaultAdapter()

            if (adapter == null) {
                show("Bluetooth غير متاح")
                return
            }

            if (!adapter.isEnabled) {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                return
            }

            status.text = "جارٍ تشغيل Bluetooth HID..."
            deviceChooserShown = false

            val serviceIntent = Intent(this, BluetoothHidService::class.java)

            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }

            if (!serviceBound) {
                serviceBound = bindService(
                    serviceIntent,
                    serviceConnection,
                    Context.BIND_AUTO_CREATE
                )
            } else if (registered) {
                showBondedDevices()
            }

        } catch (e: SecurityException) {
            show("تحقق من صلاحيات Bluetooth")
        } catch (e: Exception) {
            show("تعذر بدء Bluetooth: ${e.message}")
        }
    }

    private fun showBondedDevices() {
        if (!registered || deviceChooserShown) return

        try {
            val adapter = BluetoothAdapter.getDefaultAdapter()
            val devices = adapter?.bondedDevices?.toList() ?: emptyList()

            if (devices.isEmpty()) {
                show("اقرن الهاتف بالتلفزيون أولاً من إعدادات Bluetooth")
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                return
            }

            val names = devices.map { deviceName(it) }.toTypedArray()

            AlertDialog.Builder(this)
                .setTitle("اختر التلفزيون")
                .setItems(names) { _, which ->
                    val selected = devices[which]
                    host = selected
                    status.text = "جارٍ الاتصال..."
                    hidService?.connect(selected)
                }
                .setNegativeButton("إلغاء", null)
                .show()

            deviceChooserShown = true

        } catch (e: SecurityException) {
            show("لا توجد صلاحية لقراءة أجهزة Bluetooth")
        } catch (e: Exception) {
            show("تعذر عرض الأجهزة: ${e.message}")
        }
    }

    private fun sendMouse(
        dx: Int,
        dy: Int,
        buttons: Int,
        wheel: Int
    ) {
        val device = host ?: return

        val report = byteArrayOf(
            buttons.toByte(),
            dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(),
            wheel.coerceIn(-127, 127).toByte()
        )

        hidService?.sendReport(device, 1, report)
    }

    private fun sendKey(code: Int, modifier: Int = 0) {
        val device = host ?: return

        hidService?.sendReport(
            device,
            2,
            byteArrayOf(
                modifier.toByte(),
                0,
                code.toByte(),
                0, 0, 0, 0, 0
            )
        )

        hidService?.sendReport(device, 2, ByteArray(8))
    }

    private fun sendConsumer(usage: Int) {
        val device = host ?: return

        hidService?.sendReport(
            device,
            3,
            byteArrayOf(
                (usage and 0xFF).toByte(),
                ((usage shr 8) and 0xFF).toByte()
            )
        )

        hidService?.sendReport(device, 3, byteArrayOf(0, 0))
    }

    private fun sendText(value: String) {
        var unsupported = false

        for (character in value) {
            val code = character.lowercaseChar()
            val shift = character.isUpperCase()

            val key = when (code) {
                in 'a'..'z' -> code.code - 'a'.code + 0x04
                in '1'..'9' -> code.code - '1'.code + 0x1E
                '0' -> 0x27
                ' ' -> 0x2C
                '\n' -> 0x28
                else -> 0
            }

            if (key != 0) {
                sendKey(key, if (shift) 0x02 else 0)
            } else {
                unsupported = true
            }
        }

        if (unsupported) {
            show("الإرسال يدعم الأحرف الإنجليزية والأرقام الأساسية فقط")
        }
    }

    private fun deviceName(device: BluetoothDevice): String {
        return try {
            device.name ?: "Bluetooth device"
        } catch (_: Exception) {
            "Bluetooth device"
        }
    }

    private fun show(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onPause() {
        super.onPause()
        stopGyroscope()
    }

    override fun onResume() {
        super.onResume()
        if (airMouseEnabled) startGyroscope()
    }

    override fun onDestroy() {
        stopGyroscope()

        try {
            hidService?.setListener(null)
        } catch (_: Exception) {
        }

        if (serviceBound) {
            try {
                unbindService(serviceConnection)
            } catch (_: Exception) {
            }
            serviceBound = false
        }

        super.onDestroy()
    }
}
