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

class MainActivity : Activity(), SensorEventListener 
        controlArea.addView(
            touchControlLayout,
            FrameLayout.LayoutParams(-1, -1)
        )

        navPad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        val topRow = horizontalRow()
        val middleRow = horizontalRow()
        val bottomRow = horizontalRow()

        weightedButton(topRow, "↑") { sendKey(0x52) }
        weightedButton(middleRow, "←") { sendKey(0x50) }
        holdKeyButton(middleRow, "OK", 1.2f, 0x28)
        weightedButton(middleRow, "→") { sendKey(0x4F) }
        weightedButton(bottomRow, "↓") { sendKey(0x51) }

        navPad.addView(topRow, LinearLayout.LayoutParams(-1, 0, 1f))
        navPad.addView(middleRow, LinearLayout.LayoutParams(-1, 0, 1f))
        navPad.addView(bottomRow, LinearLayout.LayoutParams(-1, 0, 1f))

        controlArea.addView(
            navPad,
            FrameLayout.LayoutParams(-1, -1)
        )

        root.addView(
            controlArea,
            LinearLayout.LayoutParams(-1, 0, 1f).apply {
                topMargin = dp(3)
                bottomMargin = dp(5)
            }
        )

        val mediaRow = horizontalRow()
        mediaRow.layoutParams = LinearLayout.LayoutParams(-1, dp(42))

        weightedButton(mediaRow, "⏮") { sendConsumer(0x00B6) }
        weightedButton(mediaRow, "▶ / ⏸") { sendConsumer(0x00CD) }
        weightedButton(mediaRow, "⏭") { sendConsumer(0x00B5) }
        weightedButton(mediaRow, "إيقاف") { sendConsumer(0x00B7) }

        root.addView(mediaRow)

        val volumeRow = horizontalRow()
        volumeRow.layoutParams = LinearLayout.LayoutParams(-1, dp(42)).apply {
            topMargin = dp(4)
        }

        weightedButton(volumeRow, "−") {
            sendConsumer(0x00EA)
        }

        volumeBar = SeekBar(this).apply {
            max = 100
            progress = 50
            progressTintList = android.content.res.ColorStateList.valueOf(accentColor)
            thumbTintList = android.content.res.ColorStateList.valueOf(accentColor)
        }

        volumeRow.addView(
            volumeBar,
            LinearLayout.LayoutParams(0, -1, 3f).apply {
                setMargins(dp(6), 0, dp(6), 0)
            }
        )

        weightedButton(volumeRow, "+") {
            sendConsumer(0x00E9)
        }

        root.addView(volumeRow)

        val airRow = horizontalRow()
        airRow.layoutParams = LinearLayout.LayoutParams(-1, dp(42)).apply {
            topMargin = dp(4)
        }

        airButton = makeButton("Air Mouse: إيقاف") {
            toggleAirMouse()
        }

        airRow.addView(
            airButton,
            LinearLayout.LayoutParams(0, -1, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
        )

        sensitivityLabel = makeText(
            "الحساسية",
            11f,
            mutedColor
        )

        airRow.addView(
            sensitivityLabel,
            LinearLayout.LayoutParams(dp(76), -1)
        )

        root.addView(airRow)

        airState = makeText(
            "وجّه الهاتف نحو التلفزيون",
            10f,
            mutedColor
        )

        root.addView(
            airState,
            LinearLayout.LayoutParams(-1, dp(22))
        )

        setContentView(root)
        setControlMode(true)
    }

    private fun setControlMode(useTouch: Boolean) {
        touchMode = useTouch

        touchControlLayout.visibility =
            if (useTouch) View.VISIBLE else View.GONE

        navPad.visibility =
            if (useTouch) View.GONE else View.VISIBLE

        touchModeButton.alpha = if (useTouch) 1f else 0.55f
        navModeButton.alpha = if (useTouch) 0.55f else 1f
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
                twoFingerGesture = true
                touchMoved = true
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2 || twoFingerGesture) {
                    twoFingerGesture = true
                    return true
                }

                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY

                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    touchMoved = true
                }

                if (touchMoved) {
                    touchRemainderX += dx
                    touchRemainderY += dy

                    val moveX = (touchRemainderX / 2f).toInt()
                    val moveY = (touchRemainderY / 2f).toInt()

                    touchRemainderX -= moveX * 2f
                    touchRemainderY -= moveY * 2f

                    if (moveX != 0 || moveY != 0) {
                        sendMouse(moveX, moveY, 0, 0)
                    }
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
                if (!touchMoved && !twoFingerGesture) {
                    sendMouse(0, 0, 1, 0)
                    sendMouse(0, 0, 0, 0)
                }

                twoFingerGesture = false
                view.parent.requestDisallowInterceptTouchEvent(false)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                twoFingerGesture = false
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
                val delta = event.y - verticalScrollLastY
                val raw = (-delta / dp(7)) + verticalScrollRemainder
                val amount = raw.toInt()
                verticalScrollRemainder = raw - amount

                if (amount != 0) {
                    sendMouse(0, 0, 0, amount)
                }

                verticalScrollLastY = event.y
                return true
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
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
                val raw = (-delta / dp(7)) + horizontalScrollRemainder
                val amount = raw.toInt()
                horizontalScrollRemainder = raw - amount

                if (amount != 0) {
                    sendHorizontalScroll(amount)
                }

                horizontalScrollLastX = event.x
                return true
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                view.parent.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun sendHorizontalScroll(amount: Int) {
        val device = host ?: return
        hidService?.sendReport(
            device,
            4,
            byteArrayOf(amount.coerceIn(-127, 127).toByte())
        )
        hidService?.sendReport(device, 4, byteArrayOf(0))
    }

    private fun toggleAirMouse() {
        if (!airMouseEnabled) {
            rotationSensor =
                sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                    ?: sensorManager.getDefaultSensor(
                        Sensor.TYPE_GAME_ROTATION_VECTOR
                    )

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
                    ?: sensorManager.getDefaultSensor(
                        Sensor.TYPE_GAME_ROTATION_VECTOR
                    )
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

        val horizontalAngle = kotlin.math.atan2(
            rightDot,
            forwardDot
        )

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

    private fun sendKeyDown(code: Int, modifier: Int = 0) {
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
    }

    private fun sendKeyUp() {
        val device = host ?: return
        hidService?.sendReport(device, 2, ByteArray(8))
    }

    private fun sendConsumerDown(usage: Int) {
        val device = host ?: return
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
        hidService?.sendReport(device, 3, byteArrayOf(0, 0))
    }

    private fun sendKey(code: Int, modifier: Int = 0) {
        sendKeyDown(code, modifier)
        sendKeyUp()
    }

    private fun sendConsumer(usage: Int) {
        sendConsumerDown(usage)
        sendConsumerUp()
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
