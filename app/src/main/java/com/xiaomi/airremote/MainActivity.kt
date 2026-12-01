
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
import android.view.inputmethod.InputMethodManager
import android.widget.*
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity(), SensorEventListener {

    private var hidService: BluetoothHidService? = null
    private var host: BluetoothDevice? = null
    private var registered = false
    private var serviceBound = false
    private var airMouseEnabled = false
    private var deviceChooserShown = false

    private var lastX = 0f
    private var lastY = 0f
    private var remainderX = 0f
    private var remainderY = 0f
    private var touchMoved = false
    private var downX = 0f
    private var downY = 0f
    private var lastSensorTimestamp = 0L
    private var airSensitivity = 420f

    private lateinit var status: TextView
    private lateinit var connectionInfo: TextView
    private lateinit var connectButton: TextView
    private lateinit var airButton: TextView
    private lateinit var sensitivityLabel: TextView
    private lateinit var sensorManager: SensorManager
    private lateinit var root: LinearLayout

    private val touchSlop by lazy {
        ViewConfiguration.get(this).scaledTouchSlop
    }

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
                            status.text = "HID جاهز — اختر التلفزيون"
                            status.setTextColor(green)
                            connectButton.text = "اختيار التلفزيون"
                            showBondedDevices()
                        } else {
                            status.text = "تسجيل HID غير مكتمل"
                            status.setTextColor(accent)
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
                                status.text = "متصل"
                                status.setTextColor(green)
                                connectionInfo.text = deviceName(device)
                                connectButton.text = "متصل بالتلفزيون"
                                show("تم اتصال Bluetooth")
                            }

                            BluetoothProfile.STATE_CONNECTING -> {
                                status.text = "جارٍ الاتصال..."
                                status.setTextColor(accent)
                            }

                            BluetoothProfile.STATE_DISCONNECTED -> {
                                if (host?.address == device.address) {
                                    host = null
                                }
                                status.text = "غير متصل"
                                status.setTextColor(accent)
                                connectionInfo.text = "Xiaomi Mi Box"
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
                status.text = "HID جاهز — اختر التلفزيون"
                showBondedDevices()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hidService?.setListener(null)
            hidService = null
            registered = false
            host = null
            status.text = "انقطع اتصال الخدمة"
            status.setTextColor(accent)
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
            if (stroke != 0) setStroke(dp(1), stroke)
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

    private fun card() = LinearLayout(this).apply {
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
        onAction: () -> Unit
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
            setOnClickListener { onAction() }
        }
    }

    private fun row() = LinearLayout(this).apply {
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
            line.addView(
                view,
                LinearLayout.LayoutParams(0, dp(height), 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
            )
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

        header.addView(
            text("Xiaomi Air Remote", 27f, white, true).apply {
                gravity = Gravity.CENTER
            }
        )

        header.addView(
            text("تحكم ذكي بالتلفزيون", 13f, muted).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(5), 0, dp(16))
            }
        )

        val statusRow = row()
        status = text("غير متصل", 15f, accent, true)
        statusRow.addView(status)
        header.addView(statusRow)
        root.addView(header)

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

        deviceCard.addView(
            connectButton,
            LinearLayout.LayoutParams(-1, dp(52))
        )
        root.addView(deviceCard)

        sectionTitle("الفأرة الحركية")
        val airCard = card()

        airCard.addView(
            text("حرّك الهاتف برفق لتحريك المؤشر", 14f, muted)
        )
        airCard.addView(space(8))

        sensitivityLabel = text(
            "حساسية الحركة: 420",
            13f,
            muted
        )
        airCard.addView(sensitivityLabel)

        val sensitivity = SeekBar(this).apply {
            max = 750
            progress = 270

            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        seekBar: SeekBar?,
                        progress: Int,
                        fromUser: Boolean
                    ) {
                        airSensitivity = (150 + progress).toFloat()
                        sensitivityLabel.text =
                            "حساسية الحركة: ${airSensitivity.toInt()}"
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                }
            )
        }

        airCard.addView(sensitivity)
        airCard.addView(space(8))

        airButton = action("تشغيل Air Mouse", 15f) {
            airMouseEnabled = !airMouseEnabled

            if (airMouseEnabled) {
                startGyroscope()
                if (airMouseEnabled) {
                    airButton.text = "إيقاف Air Mouse"
                }
            } else {
                stopGyroscope()
                airButton.text = "تشغيل Air Mouse"
            }
        }

        airCard.addView(
            airButton,
            LinearLayout.LayoutParams(-1, dp(50))
        )
        root.addView(airCard)

        sectionTitle("لوحة اللمس")
        val touchCard = card()

        val pad = TextView(this).apply {
            text = "منطقة التحكم باللمس\n\nاسحب لتحريك المؤشر واضغط للنقر"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(white)
            background = shape(Color.rgb(37, 43, 56), 20)
            setPadding(dp(12), dp(24), dp(12), dp(24))
            isClickable = true
            isFocusable = true

            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        view.parent.requestDisallowInterceptTouchEvent(true)
                        lastX = event.x
                        lastY = event.y
                        downX = event.x
                        downY = event.y
                        remainderX = 0f
                        remainderY = 0f
                        touchMoved = false
                        true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        view.parent.requestDisallowInterceptTouchEvent(true)

                        val rawDx =
                            (event.x - lastX) * 2.0f + remainderX
                        val rawDy =
                            (event.y - lastY) * 2.0f + remainderY

                        val dx = rawDx.toInt()
                        val dy = rawDy.toInt()

                        remainderX = rawDx - dx
                        remainderY = rawDy - dy

                        if (
                            abs(event.x - downX) > touchSlop ||
                            abs(event.y - downY) > touchSlop
                        ) {
                            touchMoved = true
                        }

                        if (dx != 0 || dy != 0) {
                            sendMouse(dx, dy, 0, 0)
                        }

                        lastX = event.x
                        lastY = event.y
                        true
                    }

                    MotionEvent.ACTION_UP -> {
                        view.parent.requestDisallowInterceptTouchEvent(false)

                        if (!touchMoved) {
                            sendMouse(0, 0, 1, 0)
                            sendMouse(0, 0, 0, 0)
                        }

                        view.performClick()
                        true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        view.parent.requestDisallowInterceptTouchEvent(false)
                        true
                    }

                    else -> true
                }
            }
        }

        touchCard.addView(
            pad,
            LinearLayout.LayoutParams(-1, dp(190))
        )
        root.addView(touchCard)

        sectionTitle("أزرار التنقل")
        val navCard = card()

        val upRow = row()
        upRow.addView(
            View(this),
            LinearLayout.LayoutParams(0, dp(52), 1f)
        )
        upRow.addView(
            action("⌃", 25f) { sendKey(0x52) },
            LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
        )
        upRow.addView(
            View(this),
            LinearLayout.LayoutParams(0, dp(52), 1f)
        )
        navCard.addView(upRow)

        addButtonRow(
            navCard,
            listOf(
                "‹" to { sendKey(0x50) },
                "OK" to { sendKey(0x28) },
                "›" to { sendKey(0x4F) }
            ),
            58
        )

        val downRow = row()
        downRow.addView(
            View(this),
            LinearLayout.LayoutParams(0, dp(52), 1f)
        )
        downRow.addView(
            action("⌄", 25f) { sendKey(0x51) },
            LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
        )
        downRow.addView(
            View(this),
            LinearLayout.LayoutParams(0, dp(52), 1f)
        )
        navCard.addView(downRow)

        addButtonRow(
            navCard,
            listOf(
                "⌂ الرئيسية" to { sendConsumer(0x0223) },
                "رجوع" to { sendConsumer(0x0224) },
                "القائمة" to { sendConsumer(0x0040) }
            ),
            52
        )

        root.addView(navCard)

        sectionTitle("الصوت والوسائط")
        val mediaCard = card()

        addButtonRow(
            mediaCard,
            listOf(
                "− الصوت" to { sendConsumer(0x00EA) },
                "كتم" to { sendConsumer(0x00E2) },
                "+ الصوت" to { sendConsumer(0x00E9) }
            )
        )

        addButtonRow(
            mediaCard,
            listOf(
                "⏮" to { sendConsumer(0x00B6) },
                "▶ / ⏸" to { sendConsumer(0x00CD) },
                "⏭" to { sendConsumer(0x00B5) }
            )
        )

        root.addView(mediaCard)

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

        keyboardCard.addView(
            textInput,
            LinearLayout.LayoutParams(-1, dp(54))
        )
        keyboardCard.addView(space(10))

        keyboardCard.addView(
            action("إرسال النص إلى التلفزيون", 15f) {
                val value = textInput.text.toString()

                if (value.isNotEmpty()) {
                    sendText(value)
                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                        .hideSoftInputFromWindow(textInput.windowToken, 0)
                }
            },
            LinearLayout.LayoutParams(-1, dp(50))
        )

        root.addView(keyboardCard)

        sectionTitle("الاتصال")
        val infoCard = card()
        infoCard.addView(text("Bluetooth HID", 16f, white, true))
        infoCard.addView(
            text(
                "يجب إقران الهاتف بالتلفزيون من إعدادات Bluetooth في Google TV أولاً. اتصال Wi-Fi غير مفعّل في هذا الإصدار.",
                13f,
                muted
            )
        )
        root.addView(infoCard)

        setContentView(scroll)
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
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        if (requestCode == 100) {
            val bluetoothGranted =
                Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

            if (bluetoothGranted) {
                show("تم منح صلاحيات Bluetooth")
            } else {
                show("يلزم السماح بصلاحية Bluetooth للاتصال")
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
                startActivity(
                    Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                )
                return
            }

            status.text = "جارٍ تشغيل خدمة Bluetooth HID..."
            status.setTextColor(accent)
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
                show(
                    "لا توجد أجهزة مقترنة. افتح إعدادات Bluetooth في التلفزيون واقرن الهاتف أولاً."
                )
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                return
            }

            val names = devices.map {
                deviceName(it)
            }.toTypedArray()

            AlertDialog.Builder(this)
                .setTitle("اختر التلفزيون")
                .setItems(names) { _, which ->
                    val selected = devices[which]
                    host = selected
                    connectionInfo.text = deviceName(selected)
                    status.text = "جارٍ الاتصال بالتلفزيون..."
                    status.setTextColor(accent)
                    hidService?.connect(selected)
                }
                .setNegativeButton("إلغاء", null)
                .show()

            deviceChooserShown = true

        } catch (e: SecurityException) {
            show("لا توجد صلاحية لقراءة أجهزة Bluetooth المقترنة")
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

        hidService?.sendReport(
            device,
            2,
            ByteArray(8)
        )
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
                in 'a'..'z' ->
                    code.code - 'a'.code + 0x04

                in '1'..'9' ->
                    code.code - '1'.code + 0x1E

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
            show(
                "الإرسال الحالي يدعم الأحرف الإنجليزية والأرقام الأساسية فقط"
            )
        }
    }

    private fun startGyroscope() {
        val sensor =
            sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        if (sensor == null) {
            airMouseEnabled = false
            airButton.text = "الجيروسكوب غير متاح"
            show("لم يتم العثور على جيروسكوب")
            return
        }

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

    override fun onSensorChanged(event: SensorEvent?) {
        if (!airMouseEnabled || host == null || event == null) return

        if (lastSensorTimestamp == 0L) {
            lastSensorTimestamp = event.timestamp
            return
        }

        val deltaSeconds =
            ((event.timestamp - lastSensorTimestamp) / 1_000_000_000f)
                .coerceIn(0f, 0.05f)

        lastSensorTimestamp = event.timestamp

        if (deltaSeconds <= 0f) return

        val deadZone = 0.035f

        val angularX =
            if (abs(event.values[1]) < deadZone) 0f
            else event.values[1]

        val angularY =
            if (abs(event.values[0]) < deadZone) 0f
            else event.values[0]

        val dx =
            (-angularX * deltaSeconds * airSensitivity).roundToInt()

        val dy =
            (angularY * deltaSeconds * airSensitivity).roundToInt()

        if (dx != 0 || dy != 0) {
            sendMouse(dx, dy, 0, 0)
        }
    }

    override fun onAccuracyChanged(
        sensor: Sensor?,
        accuracy: Int
    ) {}

    private fun deviceName(device: BluetoothDevice): String {
        return try {
            device.name ?: "Bluetooth device"
        } catch (_: Exception) {
            "Bluetooth device"
        }
    }

    private fun show(message: String) {
        Toast.makeText(
            this,
            message,
            Toast.LENGTH_LONG
        ).show()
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
