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
    private lateinit var touchControlLayout: LinearLayout
    private lateinit var verticalScrollStrip: TextView
    private lateinit var horizontalScrollStrip: TextView
    private var verticalScrollLastY = 0f
    private var horizontalScrollLastX = 0f
    private var verticalScrollRemainder = 0f
    private var horizontalScrollRemainder = 0f
    private lateinit var navPad: LinearLayout
    private lateinit var sensitivityLabel: TextView
    private lateinit var volumeBar: SeekBar
    private lateinit var airState: TextView

    private var airSensitivity = 650f
    private var lastSensorTimestamp = 0L
    private var smoothX = 0f
    private var smoothY = 0f

    private var calibrationCount = 0

    private var sumForwardX = 0f
    private var sumForwardY = 0f
    private var sumForwardZ = 0f

    private var sumRightX = 0f
    private var sumRightY = 0f
    private var sumRightZ = 0f

    private var baseForwardX = 0f
    private var baseForwardY = 1f
    private var baseForwardZ = 0f

    private var baseRightX = 1f
    private var baseRightY = 0f
    private var baseRightZ = 0f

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
        0x95.toByte(),0x01,0x81.toByte(),0x00,0xC0.toByte(),
        0x05,0x0C,0x09,0x01,0xA1.toByte(),
        0x85.toByte(),0x04,0x0A,0x38,0x02,
        0x15,0x81.toByte(),0x25,0x7F,0x75,0x08,
        0x95.toByte(),0x01,0x81.toByte(),0x06,0xC0.toByte()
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
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(backgroundColor)
        }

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
            LinearLayout.LayoutParams(0, dp(42), 1f)
        )

        status = makeText("غير متصل", 11f, mutedColor, true)
        header.addView(status)

        connectButton = makeButton("اتصال") {
            registerHid()
        }

        header.addView(
            connectButton,
            LinearLayout.LayoutParams(dp(88), dp(40)).apply {
                setMargins(dp(5), 0, 0, 0)
            }
        )

        root.addView(header)

        val systemRow = horizontalRow()
        systemRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(42)).apply {
                topMargin = dp(5)
                bottomMargin = dp(5)
            }

        holdConsumerButton(systemRow, "⌂ الرئيسية", 0x0223)
        weightedButton(systemRow, "رجوع") {
            sendConsumer(0x0224)
        }
        weightedButton(systemRow, "القائمة") {
            sendConsumer(0x0040)
        }

        root.addView(systemRow)

        val modeRow = horizontalRow()
        modeRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(38)).apply {
                bottomMargin = dp(5)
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

        controlArea = FrameLayout(this).apply {
            background = shape(cardColor, 22)
        }

        touchPad = makeText(
            "منطقة تحريك المؤشر\n\nحرّك إصبعاً لتحريك المؤشر\nنقرة للاختيار",
            14f, whiteColor, true
        ).apply {
            background = shape(Color.rgb(31, 43, 60), 20)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnTouchListener { view, event -> handleTouchPad(view, event) }
        }

        touchControlLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(7), dp(7), dp(7), dp(7))
        }

        val touchTopRow = horizontalRow()
        touchTopRow.addView(touchPad, LinearLayout.LayoutParams(0, -1, 1f).apply {
            setMargins(0, 0, dp(5), dp(5))
        })
        })

        verticalScrollStrip = makeText(
            "↕\nتمرير",
            12f,
            accentColor,
            true
        ).apply {
            background = shape(Color.rgb(34, 49, 67), 14)
            setOnTouchListener { view, event ->
                handleVerticalScroll(view, event)
            }
        }

        touchTopRow.addView(
            verticalScrollStrip,
            LinearLayout.LayoutParams(dp(46), -1).apply {
                setMargins(dp(5), 0, 0, dp(5))
            }
        )

        touchControlLayout.addView(
            touchTopRow,
            LinearLayout.LayoutParams(-1, 0, 1f)
        )

        horizontalScrollStrip = makeText(
            "↔  تمرير أفقي  ↔",
            12f,
            accentColor,
            true
        ).apply {
            background = shape(Color.rgb(34, 49, 67), 14)
            setOnTouchListener { view, event ->
                handleHorizontalScroll(view, event)
            }
        }

        touchControlLayout.addView(
            horizontalScrollStrip,
            LinearLayout.LayoutParams(-1, dp(42)).apply {
                setMargins(0, dp(2), 0, 0)
            }
        )

        controlArea.addView(
            touchControlLayout,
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
        holdKeyButton(middleRow, "OK", 1.2f, 0x28)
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
            LinearLayout.LayoutParams(-1, 0, 1f).apply {
                bottomMargin = dp(5)
            }
        )

        val airRow = horizontalRow()
        airRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(42)).apply {
                bottomMargin = dp(3)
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
            LinearLayout.LayoutParams(-1, dp(18))
        )

        val volumeRow = horizontalRow()
        volumeRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(38)).apply {
                topMargin = dp(2)
                bottomMargin = dp(3)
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

        val bottomRow = horizontalRow()
        bottomRow.layoutParams =
            LinearLayout.LayoutParams(-1, dp(42)).apply {
                topMargin = dp(2)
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
                dp(10),
                dp(8) + topBottom.first,
                dp(10),
                dp(8) + topBottom.second
            )
            insets
        }

        root.requestApplyInsets()
        setControlMode(true)
    }

    private fun setControlMode(useTouch: Boolean) {
        touchMode = useTouch
        touchControlLayout.visibility =
            if (useTouch) View.VISIBLE else View.GONE
        navPad.visibility =
            if (useTouch) View.GONE else View.VISIBLE

        touchModeButton.setTextColor(if (useTouch) accentColor else whiteColor)
        navModeButton.setTextColor(if (!useTouch) accentColor else whiteColor)

        touchModeButton.background =
            shape(if (useTouch) Color.rgb(34, 61, 83) else buttonColor, 14)
        navModeButton.background =
            shape(if (!useTouch) Color.rgb(34, 61, 83) else buttonColor, 14)
    }

    private fun handleTouchPad(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                view.parent.requestDisallowInterceptTouchEvent(true)
                lastTouchX = event.x
                lastTouchY = event.y
                touchMoved = false
                touchRemainderX = 0f
                touchRemainderY = 0f
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val rawX = (event.x - lastTouchX) * 1.8f + touchRemainderX
                val rawY = (event.y - lastTouchY) * 1.8f + touchRemainderY
                val dx = rawX.toInt()
                val dy = rawY.toInt()

                touchRemainderX = rawX - dx
                touchRemainderY = rawY - dy

                if (abs(event.x - lastTouchX) > touchSlop ||
                    abs(event.y - lastTouchY) > touchSlop
                ) {
                    touchMoved = true
                }

                if (dx != 0 || dy != 0) sendMouse(dx, dy, 0, 0)

                lastTouchX = event.x
                lastTouchY = event.y
                return true
            }

            MotionEvent.ACTION_UP -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                if (!touchMoved) {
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

    private fun handleVerticalScroll(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                verticalScrollLastY = event.y
                verticalScrollRemainder = 0f
                view.parent.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val delta = verticalScrollLastY - event.y
                val raw = delta / dp(8).toFloat() + verticalScrollRemainder
                val steps = raw.toInt()
                verticalScrollRemainder = raw - steps

                if (steps != 0) sendMouse(0, 0, 0, steps.coerceIn(-127, 127))
                verticalScrollLastY = event.y
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun handleHorizontalScroll(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                horizontalScrollLastX = event.x
                horizontalScrollRemainder = 0f
                view.parent.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val delta = event.x - horizontalScrollLastX
                val raw = delta / dp(8).toFloat() + horizontalScrollRemainder
                val steps = raw.toInt()
                horizontalScrollRemainder = raw - steps

                if (steps != 0) sendHorizontalScroll(steps)
                horizontalScrollLastX = event.x
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun sendHorizontalScroll(amount: Int) {
        val device = host ?: return
        val value = amount.coerceIn(-127, 127).toByte()
        hidService?.sendReport(device, 4, byteArrayOf(value))
    }

    private fun holdKeyButton(
        parent: LinearLayout,
        value: String,
        weight: Float = 1f,
        code: Int
    ): TextView {
        val button = makeButton(value) {}
        parent.addView(
            button,
            LinearLayout.LayoutParams(0, -1, weight).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
        )

        button.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> sendKeyDown(code)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> sendKeyUp()
            }
            true
        }
        return button
    }

    private fun holdConsumerButton(
        parent: LinearLayout,
        value: String,
        usage: Int,
        weight: Float = 1f
    ): TextView {
        val button = makeButton(value) {}
        parent.addView(
            button,
            LinearLayout.LayoutParams(0, -1, weight).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
        )

        button.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> sendConsumerDown(usage)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> sendConsumerUp()
            }
            true
        }
        return button
    }

    private fun sendKeyDown(code: Int) {
        val device = host ?: return
        hidService?.sendReport(
            device, 2,
            byteArrayOf(0, 0, code.toByte(), 0, 0, 0, 0, 0)
        )
    }

    private fun sendKeyUp() {
        val device = host ?: return
        hidService?.sendReport(device, 2, ByteArray(8))
    }

    private fun sendConsumerDown(usage: Int) {
        val device = host ?: return
        hidService?.sendReport(
            device, 3,
            byteArrayOf(
                (usage and 0xFF).toByte(),
                ((usage shr 8) and 0xFF).toByte()
            )
        )
    }

    private fun sendConsumerUp() {
        val device = host ?: return
        hidService?.sendReport(device, 3, byteArrayOf(0, 0))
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
        sumForwardX = 0f
        sumForwardY = 0f
        sumForwardZ = 0f
        sumRightX = 0f
        sumRightY = 0f
        sumRightZ = 0f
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
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun stopGyroscope() {
        sensorManager.unregisterListener(this)
        lastSensorTimestamp = 0L
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!airMouseEnabled || event == null) return

        val matrix = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(matrix, event.values)

        val fx = matrix[1]
        val fy = matrix[4]
        val fz = matrix[7]
        val rx = matrix[0]
        val ry = matrix[3]
        val rz = matrix[6]

        if (calibrationCount > 0) {
            sumForwardX += fx
            sumForwardY += fy
            sumForwardZ += fz
            sumRightX += rx
            sumRightY += ry
            sumRightZ += rz
            calibrationCount--

            if (calibrationCount == 0) {
                val forwardLength = kotlin.math.sqrt(
                    sumForwardX * sumForwardX +
                    sumForwardY * sumForwardY +
                    sumForwardZ * sumForwardZ
                ).coerceAtLeast(0.0001f)

                baseForwardX = sumForwardX / forwardLength
                baseForwardY = sumForwardY / forwardLength
                baseForwardZ = sumForwardZ / forwardLength

                val rightLength = kotlin.math.sqrt(
                    sumRightX * sumRightX +
                    sumRightY * sumRightY +
                    sumRightZ * sumRightZ
                ).coerceAtLeast(0.0001f)

                baseRightX = sumRightX / rightLength
                baseRightY = sumRightY / rightLength
                baseRightZ = sumRightZ / rightLength

                previousTargetX = 0f
                previousTargetY = 0f
                smoothX = 0f
                smoothY = 0f
                airState.text = "تمت المعايرة — حرّك الهاتف كالعصا"
                airState.setTextColor(greenColor)
            }
            return
        }

        if (host == null) return

        val forwardLength = kotlin.math.sqrt(
            fx * fx + fy * fy + fz * fz
        ).coerceAtLeast(0.0001f)

        val currentForwardX = fx / forwardLength
        val currentForwardY = fy / forwardLength
        val currentForwardZ = fz / forwardLength

        val forwardDot =
            currentForwardX * baseForwardX +
            currentForwardY * baseForwardY +
            currentForwardZ * baseForwardZ

        val rightDot =
            currentForwardX * baseRightX +
            currentForwardY * baseRightY +
            currentForwardZ * baseRightZ

        val horizontalAngle = kotlin.math.atan2(rightDot, forwardDot)

        val currentElevation = kotlin.math.atan2(
            currentForwardZ,
            kotlin.math.sqrt(
                currentForwardX * currentForwardX +
                currentForwardY * currentForwardY
            ).coerceAtLeast(0.0001f)
        )

        val baseElevation = kotlin.math.atan2(
            baseForwardZ,
            kotlin.math.sqrt(
                baseForwardX * baseForwardX +
                baseForwardY * baseForwardY
            ).coerceAtLeast(0.0001f)
        )

        val verticalAngle = currentElevation - baseElevation
        val targetX = horizontalAngle * airSensitivity
        val targetY = -verticalAngle * airSensitivity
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

        if (dx != 0 || dy != 0) sendMouse(dx, dy, 0, 0)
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

            if (!granted) show("يلزم السماح بصلاحية Bluetooth")
        }
    }

    private fun registerHid() {
        if (Build.VERSION.SDK_INT < 28) {
            show("يتطلب Android 9 أو أحدث")
            return
        }

        if (Build.VERSION.SDK_INT >= 31 &&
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

    private fun sendMouse(dx: Int, dy: Int, buttons: Int, wheel: Int) {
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
            device, 2,
            byteArrayOf(modifier.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0)
        )
        hidService?.sendReport(device, 2, ByteArray(8))
    }

    private fun sendConsumer(usage: Int) {
        val device = host ?: return
        hidService?.sendReport(
            device, 3,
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
