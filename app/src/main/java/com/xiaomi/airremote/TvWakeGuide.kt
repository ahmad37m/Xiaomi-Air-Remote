package com.xiaomi.airremote

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Wake-on-LAN wiring, the one-time first-run guide, and the
 * saved-device summary. The guide shows exactly once (and again
 * only from its settings button), wake packets are rate-limited,
 * and reconnect notices stay silent: Bluetooth and Wi-Fi remain
 * independent and neither is forced to accompany the other.
 */

/** Pure gate so the guide can never nag on every open. */
internal object FirstRunGuide {
    fun shouldShow(alreadyShown: Boolean, pairingRevoked: Boolean): Boolean =
        !alreadyShown && !pairingRevoked
}

/** Pure cooldown so wake packets never flood the network. */
internal object WakeCooldown {
    const val COOLDOWN_MS = 45_000L
    fun canSend(lastSentAt: Long, now: Long): Boolean =
        lastSentAt == 0L || now - lastSentAt >= COOLDOWN_MS
}

internal fun MainActivity.savedTvMac(): String? =
    WakeOnLan.normalizeMac(
        getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
            .getString("tv_mac", null)
    )

/**
 * Learn and remember the TV's network address from a companion
 * status reply while it is awake, so it can be woken later.
 * Also remembers the model name for the saved-device line.
 */
internal fun MainActivity.rememberTvFromStatus(response: String) {
    val mac = WakeOnLan.normalizeMac(
        CompanionClient.stringField(response, "mac")
    )
    val model = CompanionClient.stringField(response, "model")
        ?.trim()?.takeIf { it.isNotEmpty() }
    if (mac == null && model == null) return
    val prefs = getSharedPreferences(
        "xiaomi_air_remote", Context.MODE_PRIVATE
    )
    val editor = prefs.edit()
    if (mac != null && prefs.getString("tv_mac", null) != mac) {
        editor.putString("tv_mac", mac)
    }
    if (model != null && prefs.getString("tv_name", null) != model) {
        editor.putString("tv_name", model)
    }
    editor.apply()
}

/** One clear line naming the saved TV and what is remembered. */
internal fun MainActivity.savedDeviceSummary(): String {
    val prefs = getSharedPreferences(
        "xiaomi_air_remote", Context.MODE_PRIVATE
    )
    val name = prefs.getString("tv_name", null)
    val host = prefs.getString("wifi_host", null)
        ?: prefs.getString("companion_host", null)
    val hasMac = savedTvMac() != null
    val hasBluetooth = prefs.getString("saved_tv_address", null) != null
    if (name == null && host == null && !hasMac && !hasBluetooth) {
        return "لا شاشة محفوظة بعد؛ اتصل مرة واحدة وسيُحفظ جهازك هنا."
    }
    val parts = mutableListOf<String>()
    parts += "الشاشة المحفوظة: ${name ?: "شاشتك"}"
    if (host != null) parts += "العنوان محفوظ"
    if (hasBluetooth) parts += "البلوتوث محفوظ"
    parts += if (hasMac) "إيقاظ الشاشة جاهز" else "إيقاظ الشاشة يُضبط عند أول اتصال وايفاي"
    return parts.joinToString(" • ")
}

/**
 * Send the wake packet to the saved TV, then rediscover it.
 * [explicit] is the power button / settings button: it always
 * reports back once. Automatic sends (TV not found) stay silent.
 * Returns false when no MAC is remembered yet.
 */
internal fun MainActivity.wakeSavedTv(explicit: Boolean): Boolean {
    val mac = savedTvMac()
    if (mac == null) {
        if (explicit) {
            show(
                "إيقاظ الشاشة يُضبط تلقائياً بعد أول اتصال " +
                    "وايفاي بالشاشة وهي مستيقظة"
            )
        }
        return false
    }
    val now = System.currentTimeMillis()
    if (!explicit && !WakeCooldown.canSend(lastWakeSentAt, now)) {
        return true
    }
    lastWakeSentAt = now
    ErrorLog.record("إيقاظ الشاشة", "أُرسلت إشارة إيقاظ إلى الشاشة المحفوظة")
    if (explicit) show("جارٍ إيقاظ الشاشة…")
    activityScope.launch {
        val sent = withContext(Dispatchers.IO) {
            WakeOnLan.send(mac)
        }
        if (!sent && explicit) {
            show("تعذر إرسال إشارة الإيقاظ؛ تأكد من وايفاي الجوال")
            return@launch
        }
        // The box needs a few seconds to wake and advertise;
        // rediscover quietly, each chosen connection on its own.
        for (delayMs in listOf(4_000L, 9_000L, 16_000L)) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (!companionConnected && wifiWanted) {
                    discoverCompanionHost { ready ->
                        if (ready) {
                            companionConnected = true
                            renderConnectionState()
                        }
                    }
                }
                if (bluetoothWanted && registered && !hidConnected()) {
                    showBondedDevices(autoOnly = true)
                }
            }, delayMs)
        }
    }
    return true
}

/**
 * Short first-run guide: how connection, touchpad and air mouse
 * work. Shown once after first launch; the settings button
 * replays it on demand. Never repeats by itself.
 */
internal fun MainActivity.maybeShowFirstRunGuide() {
    val prefs = getSharedPreferences(
        "xiaomi_air_remote", Context.MODE_PRIVATE
    )
    val show = FirstRunGuide.shouldShow(
        alreadyShown = prefs.getBoolean("first_run_guide_done", false),
        pairingRevoked = prefs.getBoolean("pairing_revoked", false)
    )
    if (!show) return
    prefs.edit().putBoolean("first_run_guide_done", true).apply()
    Handler(Looper.getMainLooper()).postDelayed({
        if (!isFinishing && !isDestroyed) showFirstRunGuide()
    }, 1_200)
}

internal fun MainActivity.showFirstRunGuide() {
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(4))
    }
    fun step(title: String, body: String) {
        form.addView(
            makeText(title, 15f, accentColor, true).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                textAlignment = android.view.View.TEXT_ALIGNMENT_VIEW_START
                includeFontPadding = true
            },
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(10)
                bottomMargin = dp(2)
            }
        )
        form.addView(
            makeText(body, 13.5f, whiteColor).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                textAlignment = android.view.View.TEXT_ALIGNMENT_VIEW_START
                includeFontPadding = true
                setLineSpacing(0f, 1.25f)
            },
            LinearLayout.LayoutParams(-1, -2)
        )
    }
    step(
        "١ • الاتصال",
        "اضغط «اتصال» واختر بلوتوث أو وايفاي أو كليهما؛ " +
            "كلٌّ يعمل وحده دون إجبار على الآخر، " +
            "وسيُحفظ جهازك ليعيد الاتصال تلقائياً عند كل فتح."
    )
    step(
        "٢ • لوحة اللمس",
        "حرّك إصبعك على اللوحة ليتحرك المؤشر على الشاشة، " +
            "وانقر اللوحة للاختيار، واسحب على الشريطين " +
            "الجانبيين للتمرير الحقيقي داخل التطبيقات."
    )
    step(
        "٣ • الهوائي",
        "وجّه أعلى الجوال نحو الشاشة وحرّك يدك فيتبعك " +
            "المؤشر، وانقر سطح الهوائي نفسه للاختيار " +
            "على ما تحت المؤشر."
    )
    step(
        "٤ • إيقاظ الشاشة",
        "إن كانت الشاشة نائمة ولم تظهر، اضغط زر الطاقة " +
            "فيرسل التطبيق إشارة إيقاظها ويعيد الاتصال بها " +
            "تلقائياً."
    )
    val scroll = ScrollView(this).apply { addView(form) }
    themedBuilder()
        .setTitle("دليل سريع")
        .setView(scroll)
        .setPositiveButton("فهمت", null)
        .show()
}
