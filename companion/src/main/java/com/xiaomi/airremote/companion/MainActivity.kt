package com.xiaomi.airremote.companion

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * TV screen showing pairing IP + token, service/accessibility state and any
 * recorded error. The UI is built first and every start action is guarded,
 * so the app explains problems on screen instead of closing silently.
 */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var errorView: TextView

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
        layout.addView(text("عنوان الشاشة: ${localIp()}:${Protocol.PORT}", 22f))
        val token = runCatching { CompanionPrefs.token(this) }
            .getOrDefault("غير متاح")
        layout.addView(text("رمز الإقران: $token", 34f, gold))
        statusView = text("", 18f)
        layout.addView(statusView)
        errorView = text("", 15f, Color.rgb(255, 160, 140))
        layout.addView(errorView)
        layout.addView(
            text(
                "أدخل العنوان والرمز في تطبيق الريموت على الجوال (الإعدادات). " +
                    "وللكتابة العربية فعّل خدمة إمكانية الوصول من الزر أسفل، " +
                    "وإن ظهرت «إعدادات مقيدة» اسمح بها من معلومات التطبيق أولاً.",
                16f,
            ),
        )
        layout.addView(Button(this).apply {
            text = "فتح إعدادات إمكانية الوصول"
            setOnClickListener { openAccessibilitySettings() }
        })
        layout.addView(Button(this).apply {
            text = "إعادة تشغيل خدمة المرافق"
            setOnClickListener {
                CompanionService.start(this@MainActivity)
                refreshStatus()
            }
        })
        setContentView(ScrollView(this).apply { addView(layout) })
        // Start after the UI is visible; a failure is shown, never a close.
        CompanionService.start(this)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        if (!::statusView.isInitialized) return
        val accessibilityOn = TypingAccessibilityService.instance != null
        statusView.text = "حالة الخدمة: ${CompanionService.state}\n" +
            "خدمة إمكانية الوصول: " +
            if (accessibilityOn) "مفعّلة ✅" else "غير مفعّلة بعد"
        val error = CompanionPrefs.lastError(this)
        errorView.text = if (error.isNullOrBlank()) "" else
            "آخر خطأ مسجل: $error\nجرّب زر «إعادة تشغيل خدمة المرافق»."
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

    private fun localIp(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress ?: "غير معروف"
    } catch (_: Exception) { "غير معروف" }
}
