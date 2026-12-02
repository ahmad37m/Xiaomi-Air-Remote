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

class MainActivity : Activity() {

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
    private lateinit var wifiButton: TextView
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

    private lateinit var navPad: FrameLayout
    private lateinit var sensitivityLabel: TextView
    private lateinit var volumeBar: SeekBar
    private lateinit var airState: TextView

    private var airSensitivity = 650f

        private val airMouse by lazy {
        AirMouse(sensorManager) { dx, dy ->
            sendMouse(dx, dy, 0, 0)
        }.also {
            it.pixelsPerRadian = airSensitivity
        }
    }

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMoved = false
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
        0x05,0x0C,0x09,0x01,0xA1.toByte(),0x01,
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
                            if (airMouseEnabled) toggleAirMouse()
                            host = null
                            deviceChooserShown = false
                            connectButton.text = "إعادة الاتصال"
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
                                connectButton.text = "فصل الاتصال"
                                show("تم اتصال Bluetooth")
                            }

                            BluetoothProfile.STATE_CONNECTING -> {
                                status.text = "جارٍ الاتصال..."
                                status.setTextColor(accentColor)
                                connectButton.text = "جارٍ الاتصال"
                            }

                            BluetoothProfile.STATE_DISCONNECTED -> {
                                if (host?.address == device.address) {
                                    releaseAllControls()
                                    host = null
                                }
                                deviceChooserShown = false
                                status.text = "غير متصل"
                                status.setTextColor(mutedColor)
                                connectButton.text = "إعادة الاتصال"
                            }
                        }
                    }
                }

                override fun onError(message: String) {
                    runOnUiThread {
                        status.text = message
                        status.setTextColor(accentColor)
                        deviceChooserShown = false
                        val currentHost = host
                        if (currentHost != null &&
                            hidService?.isConnected(currentHost) != true
                        ) {
                            connectButton.text = "إعادة الاتصال"
                        }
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
            releaseAllControls()
            host = null
            connectButton.text = "اتصال"
            status.text = "انقطع اتصال الخدمة"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sensorManager =
            getSystemService(Context.SENSOR_SERVICE) as SensorManager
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
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(8, 13, 23), Color.rgb(17, 28, 43), Color.rgb(9, 16, 28))
            )
        }

        // Premium header
        val header = horizontalRow().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(2), dp(3), dp(4))
        }

        val brandMark = makeText("◉", 27f, accentColor, true).apply {
            background = shape(Color.rgb(24, 45, 65), 16, Color.rgb(57, 104, 137))
            elevation = dp(4).toFloat()
        }
        header.addView(brandMark, LinearLayout.LayoutParams(dp(48), dp(44)).apply {
            setMargins(0, 0, dp(10), 0)
        })

        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleColumn.addView(makeText("ORBIT", 19f, whiteColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            letterSpacing = 0.16f
        })
        titleColumn.addView(makeText("XIAOMI AIR REMOTE", 9f, mutedColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            letterSpacing = 0.12f
        })
        header.addView(titleColumn, LinearLayout.LayoutParams(0, dp(44), 1f))

        status = makeText("غير متصل", 10f, mutedColor, true).apply {
            background = shape(Color.rgb(25, 39, 54), 18, Color.rgb(51, 72, 94))
            setPadding(dp(10), 0, dp(10), 0)
        }
        header.addView(status, LinearLayout.LayoutParams(-2, dp(34)).apply {
            setMargins(dp(4), 0, dp(7), 0)
        })

        connectButton = makeButton("اتصال") { handleConnectionButton() }.apply {
            background = shape(Color.rgb(32, 83, 112), 13, Color.rgb(74, 160, 205))
            setTextColor(Color.WHITE)
        }
        header.addView(connectButton, LinearLayout.LayoutParams(dp(86), dp(38)))
        root.addView(header)

        wifiButton = makeButton("إعداد اتصال Wi-Fi بالتلفزيون") { showWirelessAdbDialog() }.apply {
            background = shape(Color.rgb(25, 54, 77), 14, Color.rgb(58, 112, 148))
            setTextColor(whiteColor)
        }
        root.addView(wifiButton, LinearLayout.LayoutParams(-1, dp(40)).apply {
            topMargin = dp(3)
            bottomMargin = dp(5)
        })

        // Main interactive surface
        controlArea = FrameLayout(this).apply {
            background = shape(Color.rgb(19, 30, 45), 26, Color.rgb(46, 68, 91))
            elevation = dp(3).toFloat()
        }

        touchControlLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(9), dp(9), dp(9))
        }

        val touchTopRow = horizontalRow()
        touchPad = makeText(
            "◉\n\nلوحة اللمس\nحرّك إصبعك لتحريك المؤشر\nانقر للاختيار",
            13f,
            whiteColor,
            true
        ).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(32, 52, 74), Color.rgb(22, 37, 55))
            ).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.rgb(57, 91, 120))
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setOnTouchListener { view, event -> handleTouchPad(view, event) }
        }
        touchTopRow.addView(touchPad, LinearLayout.LayoutParams(0, -1, 1f).apply {
            setMargins(0, 0, dp(7), dp(6))
        })

        verticalScrollStrip = makeText("↕\n\nتمرير", 12f, accentColor, true).apply {
            background = shape(Color.rgb(28, 48, 68), 16, Color.rgb(57, 91, 120))
            setOnTouchListener { view, event -> handleVerticalScroll(view, event) }
        }
        touchTopRow.addView(verticalScrollStrip, LinearLayout.LayoutParams(dp(52), -1).apply {
            setMargins(dp(2), 0, 0, dp(6))
        })
        touchControlLayout.addView(touchTopRow, LinearLayout.LayoutParams(-1, 0, 1f))

        horizontalScrollStrip = makeText("↔     تمرير أفقي     ↔", 11f, accentColor, true).apply {
            background = shape(Color.rgb(28, 48, 68), 15, Color.rgb(57, 91, 120))
            setOnTouchListener { view, event -> handleHorizontalScroll(view, event) }
        }
        touchControlLayout.addView(horizontalScrollStrip, LinearLayout.LayoutParams(-1, dp(42)).apply {
            setMargins(0, dp(1), 0, 0)
        })
        controlArea.addView(touchControlLayout, FrameLayout.LayoutParams(-1, -1).apply {
            setMargins(dp(5), dp(5), dp(5), dp(5))
        })

        // Circular four-way directional controller. HID key usages remain unchanged.
        navPad = FrameLayout(this).apply {
            visibility = View.GONE
        }
        val dial = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(22, 36, 53))
                setStroke(dp(2), Color.rgb(61, 91, 119))
            }
            elevation = dp(8).toFloat()
        }
        fun dialButton(symbol: String, action: () -> Unit): TextView {
            return makeText(symbol, 25f, whiteColor, true).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(39, 58, 79))
                    setStroke(dp(1), Color.rgb(75, 111, 142))
                }
                elevation = dp(5).toFloat()
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            }
        }
        dial.addView(dialButton("▲") { sendKey(0x52) }, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(12)
        })
        dial.addView(dialButton("◀") { sendKey(0x50) }, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(12)
        })
        dial.addView(dialButton("▶") { sendKey(0x4F) }, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = dp(12)
        })
        dial.addView(dialButton("▼") { sendKey(0x51) }, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(12)
        })
        dial.addView(makeText("OK", 16f, Color.WHITE, true).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(35, 111, 148))
                setStroke(dp(2), Color.rgb(105, 199, 238))
            }
            elevation = dp(7).toFloat()
            isClickable = true
            isFocusable = true
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> sendKeyDown(0x28)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> sendKeyUp()
                }
                true
            }
        }, FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER))

        navPad.addView(dial, FrameLayout.LayoutParams(dp(250), dp(250), Gravity.CENTER))
        controlArea.addView(navPad, FrameLayout.LayoutParams(-1, -1))
        root.addView(controlArea, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })

        // Air mouse and sensitivity
        val airPanel = horizontalRow().apply {
            background = shape(Color.rgb(18, 30, 45), 18, Color.rgb(42, 63, 84))
            setPadding(dp(7), dp(4), dp(9), dp(4))
        }
        airButton = makeButton("✣  Air Mouse") { toggleAirMouse() }.apply {
            background = shape(Color.rgb(31, 73, 98), 13, Color.rgb(70, 135, 171))
        }
        airPanel.addView(airButton, LinearLayout.LayoutParams(dp(126), dp(42)).apply {
            setMargins(dp(2), 0, dp(8), 0)
        })

        val sensitivityColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sensitivityLabel = makeText("حساسية الحركة 650", 10f, mutedColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
        }
        sensitivityColumn.addView(sensitivityLabel)
        val sensitivity = SeekBar(this).apply {
            max = 1000
            progress = 500
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    airSensitivity = 150f + progress * 1.0f
                    airMouse.pixelsPerRadian = airSensitivity
                    sensitivityLabel.text = "حساسية الحركة ${airSensitivity.toInt()}"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        sensitivityColumn.addView(sensitivity, LinearLayout.LayoutParams(-1, dp(25)))
        airPanel.addView(sensitivityColumn, LinearLayout.LayoutParams(0, -1, 1f))
        root.addView(airPanel, LinearLayout.LayoutParams(-1, dp(52)).apply {
            bottomMargin = dp(5)
        })

        airState = makeText("Air Mouse متوقف", 9f, mutedColor)
        root.addView(airState, LinearLayout.LayoutParams(-1, dp(15)))

        // Volume control
        val volumePanel = horizontalRow().apply {
            background = shape(Color.rgb(18, 30, 45), 17, Color.rgb(42, 63, 84))
            setPadding(dp(5), dp(2), dp(5), dp(2))
        }
        weightedButton(volumePanel, "−", 0.65f) { sendConsumer(0x00EA) }
        val mute = makeButton("كتم") { sendConsumer(0x00E2) }
        volumePanel.addView(mute, LinearLayout.LayoutParams(dp(54), -1).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        })
        volumeBar = SeekBar(this).apply {
            max = 100
            progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar?) { volumeStart = progress }
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    volumeProgress = progress
                }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val difference = volumeProgress - volumeStart
                    val steps = (abs(difference) / 5).coerceIn(0, 10)
                    repeat(steps) {
                        if (difference > 0) sendConsumer(0x00E9)
                        else if (difference < 0) sendConsumer(0x00EA)
                    }
                    volumeBar.progress = 50
                    volumeStart = 50
                    volumeProgress = 50
                }
            })
        }
        volumePanel.addView(volumeBar, LinearLayout.LayoutParams(0, -1, 2f).apply {
            setMargins(dp(4), 0, dp(4), 0)
        })
        weightedButton(volumePanel, "+", 0.65f) { sendConsumer(0x00E9) }
        root.addView(volumePanel, LinearLayout.LayoutParams(-1, dp(42)).apply {
            bottomMargin = dp(5)
        })

        // Media and keyboard shortcuts
        val mediaRow = horizontalRow()
        mediaRow.layoutParams = LinearLayout.LayoutParams(-1, dp(36)).apply {
            bottomMargin = dp(6)
        }
        weightedButton(mediaRow, "⏮") { sendConsumer(0x00B6) }
        weightedButton(mediaRow, "▶ / ⏸") { sendConsumer(0x00CD) }
        weightedButton(mediaRow, "⏭") { sendConsumer(0x00B5) }
        weightedButton(mediaRow, "⌨  كتابة") { showKeyboardDialog() }
        root.addView(mediaRow)

        // Fixed bottom navigation: home, back, D-pad, touchpad, menu.
        val bottomBar = horizontalRow().apply {
            background = shape(Color.rgb(18, 29, 43), 20, Color.rgb(54, 78, 101))
            setPadding(dp(3), dp(4), dp(3), dp(4))
            elevation = dp(5).toFloat()
        }
        holdConsumerButton(bottomBar, "⌂\nالرئيسية", 0x0223)
        val backItem = makeButton("‹\nرجوع") { sendConsumer(0x0224) }
        bottomBar.addView(backItem, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        })
        navModeButton = makeButton("✥\nالتنقل") { setControlMode(false) }
        bottomBar.addView(navModeButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        })
        touchModeButton = makeButton("◎\nاللمس") { setControlMode(true) }
        bottomBar.addView(touchModeButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        })
        val menuItem = makeButton("☰\nالقائمة") { sendConsumer(0x0040) }
        bottomBar.addView(menuItem, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        })
        root.addView(bottomBar, LinearLayout.LayoutParams(-1, dp(56)).apply {
            topMargin = dp(2)
        })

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
                dp(12),
                dp(8) + topBottom.first,
                dp(12),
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

        touchModeButton.setTextColor(
            if (useTouch) accentColor else whiteColor
        )

        navModeButton.setTextColor(
            if (!useTouch) accentColor else whiteColor
        )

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
                touchDownX = event.x
                touchDownY = event.y
                touchMoved = false
                touchRemainderX = 0f
                touchRemainderY = 0f
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val rawX =
                    (event.x - lastTouchX) * 1.8f + touchRemainderX
                val rawY =
                    (event.y - lastTouchY) * 1.8f + touchRemainderY

                val dx = rawX.toInt()
                val dy = rawY.toInt()

                touchRemainderX = rawX - dx
                touchRemainderY = rawY - dy

                if (abs(event.x - touchDownX) > touchSlop ||
                    abs(event.y - touchDownY) > touchSlop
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

            MotionEvent.ACTION_UP -> {
                view.parent.requestDisallowInterceptTouchEvent(false)

                if (!touchMoved) {
    sendMouse(0, 0, 1, 0)

    view.postDelayed({
        sendMouse(0, 0, 0, 0)
    }, 80)
                }

                view.performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                sendMouse(0, 0, 0, 0)
                touchMoved = true
                return true
            }
        }
        return true
    }

    private fun handleVerticalScroll(
        view: View,
        event: MotionEvent
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                verticalScrollLastY = event.y
                verticalScrollRemainder = 0f
                view.parent.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val delta = verticalScrollLastY - event.y
                val raw =
                    delta / dp(8).toFloat() + verticalScrollRemainder

                val steps = raw.toInt()
                verticalScrollRemainder = raw - steps

                if (steps != 0) {
                    sendMouse(0, 0, 0, steps)
                }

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

    private fun handleHorizontalScroll(
        view: View,
        event: MotionEvent
    ): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                horizontalScrollLastX = event.x
                horizontalScrollRemainder = 0f
                view.parent.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val delta = event.x - horizontalScrollLastX
                val raw =
                    delta / dp(8).toFloat() + horizontalScrollRemainder

                val steps = raw.toInt()
                horizontalScrollRemainder = raw - steps

                if (steps != 0) {
                    sendHorizontalScroll(steps)
                }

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
        if (hidService?.isConnected(device) != true) return

        var remaining = amount
        while (remaining != 0) {
            val step = remaining.coerceIn(-127, 127)
            hidService?.sendReport(device, 4, byteArrayOf(step.toByte()))
            remaining -= step
        }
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
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> sendKeyUp()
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
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> sendConsumerUp()
            }
            true
        }

        return button
    }

    private fun sendKeyDown(code: Int) {
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return

        hidService?.sendReport(
            device,
            2,
            byteArrayOf(0, 0, code.toByte(), 0, 0, 0, 0, 0)
        )
    }

    private fun sendKeyUp() {
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return
        hidService?.sendReport(device, 2, ByteArray(8))
    }

    private fun sendConsumerDown(usage: Int) {
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return

        hidService?.sendReport(
            device,
            3,
            byteArrayOf(
                (usage and 0xFF).toByte(),
                ((usage shr 8) and 0xFF).toByte()
            )
        )
    }

    private fun sendConsumerUp() {
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return
        hidService?.sendReport(device, 3, byteArrayOf(0, 0))
    }

    private fun toggleAirMouse() {
        if (!airMouseEnabled) {
            val device = host
            if (device == null || hidService?.isConnected(device) != true) {
                show("اتصل بالتلفزيون أولاً")
                return
            }

            if (!airMouse.start()) {
                show("مستشعر اتجاه الهاتف غير متاح")
                return
            }

            airMouseEnabled = true
            airMouse.active = true

            airButton.text = "إيقاف Air Mouse"
            airState.text = "حرّك الهاتف كالعصا نحو التلفزيون"
            airState.setTextColor(greenColor)
        } else {
            airMouseEnabled = false
            airMouse.stop()

            airButton.text = "تشغيل Air Mouse"
            airState.text = "Air Mouse متوقف"
            airState.setTextColor(mutedColor)
        }
    }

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
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val value = input.text.toString()
                    if (value.isNotEmpty()) {
                        sendText(value)
                        dialog.dismiss()
                    }
                }
        }

        dialog.show()
    }

        private fun hasBluetoothPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true

        val connectGranted =
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

        val advertiseGranted =
            checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED

        return connectGranted && advertiseGranted
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT < 31) return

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

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode != 100) return

        if (hasBluetoothPermissions()) {
            status.text = "تم منح صلاحيات Bluetooth"
            status.setTextColor(greenColor)
            registerHid()
        } else {
            show("يلزم السماح بصلاحيتي Bluetooth للاتصال")
            status.text = "صلاحيات Bluetooth غير مكتملة"
            status.setTextColor(mutedColor)
        }
    }

    private fun registerHid() {
        if (Build.VERSION.SDK_INT < 28) {
            show("يتطلب Android 9 أو أحدث")
            return
        }

        if (!hasBluetoothPermissions()) {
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
                startActivity(
                    Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                )
                return
            }

            status.text = "جارٍ تشغيل Bluetooth HID..."
            deviceChooserShown = false

            val serviceIntent =
                Intent(this, BluetoothHidService::class.java)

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
                startActivity(
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                )
                return
            }

            val prefs = getSharedPreferences(
                "xiaomi_air_remote",
                Context.MODE_PRIVATE
            )

            val savedAddress = prefs.getString("saved_tv_address", null)

            val savedDevice = devices.firstOrNull {
                it.address == savedAddress
            }

            if (savedDevice != null) {
                host = savedDevice
                status.text = "جارٍ الاتصال بالتلفزيون المحفوظ..."
                deviceChooserShown = true
                hidService?.connect(savedDevice)
                return
            }

            val names = devices.map { deviceName(it) }.toTypedArray()

            AlertDialog.Builder(this)
                .setTitle("اختر التلفزيون")
                .setItems(names) { _, which ->
                    val selected = devices[which]
                    host = selected

                    prefs.edit()
                        .putString("saved_tv_address", selected.address)
                        .apply()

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
        if (hidService?.isConnected(device) != true) return

        var remainingX = dx
        var remainingY = dy
        var remainingWheel = wheel
        var first = true

        do {
            val stepX = remainingX.coerceIn(-127, 127)
            val stepY = remainingY.coerceIn(-127, 127)
            val stepWheel = remainingWheel.coerceIn(-127, 127)
            hidService?.sendReport(
                device,
                1,
                byteArrayOf(
                    (if (first) buttons else 0).toByte(),
                    stepX.toByte(),
                    stepY.toByte(),
                    stepWheel.toByte()
                )
            )
            remainingX -= stepX
            remainingY -= stepY
            remainingWheel -= stepWheel
            first = false
        } while (remainingX != 0 || remainingY != 0 || remainingWheel != 0 || first)
    }

    private fun sendKey(code: Int, modifier: Int = 0) {
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return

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
        if (hidService?.isConnected(device) != true) return

        hidService?.sendReport(
            device,
            3,
            byteArrayOf(
                (usage and 0xFF).toByte(),
                ((usage shr 8) and 0xFF).toByte()
            )
        )

        hidService?.sendReport(
            device,
            3,
            byteArrayOf(0, 0)
        )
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


    private fun showWirelessAdbDialog() {
        val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(2))
        }

        fun addField(hintText: String, value: String, inputType: Int): EditText {
            val edit = EditText(this).apply {
                hint = hintText
                setText(value)
                textSize = 15f
                setSingleLine(true)
                this.inputType = inputType
                setTextColor(Color.WHITE)
                setHintTextColor(mutedColor)
            }
            form.addView(edit, LinearLayout.LayoutParams(-1, dp(52)))
            return edit
        }

        val hostInput = addField(
            "عنوان IP للتلفزيون",
            prefs.getString("wifi_host", "192.168.1.63") ?: "192.168.1.63",
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        )
        val pairingPortInput = addField(
            "منفذ الإقران",
            prefs.getString("wifi_pairing_port", "33369") ?: "33369",
            android.text.InputType.TYPE_CLASS_NUMBER
        )
        val connectPortInput = addField(
            "منفذ الاتصال",
            prefs.getString("wifi_connect_port", "43825") ?: "43825",
            android.text.InputType.TYPE_CLASS_NUMBER
        )
        val codeInput = addField(
            "رمز الاقتران (6 أرقام)",
            "",
            android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle("إقران التلفزيون عبر Wi-Fi")
            .setMessage("أدخل رمز الاقتران الظاهر على التلفزيون. لا تتم مشاركة الرمز أو حفظه.")
            .setView(form)
            .setPositiveButton("إقران واتصال", null)
            .setNegativeButton("إلغاء", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val hostAddress = hostInput.text.toString().trim()
                val pairingPort = pairingPortInput.text.toString().toIntOrNull()
                val connectPort = connectPortInput.text.toString().toIntOrNull()
                val pairingCode = codeInput.text.toString().trim()

                if (hostAddress.isBlank() ||
                    pairingPort == null || pairingPort !in 1..65535 ||
                    connectPort == null || connectPort !in 1..65535 ||
                    !pairingCode.matches(Regex("\\d{6}"))
                ) {
                    show("تحقق من عنوان IP والمنفذين ورمز الاقتران ذي 6 أرقام")
                    return@setOnClickListener
                }

                dialog.dismiss()
                pairWirelessAdb(hostAddress, pairingPort, connectPort, pairingCode)
            }
        }
        dialog.show()
    }

    private fun pairWirelessAdb(
        hostAddress: String,
        pairingPort: Int,
        connectPort: Int,
        pairingCode: String
    ) {
        wifiButton.isEnabled = false
        wifiButton.text = "جارٍ إقران التلفزيون عبر Wi-Fi..."
        show("جارٍ الإقران والاتصال. أبقِ الهاتف والتلفزيون على الشبكة نفسها.")

        Thread({
            try {
                val model = kotlinx.coroutines.runBlocking {
                    WirelessAdbManager(this@MainActivity)
                        .pairAndVerify(hostAddress, pairingPort, connectPort, pairingCode)
                }

                getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
                    .edit()
                    .putString("wifi_host", hostAddress)
                    .putString("wifi_pairing_port", pairingPort.toString())
                    .putString("wifi_connect_port", connectPort.toString())
                    .putBoolean("wifi_adb_paired", true)
                    .apply()

                runOnUiThread {
                    wifiButton.isEnabled = true
                    wifiButton.text = "Wi-Fi متصل • $hostAddress"
                    show("تم إقران التلفزيون بنجاح: " + model)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    wifiButton.isEnabled = true
                    wifiButton.text = "إعداد اتصال Wi-Fi بالتلفزيون"
                    show("تعذر الإقران أو الاتصال: " + (error.message ?: "خطأ غير معروف"))
                }
            }
        }, "XiaomiAirRemote-ADB-Pairing").start()
    }

    private fun show(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun releaseAllControls() {
        val device = host ?: return
        if (hidService?.isConnected(device) != true) return
        hidService?.sendReport(device, 1, byteArrayOf(0, 0, 0, 0))
        hidService?.sendReport(device, 2, ByteArray(8))
        hidService?.sendReport(device, 3, byteArrayOf(0, 0))
        hidService?.sendReport(device, 4, byteArrayOf(0))
    }

    private fun handleConnectionButton() {
        val device = host
        if (device != null && hidService?.isConnected(device) == true) {
            releaseAllControls()
            hidService?.disconnect(device)
            host = null
            deviceChooserShown = false
            status.text = "تم فصل الاتصال"
            status.setTextColor(mutedColor)
            connectButton.text = "اتصال"
            if (airMouseEnabled) toggleAirMouse()
        } else if (registered) {
            deviceChooserShown = false
            showBondedDevices()
        } else {
            registerHid()
        }
    }

    override fun onPause() {
        super.onPause()
        releaseAllControls()
        if (airMouseEnabled) toggleAirMouse()
    }

        override fun onDestroy() {
        airMouse.stop()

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

        if (isFinishing) {
            stopService(
                Intent(this, BluetoothHidService::class.java)
            )
        }

        super.onDestroy()
        }
}
