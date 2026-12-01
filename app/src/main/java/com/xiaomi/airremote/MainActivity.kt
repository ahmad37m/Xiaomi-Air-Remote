
package com.xiaomi.airremote

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.content.Context
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
    private lateinit var connectButton: Button
    private lateinit var airButton: Button
    private lateinit var sensorManager: SensorManager

    private val executor = Executor { runOnUiThread(it) }

    private val bg = Color.rgb(14, 16, 22)
    private val panel = Color.rgb(31, 35, 45)
    private val accent = Color.rgb(100, 160, 255)
    private val white = Color.WHITE
    private val muted = Color.rgb(170, 180, 195)

    private val descriptor = byteArrayOf(
        // Mouse report ID 1
        0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01,
        0x85.toByte(), 0x01, 0x09, 0x01, 0xA1.toByte(), 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03,
        0x15, 0x00, 0x25, 0x01, 0x95.toByte(), 0x03,
        0x75, 0x01, 0x81.toByte(), 0x02,
        0x95.toByte(), 0x01, 0x75, 0x05, 0x81.toByte(), 0x01,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
        0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08,
        0x95.toByte(), 0x03, 0x81.toByte(), 0x06,
        0xC0.toByte(), 0xC0.toByte(),

        // Keyboard report ID 2
        0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01,
        0x85.toByte(), 0x02, 0x05, 0x07,
        0x19, 0xE0.toByte(), 0x29, 0xE7.toByte(),
        0x15, 0x00, 0x25, 0x01, 0x75, 0x01,
        0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
        0x95.toByte(), 0x01, 0x75, 0x08,
        0x81.toByte(), 0x01,
        0x95.toByte(), 0x06, 0x75, 0x08,
        0x15, 0x00, 0x25, 0x65, 0x05, 0x07,
        0x19, 0x00, 0x29, 0x65, 0x81.toByte(), 0x00,
        0xC0.toByte(),

        // Consumer controls report ID 3
        0x05, 0x0C, 0x09, 0x01, 0xA1.toByte(), 0x01,
        0x85.toByte(), 0x03, 0x15, 0x00, 0x26,
        0xFF.toByte(), 0x03, 0x19, 0x00, 0x2A,
        0xFF.toByte(), 0x03, 0x75, 0x10,
        0x95.toByte(), 0x01, 0x81.toByte(), 0x00,
        0xC0.toByte()
    )

    private val callback = object : BluetoothHidDevice.Callback() {

        override fun onAppStatusChanged(
            pluggedDevice: BluetoothDevice?,
            isRegistered: Boolean
        ) {
            runOnUiThread {
                registered = isRegistered
                status.text = if (isRegistered) {
                    "Bluetooth HID جاهز"
                } else {
                    "Bluetooth HID غير مسجل"
                }
                connectButton.isEnabled = isRegistered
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
                        status.text = "متصل بالتلفزيون"
                        connectionInfo.text = "الجهاز: ${deviceName(device)}"
                    }

                    BluetoothProfile.STATE_CONNECTING -> {
                        status.text = "جارٍ الاتصال..."
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        host = null
                        status.text = "انقطع الاتصال"
                        connectionInfo.text = "أعد الاتصال من إعدادات Bluetooth"
                    }

                    BluetoothProfile.STATE_DISCONNECTING -> {
                        status.text = "جارٍ قطع الاتصال..."
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        buildInterface()
        requestBluetoothPermissions()
    }

    private fun buildInterface() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 24, 20, 28)
            setBackgroundColor(bg)
        }

        val scroll = ScrollView(this)
        scroll.addView(page)

        page.addView(label("Xiaomi Air Remote", 27, white, true))
        page.addView(label("SMART REMOTE CONTROL", 11, muted, true))

        status = label("غير متصل", 16, accent, true)
        page.addView(status)

        connectionInfo = label("اتصل بجهاز Xiaomi Mi Box", 12, muted, true)
        page.addView(connectionInfo)

        connectButton = button("تفعيل Bluetooth والاتصال")
        connectButton.setOnClickListener { registerHid() }
        page.addView(connectButton)

        page.addView(section("AIR MOUSE"))

        airButton = button("تشغيل الفأرة الحركية")
        airButton.setOnClickListener {
            airMouseEnabled = !airMouseEnabled
            airButton.text = if (airMouseEnabled) {
                startGyroscope()
                "إيقاف الفأرة الحركية"
            } else {
                stopGyroscope()
                "تشغيل الفأرة الحركية"
            }
        }
        page.addView(airButton)

        page.addView(section("TOUCHPAD"))

        val pad = TextView(this).apply {
            text = "منطقة التحكم باللمس\n\nاسحب لتحريك المؤشر • اضغط للنقر"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(white)
            setBackgroundColor(panel)
            setPadding(10, 35, 10, 35)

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
        page.addView(pad, matchHeight(190))

        page.addView(section("NAVIGATION"))

        val row1 = horizontal()
        row1.addView(button("⌂\nHome") {
            sendKey(0x4A)
        }, weight())

        row1.addView(button("↑") {
            sendKey(0x52)
        }, weight())

        row1.addView(button("↩\nBack") {
            sendKey(0x29)
        }, weight())
        page.addView(row1)

        val row2 = horizontal()
        row2.addView(button("←") {
            sendKey(0x50)
        }, weight())

        row2.addView(button("OK") {
            sendKey(0x28)
        }, weight())

        row2.addView(button("→") {
            sendKey(0x4F)
        }, weight())
        page.addView(row2)

        val row3 = horizontal()
        row3.addView(button("Menu") {
            sendKey(0x65)
        }, weight())

        row3.addView(button("↓") {
            sendKey(0x51)
        }, weight())

        row3.addView(button("Enter") {
            sendKey(0x28)
        }, weight())
        page.addView(row3)

        page.addView(section("VOLUME & MEDIA"))

        val row4 = horizontal()
        row4.addView(button("VOL −") {
            sendConsumer(0x00EA)
        }, weight())

        row4.addView(button("MUTE") {
            sendConsumer(0x00E2)
        }, weight())

        row4.addView(button("VOL +") {
            sendConsumer(0x00E9)
        }, weight())
        page.addView(row4)

        val row5 = horizontal()
        row5.addView(button("⏮") {
            sendConsumer(0x00B6)
        }, weight())

        row5.addView(button("▶ / ⏸") {
            sendConsumer(0x00CD)
        }, weight())

        row5.addView(button("⏭") {
            sendConsumer(0x00B5)
        }, weight())
        page.addView(row5)

        page.addView(section("KEYBOARD"))

        val textInput = EditText(this).apply {
            hint = "اكتب النص هنا"
            setHintTextColor(muted)
            setTextColor(white)
            textSize = 16f
            setSingleLine(true)
            setBackgroundColor(panel)
            setPadding(14, 12, 14, 12)
        }
        page.addView(textInput, matchHeight(55))

        page.addView(button("إرسال النص إلى التلفزيون") {
            val text = textInput.text.toString()
            if (text.isNotEmpty()) {
                sendText(text)
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(textInput.windowToken, 0)
            }
        })

        page.addView(section("CONNECTION"))

        page.addView(label(
            "الاتصال الأساسي: Bluetooth HID\n" +
            "الاتصال عبر Wi-Fi يحتاج تنفيذ بروتوكول Android TV Remote والاقتران الخاص به.",
            12, muted, false
        ))

        page.addView(label(
            "لا يقوم التطبيق بتغيير إعدادات التلفزيون أو تعطيل تطبيقاته.",
            11, muted, true
        ))

        setContentView(scroll)
    }

    private fun label(
        value: String,
        size: Int,
        color: Int,
        centered: Boolean
    ) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        gravity = if (centered) Gravity.CENTER else Gravity.START
        setPadding(6, 12, 6, 12)
    }

    private fun section(value: String) = TextView(this).apply {
        text = value
        textSize = 13f
        setTextColor(accent)
        setPadding(4, 22, 4, 8)
    }

    private fun button(
        value: String,
        action: (() -> Unit)? = null
    ) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 14f
        setTextColor(white)
        setBackgroundColor(panel)
        if (action != null) setOnClickListener { action() }
    }

    private fun horizontal() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }

    private fun weight() = LinearLayout.LayoutParams(
        0, 58, 1f
    ).apply {
        setMargins(4, 4, 4, 4)
    }

    private fun matchHeight(height: Int) =
        LinearLayout.LayoutParams(-1, height).apply {
            setMargins(0, 5, 0, 8)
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
                startActivity(
                    Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                )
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
                            settings,
                            null,
                            null,
                            executor,
                            callback
                        ) ?: false

                        status.text = if (accepted) {
                            "تم طلب التسجيل، انتظر تأكيد النظام"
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

            if (!opened) {
                status.text = "الهاتف لا يتيح ملف HID حالياً"
            }
        } catch (e: SecurityException) {
            show("تحقق من صلاحيات Bluetooth")
        } catch (e: Exception) {
            show("تعذّر بدء Bluetooth: ${e.message}")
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

        try {
            hid?.sendReport(device, 1, report)
        } catch (_: Exception) {
        }
    }

    private fun sendKey(code: Int, modifier: Int = 0) {
        val device = host ?: return

        try {
            hid?.sendReport(
                device,
                2,
                byteArrayOf(
                    modifier.toByte(), 0,
                    code.toByte(), 0, 0, 0, 0, 0
                )
            )

            hid?.sendReport(device, 2, ByteArray(8))
        } catch (_: Exception) {
        }
    }

    private fun sendConsumer(usage: Int) {
        val device = host ?: return

        try {
            hid?.sendReport(
                device,
                3,
                byteArrayOf(
                    (usage and 0xFF).toByte(),
                    ((usage shr 8) and 0xFF).toByte()
                )
            )

            hid?.sendReport(device, 3, byteArrayOf(0, 0))
        } catch (_: Exception) {
        }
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

            if (key != 0) {
                sendKey(key, if (shift) 0x02 else 0)
            }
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
            this,
            sensor,
            SensorManager.SENSOR_DELAY_GAME
        )
    }

    private fun stopGyroscope() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!airMouseEnabled || host == null || event == null) return

        val sensitivity = 18f
        val dx = (-event.values[1] * sensitivity).toInt()
        val dy = (event.values[0] * sensitivity).toInt()

        if (abs(dx) + abs(dy) > 0) {
            sendMouse(dx, dy, 0, 0)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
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
            hid?.unregisterApp()
        } catch (_: Exception) {
        }
        try {
            BluetoothAdapter.getDefaultAdapter()?.closeProfileProxy(
                BluetoothProfile.HID_DEVICE,
                hid
            )
        } catch (_: Exception) {
        }
        super.onDestroy()
    }
}
