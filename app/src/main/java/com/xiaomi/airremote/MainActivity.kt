
package com.xiaomi.airremote

import android.Manifest
import android.app.Activity
import android.bluetooth.*
import android.content.Context
import android.content.Intent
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
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.util.concurrent.Executor
import kotlin.math.abs

class MainActivity : Activity(), SensorEventListener {

    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var registered = false
    private var airMouseEnabled = false
    private var lastX = 0f
    private var lastY = 0f

    private lateinit var status: TextView
    private lateinit var connectionInfo: TextView
    private lateinit var connectButton: TextView
    private lateinit var airButton: TextView
    private lateinit var sensorManager: SensorManager
    private lateinit var root: LinearLayout

    private val executor = Executor { runOnUiThread(it) }

    private val bg = Color.rgb(16, 18, 24)
    private val cardColor = Color.rgb(29, 33, 43)
    private val buttonColor = Color.rgb(43, 49, 63)
    private val accent = Color.rgb(138, 180, 248)
    private val white = Color.rgb(245, 247, 252)
    private val muted = Color.rgb(166, 176, 194)
    private val green = Color.rgb(129, 201, 149)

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

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(
            pluggedDevice: BluetoothDevice?,
            isRegistered: Boolean
        ) {
            runOnUiThread {
                registered = isRegistered
                status.text = if (isRegistered) "جاهز للاقتران" else "غير متصل"
                connectButton.text =
                    if (isRegistered) "HID جاهز — افتح Bluetooth في التلفزيون"
                    else "تفعيل Bluetooth والاتصال"
            }
        }

        override fun onConnectionStateChanged(
            device: BluetoothDevice,
            state: Int
        ) {
            runOnUiThread {
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        host = device
                        status.text = "متصل"
                        status.setTextColor(green)
                        connectionInfo.text = deviceName(device)
                    }
                    BluetoothProfile.STATE_CONNECTING -> {
                        status.text = "جارٍ الاتصال..."
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        host = null
                        status.text = "غير متصل"
                        status.setTextColor(accent)
                        connectionInfo.text = "Xiaomi Mi Box"
                    }
                }
            }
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
        radius: Int = 20,
        stroke: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke != 0) {
                setStroke(dp(1), stroke)
            }
        }
    }

    private fun text(
        value: String,
        size: Float,
        color: Int = white,
        bold: Boolean = false
    ) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun space(height: Int) =
        View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(height))
        }

    private fun card(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = shape(cardColor, 24)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(14)
            }
        }

    private fun sectionTitle(value: String) {
        val title = text(value, 14f, muted, true)
        title.setPadding(dp(4), dp(8), dp(4), dp(10))
        root.addView(title)
    }

    private fun action(
        value: String,
        size: Float = 17f,
        action: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = value
            textSize = size
            setTextColor(white)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            background = shape(buttonColor, 18)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }
    }

    private fun row(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

    private fun addButtonRow(
        parent: LinearLayout,
        items: List<Pair<String, () -> Unit>>,
        height: Int = 54
    ) {
        val line = row()
        items.forEach { item ->
            val view = action(item.first, 16f, item.second)
            line.addView(view, LinearLayout.LayoutParams(0, dp(height), 1f).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            })
        }
        parent.addView(line)
    }

    private fun buildInterface() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
            setBackgroundColor(bg)
        }

        val scroll = ScrollView(this).apply {
            clipToPadding = false
            isFillViewport = true
            addView(root)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(22))
        }

        header.addView(text("Xiaomi Air Remote", 27f, white, true).apply {
            gravity = Gravity.CENTER
        })
        header.addView(text("تحكم ذكي بالتلفزيون", 13f, muted).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, dp(16))
        })

        val statusRow = row()
        status = text("غير متصل", 15f, accent, true)
        statusRow.addView(status)
        header.addView(statusRow)
        root.addView(header)

        // Device card
        val deviceCard = card()
        deviceCard.addView(text("جهاز التحكم", 13f, muted))
        deviceCard.addView(space(5))
        deviceCard.addView(text("Xiaomi Mi Box S", 20f, white, true))
        connectionInfo = text("بانتظار الاتصال", 13f, muted)
        deviceCard.addView(connectionInfo)
        deviceCard.addView(space(14))

        connectButton = action("تفعيل Bluetooth والاتصال", 15f) {
            registerHid()
        }
        deviceCard.addView(connectButton, LinearLayout.LayoutParams(-1, dp(52)))
        root.addView(deviceCard)

        // Air mouse
        sectionTitle("الفأرة الحركية")
        val airCard = card()
        airCard.addView(text("حرّك هاتفك لتحريك المؤشر على الشاشة", 14f, muted))
        airCard.addView(space(12))
        airButton = action("تشغيل Air Mouse", 15f) {
            airMouseEnabled = !airMouseEnabled
            if (airMouseEnabled) {
                startGyroscope()
                airButton.text = "إيقاف Air Mouse"
            } else {
                stopGyroscope()
                airButton.text = "تشغيل Air Mouse"
            }
        }
        airCard.addView(airButton, LinearLayout.LayoutParams(-1, dp(50)))
        root.addView(airCard)

        // Touchpad
        sectionTitle("لوحة اللمس")
        val touchCard = card()
        val pad = TextView(this).apply {
            text = "منطقة التحكم باللمس\n\nاسحب لتحريك المؤشر واضغط للنقر"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(white)
            background = shape(Color.rgb(37, 43, 56), 20)
            setPadding(dp(12), dp(24), dp(12), dp(24))

            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        lastX = event.x
                        lastY = event.y
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ((event.x - lastX) * 1.5f).toInt()
                        val dy = ((event.y - lastY) * 1.5f).toInt()
                        sendMouse(dx, dy, 0, 0)
                        lastX = event.x
                        lastY = event.y
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        sendMouse(0, 0, 1, 0)
                        sendMouse(0, 0, 0, 0)
                        true
                    }
                    else -> true
                }
            }
        }
        touchCard.addView(pad, LinearLayout.LayoutParams(-1, dp(175)))
        root.addView(touchCard)

        // D-pad
        sectionTitle("أزرار التنقل")
        val navCard = card()

        val upRow = row()
        upRow.addView(View(this), LinearLayout.LayoutParams(0, dp(52), 1f))
        upRow.addView(action("⌃", 25f) { sendKey(0x52) },
            LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            })
        upRow.addView(View(this), LinearLayout.LayoutParams(0, dp(52), 1f))
        navCard.addView(upRow)

        addButtonRow(navCard, listOf(
            "‹" to { sendKey(0x50) },
            "OK" to { sendKey(0x28) },
            "›" to { sendKey(0x4F) }
        ), 58)

        val downRow = row()
        downRow.addView(View(this), LinearLayout.LayoutParams(0, dp(52), 1f))
        downRow.addView(action("⌄", 25f) { sendKey(0x51) },
            LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            })
        downRow.addView(View(this), LinearLayout.LayoutParams(0, dp(52), 1f))
        navCard.addView(downRow)

        addButtonRow(navCard, listOf(
            "⌂ الرئيسية" to { sendKey(0x4A) },
            "رجوع" to { sendKey(0x29) },
            "القائمة" to { sendKey(0x65) }
        ), 50)
        root.addView(navCard)

        // Volume and media
        sectionTitle("الصوت والوسائط")
        val mediaCard = card()
        addButtonRow(mediaCard, listOf(
            "− الصوت" to { sendConsumer(0x00EA) },
            "كتم" to { sendConsumer(0x00E2) },
            "+ الصوت" to { sendConsumer(0x00E9) }
        ))
        addButtonRow(mediaCard, listOf(
            "⏮" to { sendConsumer(0x00B6) },
            "▶ / ⏸" to { sendConsumer(0x00CD) },
            "⏭" to { sendConsumer(0x00B5) }
        ))
        root.addView(mediaCard)

        // Keyboard
        sectionTitle("لوحة المفاتيح")
        val keyboardCard = card()
        val textInput = EditText(this).apply {
            hint = "اكتب النص هنا"
            setHintTextColor(muted)
            setTextColor(white)
            textSize = 16f
            setSingleLine(true)
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            background = shape(Color.rgb(37, 43, 56), 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        keyboardCard.addView(textInput, LinearLayout.LayoutParams(-1, dp(54)))
        keyboardCard.addView(space(10))
        keyboardCard.addView(action("إرسال النص إلى التلفزيون", 15f) {
            val value = textInput.text.toString()
            if (value.isNotEmpty()) {
                sendText(value)
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(textInput.windowToken, 0)
            }
        }, LinearLayout.LayoutParams(-1, dp(50)))
        root.addView(keyboardCard)

        // Connection details
        sectionTitle("الاتصال")
        val infoCard = card()
        infoCard.addView(text("Bluetooth HID", 16f, white, true))
        infoCard.addView(text(
            "الاتصال عبر Wi-Fi غير مفعّل بعد، ويتطلب تنفيذ بروتوكول Android TV Remote والاقتران.",
            13f, muted
        ))
        root.addView(infoCard)

        setContentView(scroll)
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            val permissions = arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
            val missing = permissions.filter {
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                requestPermissions(missing.toTypedArray(), 100)
            }
        }
    }

    private fun registerHid() {
        if (Build.VERSION.SDK_INT < 28) {
            show("يتطلب Android 9 أو أحدث")
            return
        }

        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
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

            status.text = "جارٍ تجهيز الاتصال..."

            val opened = adapter.getProfileProxy(
                this,
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(
                        profile: Int,
                        proxy: BluetoothProfile
                    ) {
                        if (profile != BluetoothProfile.HID_DEVICE) return

                        hid = proxy as BluetoothHidDevice
                        val settings = BluetoothHidDeviceAppSdpSettings(
                            "Xiaomi Air Remote",
                            "Wireless Remote, Mouse and Keyboard",
                            "Xiaomi Air Remote",
                            BluetoothHidDevice.SUBCLASS1_COMBO,
                            descriptor
                        )

                        val accepted = hid?.registerApp(
                            settings, null, null, executor, callback
                        ) ?: false

                        status.text = if (accepted) {
                            "جارٍ تسجيل Bluetooth HID..."
                        } else {
                            "تعذّر تسجيل HID"
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        hid = null
                        host = null
                        registered = false
                        status.text = "انقطع اتصال Bluetooth"
                    }
                },
                BluetoothProfile.HID_DEVICE
            )

            if (!opened) status.text = "ملف HID غير متاح حالياً"

        } catch (e: SecurityException) {
            show("تحقق من صلاحيات Bluetooth")
        } catch (e: Exception) {
            show("تعذّر بدء Bluetooth: ${e.message}")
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
        try {
            hid?.sendReport(device, 1, report)
        } catch (_: Exception) {}
    }

    private fun sendKey(code: Int, modifier: Int = 0) {
        val device = host ?: return
        try {
            hid?.sendReport(device, 2, byteArrayOf(
                modifier.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0
            ))
            hid?.sendReport(device, 2, ByteArray(8))
        } catch (_: Exception) {}
    }

    private fun sendConsumer(usage: Int) {
        val device = host ?: return
        try {
            hid?.sendReport(device, 3, byteArrayOf(
                (usage and 0xFF).toByte(),
                ((usage shr 8) and 0xFF).toByte()
            ))
            hid?.sendReport(device, 3, byteArrayOf(0, 0))
        } catch (_: Exception) {}
    }

    private fun sendText(value: String) {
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
            if (key != 0) sendKey(key, if (shift) 0x02 else 0)
        }
    }

    private fun startGyroscope() {
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (sensor == null) {
            airMouseEnabled = false
            airButton.text = "الجيروسكوب غير متاح"
            show("لم يتم العثور على جيروسكوب")
            return
        }
        sensorManager.registerListener(
            this, sensor, SensorManager.SENSOR_DELAY_GAME
        )
    }

    private fun stopGyroscope() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!airMouseEnabled || host == null || event == null) return
        val dx = (-event.values[1] * 18f).toInt()
        val dy = (event.values[0] * 18f).toInt()
        if (abs(dx) + abs(dy) > 0) sendMouse(dx, dy, 0, 0)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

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
            hid?.unregisterApp()
        } catch (_: Exception) {}
        try {
            BluetoothAdapter.getDefaultAdapter()?.closeProfileProxy(
                BluetoothProfile.HID_DEVICE, hid
            )
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
