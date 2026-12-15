package com.xiaomi.airremote.companion

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.net.Inet4Address
import java.net.NetworkInterface

/** TV screen showing pairing IP + token and accessibility shortcut. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CompanionService.start(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            setBackgroundColor(Color.rgb(10, 26, 20))
        }
        fun text(value: String, size: Float, color: Int = Color.WHITE) =
            TextView(this).apply {
                text = value; textSize = size; setTextColor(color)
                gravity = Gravity.CENTER
            }
        layout.addView(text("Mi Remote Companion", 30f, Color.rgb(227, 192, 120)))
        layout.addView(text("عنوان الشاشة: ${localIp()}:${Protocol.PORT}", 22f))
        layout.addView(text("رمز الإقران: ${CompanionPrefs.token(this)}", 34f,
            Color.rgb(227, 192, 120)))
        layout.addView(text(
            "أدخل العنوان والرمز في تطبيق الريموت على الجوال (الإعدادات). " +
                "وللكتابة العربية فعّل خدمة إمكانية الوصول من الزر أسفل.", 16f))
        layout.addView(Button(this).apply {
            text = "فتح إعدادات إمكانية الوصول"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        })
        setContentView(layout)
    }

    private fun localIp(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress ?: "غير معروف"
    } catch (_: Exception) { "غير معروف" }
}
