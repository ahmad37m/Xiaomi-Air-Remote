package com.xiaomi.airremote.companion

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * TV screen showing service/accessibility state and any
 * recorded error. The UI is built first and every start action is guarded,
 * so the app explains problems on screen instead of closing silently.
 */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var pairingView: TextView
    private lateinit var errorView: TextView
    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshStatus()
            refreshHandler.postDelayed(this, 2_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val gold = Color.rgb(227, 192, 120)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 48, 64, 48)
            setBackgroundColor(Color.rgb(10, 26, 20))
        }
        fun text(value: String, size: Float, color: Int = Color.WHITE) =
            TextView(this).apply {
                text = value; textSize = size; setTextColor(color)
                gravity = Gravity.CENTER
            }
        layout.addView(text("Mi Remote Companion", 30f, gold))
        layout.addView(
            text("يتصل تلقائياً بتطبيق Mi Remote على نفس الشبكة", 20f)
        )
        statusView = text("", 18f)
        layout.addView(statusView)
        pairingView = text("", 34f, gold)
        layout.addView(pairingView)
        errorView = text("", 15f, Color.rgb(255, 160, 140))
        layout.addView(errorView)
        layout.addView(
            text(
                "أبقِ هذه الشاشة مفتوحة، وعند طلب الاقتران في تطبيق " +
                    "الجوال أدخل رمز الاقتران الظاهر أعلاه. " +
                    "وللكتابة العربية فعّل خدمة إمكانية الوصول من الزر أسفل، " +
                    "وإن ظهرت «إعدادات مقيدة» اسمح بها من معلومات التطبيق أولاً.",
                16f,
            ),
        )
        layout.addView(Button(this).apply {
            text = "منح أذونات البلوتوث"
            setOnClickListener { requestBluetoothPermissions() }
        })
        layout.addView(Button(this).apply {
            text = "فتح إعدادات إمكانية الوصول"
            setOnClickListener { openAccessibilitySettings() }
        })
        layout.addView(Button(this).apply {
            text = "إعادة تشغيل خدمة المرافق"
            setOnClickListener {
                CompanionService.restart(this@MainActivity)
                refreshStatus()
            }
        })
        layout.addView(Button(this).apply {
            text = "إعادة الإقران مع جوال جديد"
            setOnClickListener {
                CompanionPrefs.resetPairing(this@MainActivity)
                SecureChannel.clearPairingPins(this@MainActivity)
                CompanionPrefs.openPairingWindow(this@MainActivity)
                refreshStatus()
            }
        })
        layout.addView(Button(this).apply {
            text = "مسح سجل الأخطاء"
            setOnClickListener {
                CompanionPrefs.clearError(this@MainActivity)
                refreshStatus()
            }
        })
        setContentView(ScrollView(this).apply { addView(layout) })
        // Start after the UI is visible; a failure is shown in Arabic
        // on this screen, never a silent close.
        runCatching {
            CompanionPrefs.openPairingWindow(this)
            if (!CompanionService.start(this)) {
                errorView.text = "تعذر بدء خدمة المرافق. اضغط " +
                    "«إعادة تشغيل خدمة المرافق» بالأسفل."
            }
        }.onFailure {
            CompanionPrefs.recordError(this, "بدء المرافق", it)
            errorView.text = "تعذر بدء المرافق: ${it.message ?: ""}\n" +
                "اضغط «إعادة تشغيل خدمة المرافق» بالأسفل."
        }
        refreshStatus()
        // BLE channel needs these at runtime on Android 12+; without
        // them advertising/GATT silently never start.
        requestBluetoothPermissions()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshHandler.removeCallbacks(refreshRunnable)
        refreshHandler.postDelayed(refreshRunnable, 2_000L)
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(refreshRunnable)
        super.onPause()
    }

    private fun missingBluetoothPermissions(): List<String> {
        if (Build.VERSION.SDK_INT < 31) return emptyList()
        return listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE
        ).filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBluetoothPermissions() {
        val missing = missingBluetoothPermissions()
        if (missing.isEmpty()) {
            runCatching { BleCompanionServer.start(this) }
            refreshStatus()
            return
        }
        runCatching {
            requestPermissions(
                missing.toTypedArray(), REQUEST_BLUETOOTH
            )
        }.onFailure { openAppSettings() }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults
        )
        if (requestCode != REQUEST_BLUETOOTH) return
        if (missingBluetoothPermissions().isEmpty()) {
            // Granted now: start the BLE channel immediately instead
            // of waiting for its retry backoff.
            runCatching { BleCompanionServer.start(this) }
            errorView.text = ""
        } else {
            errorView.text = "أذونات البلوتوث غير ممنوحة: قناة " +
                "البلوتوث لن تعمل (الوايفاي يعمل). اضغط «منح " +
                "أذونات البلوتوث» أو اسمح بها من إعدادات التطبيق."
        }
        refreshStatus()
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure {
            errorView.text = "اسمح بأذونات البلوتوث من إعدادات " +
                "التطبيق يدوياً."
        }
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        val accessibilityOn = TypingAccessibilityService.instance != null
        val bluetoothOk = missingBluetoothPermissions().isEmpty()
        val enabledServices = runCatching {
            Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty().split(':')
                .map { it.trim().substringBefore('/') }
                .filter { it.isNotEmpty() && it != "null" }
        }.getOrDefault(emptyList())
        statusView.text = "حالة الخدمة: ${CompanionService.state}\n" +
            "خدمة إمكانية الوصول: " +
            (if (accessibilityOn) "مفعّلة ✅" else "غير مفعّلة بعد") +
            "\nخدمات إمكانية الوصول المفعّلة على الشاشة: " +
            (if (enabledServices.isEmpty()) "لا شيء"
            else enabledServices.joinToString("، ")) +
            "\nأذونات البلوتوث: " +
            (if (bluetoothOk) "ممنوحة ✅" else "غير ممنوحة بعد")
        if (::pairingView.isInitialized) {
            val code = CompanionPrefs.pairingCode(this)
            pairingView.text = when {
                CompanionPrefs.isPaired(this) -> "مقترن بالجوال ✅"
                code != null ->
                    "رمز الاقتران: ${code.chunked(3).joinToString(" ")}"
                else -> ""
            }
        }
        val crash = CompanionPrefs.lastCrash(this)
        val error = CompanionPrefs.lastError(this)
        errorView.text = when {
            !crash.isNullOrBlank() ->
                "آخر إغلاق غير متوقع: $crash\n" +
                    "صوّر هذه الشاشة وأرسلها، ثم اضغط " +
                    "«مسح سجل الأخطاء»."
            !error.isNullOrBlank() ->
                "آخر خطأ مسجل: $error\n" +
                    "جرّب زر «إعادة تشغيل خدمة المرافق»."
            !bluetoothOk ->
                "أذونات البلوتوث غير ممنوحة: قناة البلوتوث لن " +
                    "تعمل (الوايفاي يعمل). اضغط «منح أذونات البلوتوث»."
            else -> ""
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                .onFailure {
                    errorView.text =
                        "تعذر فتح الإعدادات تلقائياً. افتح إعدادات الشاشة " +
                            "يدوياً ثم إمكانية الوصول وفعّل Mi Remote Companion."
                }
        } catch (e: Exception) {
            CompanionPrefs.recordError(this, "فتح إعدادات إمكانية الوصول", e)
            refreshStatus()
        }
    }

    private companion object {
        const val REQUEST_BLUETOOTH = 4101
    }
}
