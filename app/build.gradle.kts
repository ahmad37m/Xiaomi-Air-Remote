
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
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executor

class MainActivity : Activity() {

    private var hid: BluetoothHidDevice? = null
    private var connectedHost: BluetoothDevice? = null

    private lateinit var status: TextView
    private lateinit var details: TextView
    private lateinit var connectButton: Button

    private val mainExecutor: Executor by lazy {
        Executor { runOnUiThread(it) }
    }

    private val reportDescriptor = byteArrayOf(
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

        0x05, 0x01, 0x09, 0x06, 0xA1.toByte(), 0x01,
        0x85.toByte(), 0x02, 0x05, 0x07, 0x19, 0xE0.toByte(),
        0x29, 0xE7.toByte(), 0x15, 0x00, 0x25, 0x01,
        0x75, 0x01, 0x95.toByte(), 0x08, 0x81.toByte(), 0x02,
        0x95.toByte(), 0x01, 0x75, 0x08, 0x81.toByte(), 0x01,
        0x95.toByte(), 0x06, 0x75, 0x08, 0x15, 0x00,
        0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65,
        0x81.toByte(), 0x00, 0xC0.toByte()
    )

    private val hidCallback = object : BluetoothHidDevice.Callback() {

        override fun onAppStatusChanged(
            pluggedDevice: BluetoothDevice?,
            registered: Boolean
        ) {
            runOnUiThread {
                status.text = if (registered) {
                    "HID جاهز — الهاتف يظهر كفأرة وكيبورد"
                } else {
                    "تعذّر تسجيل HID"
                }
                connectButton.isEnabled = registered
            }
        }

        override fun onConnectionStateChanged(
            device: BluetoothDevice,
            state: Int
        ) {
            runOnUiThread {
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        connectedHost = device
                        status.text = "متصل عبر Bluetooth"
                        details.text = "الجهاز: ${safeName(device)}"
                    }

                    BluetoothProfile.STATE_CONNECTING -> {
                        status.text = "جارٍ الاتصال..."
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        connectedHost = null
                        status.text = "غير متصل — HID مسجل"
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
        buildUi()
        requestBluetoothPermissions()
    }

    private fun buildUi() {
        val bg = Color.rgb(14, 16, 20)
        val panel = Color.rgb(31, 35, 43)
        val white = Color.WHITE
        val muted = Color.rgb(170, 178, 190)

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 32, 24, 24)
            setBackgroundColor(bg)
        }

        val title = TextView(this).apply {
            text = "Xiaomi Air Remote"
            textSize = 25f
            setTextColor(white)
            gravity = Gravity.CENTER
        }

        status = TextView(this).apply {
            text = "جاهز لبدء اختبار Bluetooth HID"
            textSize = 16f
            setTextColor(Color.rgb(116, 220, 160))
            gravity = Gravity.CENTER
            setPadding(8, 22, 8, 8)
        }

        details = TextView(this).apply {
            text = "المرحلة الأولى: اختبار اتصال الهاتف كفأرة Bluetooth"
            textSize = 13f
            setTextColor(muted)
            gravity = Gravity.CENTER
            setPadding(8, 4, 8, 18)
        }

        connectButton = button("تفعيل Bluetooth HID", panel, white).apply {
            setOnClickListener { registerHid() }
        }

        val discoverButton = button(
            "اجعل الهاتف قابلاً للاكتشاف",
            panel,
            white
        ).apply {
            setOnClickListener {
                try {
                    startActivity(
                        Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                            .putExtra(
                                BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
                                300
                            )
                    )
                } catch (_: Exception) {
                    toast("تعذّر فتح إعداد قابلية الاكتشاف")
                }
            }
        }

        val pad = TextView(this).apply {
            text = "منطقة اختبار الفأرة\nاسحب إصبعك هنا لتحريك المؤشر على التلفزيون"
            textSize = 16f
            setTextColor(white)
            gravity = Gravity.CENTER
            setBackgroundColor(panel)
            setPadding(12, 28, 12, 28)

            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        lastX = event.x
                        lastY = event.y
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.x - lastX).toInt().coerceIn(-100, 100)
                        val dy = (event.y - lastY).toInt().coerceIn(-100, 100)

                        sendMouse(dx, dy, 0, 0)

                        lastX = event.x
                        lastY = event.y
                    }
                }
                true
            }
        }

        val clickButton = button("نقرة يسار", panel, white).apply {
            setOnClickListener {
                sendMouse(0, 0, 1, 0)
                sendMouse(0, 0, 0, 0)
            }
        }

        val enterButton = button("إرسال Enter", panel, white).apply {
            setOnClickListener {
                sendKey(0x28)
                sendKey(0)
            }
        }

        val note = TextView(this).apply {
            text = "ملاحظة: لا يفصل هذا الاختبار الريموت الأصلي ولا يغيّر إعدادات التلفزيون. لا نعتبر الاختبار ناجحاً حتى يظهر المؤشر ويتحرك فعلياً على شاشة Xiaomi Box."
            textSize = 12f
            setTextColor(muted)
            setPadding(4, 18, 4, 4)
        }

        listOf(
            title,
            status,
            details,
            connectButton,
            discoverButton,
            pad,
            clickButton,
            enterButton,
            note
        ).forEach {
            page.addView(
                it,
                LinearLayout.LayoutParams(
                    -1,
                    if (it === pad) 190
                    else LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 12
                }
            )
        }

        setContentView(page)
    }

    private var lastX = 0f
    private var lastY = 0f

    private fun button(
        label: String,
        color: Int,
        textColor: Int
    ) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(textColor)
        setBackgroundColor(color)
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            val needed = arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ).filter {
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }

            if (needed.isNotEmpty()) {
                requestPermissions(needed.toTypedArray(), 100)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        if (
            requestCode == 100 &&
            grantResults.any { it != PackageManager.PERMISSION_GRANTED }
        ) {
            status.text = "يلزم السماح بصلاحيات Bluetooth لإكمال الاختبار"
        }
    }

    private fun registerHid() {
        if (Build.VERSION.SDK_INT < 28) {
            status.text = "هذا الهاتف يحتاج Android 9 أو أحدث"
            return
        }

        val adapter = BluetoothAdapter.getDefaultAdapter()

        if (adapter == null) {
            status.text = "Bluetooth غير متاح"
            return
        }

        if (!adapter.isEnabled) {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }

        status.text = "جارٍ تجهيز Bluetooth HID..."

        val ok = adapter.getProfileProxy(
            this,
            object : BluetoothProfile.ServiceListener {

                override fun onServiceConnected(
                    profile: Int,
                    proxy: BluetoothProfile
                ) {
                    if (profile != BluetoothProfile.HID_DEVICE) return

                    hid = proxy as BluetoothHidDevice

                    val sdp = BluetoothHidDeviceAppSdpSettings(
                        "Xiaomi Air Remote",
                        "Bluetooth Air Mouse and Keyboard",
                        "Xiaomi Air Remote",
                        BluetoothHidDevice.SUBCLASS1_COMBO,
                        reportDescriptor
                    )

                    val registered = hid?.registerApp(
                        sdp,
                        null,
                        null,
                        mainExecutor,
                        hidCallback
                    ) ?: false

                    status.text = if (registered) {
                        "تم طلب تسجيل HID — انتظر تأكيد النظام"
                    } else {
                        "فشل طلب تسجيل HID"
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    hid = null
                    connectedHost = null
                    status.text = "انقطع ملف Bluetooth HID"
                }
            },
            BluetoothProfile.HID_DEVICE
        )

        if (!ok) {
            status.text = "تعذّر فتح ملف HID في النظام"
        }
    }

    private fun sendMouse(
        dx: Int,
        dy: Int,
        buttons: Int,
        wheel: Int
    ) {
        val device = connectedHost ?: return
        val report = byteArrayOf(
            buttons.toByte(),
            dx.toByte(),
            dy.toByte(),
            wheel.toByte()
        )

        try {
            hid?.sendReport(device, 1, report)
        } catch (_: SecurityException) {
        }
    }

    private fun sendKey(keyCode: Int) {
        val device = connectedHost ?: return

        val report = byteArrayOf(
            0,
            0,
            keyCode.toByte(),
            0,
            0,
            0,
            0,
            0
        )

        try {
            hid?.sendReport(device, 2, report)

            if (keyCode != 0) {
                hid?.sendReport(device, 2, ByteArray(8))
            }
        } catch (_: SecurityException) {
        }
    }

    private fun safeName(device: BluetoothDevice): String {
        return try {
            device.name ?: "Bluetooth Host"
        } catch (_: SecurityException) {
            "Bluetooth Host"
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onDestroy() {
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
