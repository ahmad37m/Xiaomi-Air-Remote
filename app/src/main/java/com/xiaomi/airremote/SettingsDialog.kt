package com.xiaomi.airremote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.ScrollView
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.*

import android.text.Editable
import android.text.TextWatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Settings dialog, permissions and TV maintenance extracted
 * verbatim from MainActivity as extension functions; the sections,
 * buttons and behaviour are unchanged.
 */

/** Permissions the app actually uses -- nothing unused is asked. */
internal fun MainActivity.requiredPermissions():
    List<Triple<String, String, String>> {
    val list = mutableListOf<Triple<String, String, String>>()
    if (Build.VERSION.SDK_INT >= 31) {
        list += Triple(
            Manifest.permission.BLUETOOTH_CONNECT,
            "Bluetooth — الاتصال",
            "للاتصال بالتلفزيون كريموت (مؤشر وأزرار وتمرير)"
        )
        list += Triple(
            Manifest.permission.BLUETOOTH_ADVERTISE,
            "Bluetooth — الإعلان",
            "ليظهر جوالك للتلفزيون كجهاز ريموت يقترن به"
        )
        list += Triple(
            Manifest.permission.BLUETOOTH_SCAN,
            "Bluetooth — البحث",
            "لاكتشاف قناة بيانات المرافق على الشاشة"
        )
    }
    if (Build.VERSION.SDK_INT >= 33) {
        list += Triple(
            Manifest.permission.NEARBY_WIFI_DEVICES,
            "أجهزة Wi-Fi القريبة",
            "لاكتشاف الشاشة على الشبكة المحلية تلقائياً"
        )
    } else {
        list += Triple(
            Manifest.permission.ACCESS_FINE_LOCATION,
            "الموقع",
            "لاكتشاف الشاشة على الشبكة المحلية تلقائياً"
        )
    }
    list += Triple(
        Manifest.permission.RECORD_AUDIO,
        "الميكروفون",
        "للمساعد الصوتي Google Assistant وبث صوتك إلى الشاشة"
    )
    list += Triple(
        Manifest.permission.CAMERA,
        "الكاميرا",
        "لبث كاميرا جوالك على الشاشة عند طلبك فقط"
    )
    if (Build.VERSION.SDK_INT >= 33) {
        list += Triple(
            Manifest.permission.POST_NOTIFICATIONS,
            "الإشعارات",
            "لتنبيهات حالة الاتصال ونقل الملفات"
        )
    }
    return list
}

internal fun MainActivity.missingPermissions(): List<String> =
    requiredPermissions().map { it.first }.filter {
        checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }

internal fun MainActivity.openAppPermissionSettings() {
    runCatching {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName")
            )
        )
    }.onFailure {
        show("افتح: الإعدادات ← التطبيقات ← Mi Remote ← الأذونات")
    }
}

/** Ask directly for the missing permissions, no explanations. */
internal fun MainActivity.requestMissingPermissions() {
    val missing = missingPermissions()
    if (missing.isEmpty()) {
        show("كل الصلاحيات جاهزة ✅")
        if (hasBluetoothPermissions()) registerHid()
        return
    }
    requestPermissions(missing.toTypedArray(), 7200)
}

internal fun MainActivity.showSettingsDialog() {
    val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(10), dp(20), dp(4))
    }
    lateinit var dialog: AlertDialog

    fun section(title: String) {
        form.addView(
            makeText(title, 15f, accentColor, true).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                includeFontPadding = true
            },
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(10)
                bottomMargin = dp(6)
            }
        )
    }

    fun addButton(button: TextView, height: Int = 52) {
        form.addView(
            button,
            LinearLayout.LayoutParams(-1, dp(height)).apply {
                bottomMargin = dp(10)
            }
        )
    }

    fun goldButton(label: String, action: () -> Unit) =
        makeButton(label, action).apply {
            background = shape(accentColor, 16, Color.rgb(240, 214, 130))
            setTextColor(Color.rgb(24, 20, 8))
            textSize = 15f
            includeFontPadding = true
        }

    fun plainButton(label: String, action: () -> Unit) =
        makeButton(label, action).apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(accentColor)
            includeFontPadding = true
        }

    // ---- الاتصال ----
    section("الاتصال")
    form.addView(
        makeText(
            "الحالة: ${connectionStatusText()}",
            13f, mutedColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            includeFontPadding = true
        },
        LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(8)
        }
    )
    form.addView(
        makeText(savedDeviceSummary(), 12.5f, mutedColor, true).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            setLineSpacing(0f, 1.2f)
        },
        LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(8)
        }
    )
    addButton(goldButton("الاتصال") {
        dialog.dismiss()
        showConnectionOptions()
    }, 56)
    addButton(plainButton("إيقاظ الشاشة") {
        dialog.dismiss()
        wakeSavedTv(explicit = true)
    }, 48)
    addButton(plainButton("الدليل السريع") {
        dialog.dismiss()
        showFirstRunGuide()
    }, 48)
    addButton(plainButton("فتح تطبيقات الشاشة") {
        dialog.dismiss()
        showTvAppsLaunchDialog()
    }, 48)
    form.addView(
        makeText(
            requiredPermissions().joinToString("\n") {
                val granted = checkSelfPermission(it.first) ==
                    PackageManager.PERMISSION_GRANTED
                "${if (granted) "✅" else "⏳"} ${it.second}"
            },
            12.5f, mutedColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            setLineSpacing(0f, 1.2f)
        },
        LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(8)
        }
    )
    addButton(plainButton("طلب الصلاحيات الناقصة") {
        dialog.dismiss()
        requestMissingPermissions()
    }, 48)
    addButton(plainButton("فتح إعدادات أذونات التطبيق") {
        dialog.dismiss()
        openAppPermissionSettings()
    }, 48)
    addButton(makeButton("إبطال الاقتران") {
        dialog.dismiss()
        confirmUnpair()
    }.apply {
        background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
        setTextColor(Color.rgb(232, 120, 110))
        includeFontPadding = true
    })

    // ---- المرافق ----
    section("المرافق")
    addButton(goldButton("⬇  تثبيت/تحديث المساعد على الشاشة") {
        dialog.dismiss()
        showCompanionSetupDialog()
    }, 56)
    addButton(plainButton("مشاركة الشاشة") {
        dialog.dismiss()
        showShareScreenDialog()
    })
    addButton(plainButton("صيانة الشاشة") {
        dialog.dismiss()
        showMaintenanceDialog()
    })
    form.addView(
        makeText(
            "حالة نظام الشاشة:\n$lastSystemState",
            12.5f, mutedColor, true
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            includeFontPadding = true
            setLineSpacing(0f, 1.2f)
        },
        LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(8)
        }
    )

    // ---- المظهر والويدجت ----
    section("المظهر والويدجت")
    addButton(makeButton(
        if (shahidMode) "وضع شاهد: مفعّل" else "وضع شاهد: متوقف"
    ) {
        dialog.dismiss()
        toggleShahidMode()
    }.apply {
        background = shape(
            if (shahidMode) Color.rgb(58, 48, 24)
            else Color.rgb(42, 42, 48),
            16,
            if (shahidMode) accentColor else goldStroke()
        )
        setTextColor(if (shahidMode) accentColor else whiteColor)
        includeFontPadding = true
    }, 56)
    addButton(makeButton(
        if (widgetPitchBlack) {
            "مظهر الويدجت: أسود قاتم AMOLED"
        } else {
            "مظهر الويدجت: فحمي"
        }
    ) {
        val next = !widgetPitchBlack
        widgetPitchBlack = next
        prefs.edit().putBoolean("widget_pitch_black", next).apply()
        RemoteWidgetProvider.refreshAll(this)
        show(
            if (next) "الويدجت المصغر: أسود قاتم AMOLED"
            else "الويدجت المصغر: فحمي"
        )
        dialog.dismiss()
    }.apply {
        background = shape(
            if (widgetPitchBlack) Color.BLACK
            else Color.rgb(42, 42, 48),
            16,
            if (widgetPitchBlack) accentColor else goldStroke()
        )
        setTextColor(
            if (widgetPitchBlack) accentColor else whiteColor
        )
        includeFontPadding = true
    }, 56)

    // ---- لوحة اللمس والصوت ----
    section("لوحة اللمس والصوت")
    fun gestureToggle(label: String, key: String) {
        val on = TouchGestures.enabled(this, key)
        addButton(makeButton(
            "$label: ${if (on) "مفعّلة" else "متوقفة"}"
        ) {
            TouchGestures.setEnabled(this, key, !on)
            dialog.dismiss()
            showSettingsDialog()
        }.apply {
            background = shape(
                if (on) Color.rgb(58, 48, 24)
                else Color.rgb(42, 42, 48),
                16,
                if (on) accentColor else goldStroke()
            )
            setTextColor(if (on) accentColor else whiteColor)
            includeFontPadding = true
        }, 48)
    }
    gestureToggle(
        "ضغط مطوّل على اللوحة: رجوع",
        TouchGestures.KEY_LONG_PRESS_BACK
    )
    gestureToggle(
        "نقر بإصبعين: الرئيسية",
        TouchGestures.KEY_TWO_FINGER_TAP_HOME
    )
    gestureToggle(
        "سحب بإصبعين: الصوت",
        TouchGestures.KEY_TWO_FINGER_VOLUME
    )
    addButton(plainButton("🎙  أمر صوتي محلي") {
        dialog.dismiss()
        startLocalVoiceCommand()
    }, 48)
    addButton(plainButton("🎬  بث وسائط Cast") {
        dialog.dismiss()
        requestNativeCast()
    }, 48)

    // ---- تقرير الأخطاء ----
    section("تقرير الأخطاء")
    val errorReportText = makeText(
        ErrorLog.previewText(this), 12.5f, mutedColor, true
    ).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        includeFontPadding = true
        setLineSpacing(0f, 1.2f)
    }
    form.addView(errorReportText, LinearLayout.LayoutParams(-1, -2).apply {
        bottomMargin = dp(8)
    })
    fun fullErrorReport(): String = ErrorLog.reportText(
        this,
        "الحالة الآن: ${connectionStatusText()}\n" +
            "حالة الربط: $linkStateText\n" +
            "حالة نظام الشاشة:\n$lastSystemState"
    )
    addButton(goldButton("نسخ تقرير الأخطاء") {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText(
                "Mi Remote error report",
                fullErrorReport()
            )
        )
        show("نُسخ تقرير الأخطاء")
    }, 56)
    val errorReportRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
    }
    errorReportRow.addView(
        plainButton("مشاركة التقرير") {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "تقرير أخطاء Mi Remote")
                putExtra(Intent.EXTRA_TEXT, fullErrorReport())
            }
            startActivity(
                Intent.createChooser(send, "مشاركة تقرير الأخطاء")
            )
        },
        LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginEnd = dp(8)
        }
    )
    errorReportRow.addView(
        makeButton("مسح السجل") {
            ErrorLog.clear(this)
            errorReportText.text = ErrorLog.previewText(this)
            show("مُسح سجل الأخطاء")
        }.apply {
            background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
            setTextColor(Color.rgb(232, 120, 110))
            includeFontPadding = true
        },
        LinearLayout.LayoutParams(0, dp(48), 1f)
    )
    form.addView(errorReportRow, LinearLayout.LayoutParams(-1, -2).apply {
        bottomMargin = dp(12)
    })

    val scroll = ScrollView(this).apply { addView(form) }
    dialog = themedBuilder()
        .setTitle("الإعدادات")
        .setView(scroll)
        .setPositiveButton("إغلاق", null)
        .create()
    dialog.show()
}

/**
 * Revoke pairing: tell the companion (best effort, same routed
 * command path), then erase every local pairing secret -- token,
 * addresses and pinned fingerprints -- and stay unpaired until
 * the user explicitly connects again. Without the revoked flag
 * the silent auto-discovery would re-pair within seconds.
 */
internal fun MainActivity.confirmUnpair() {
    themedBuilder()
        .setTitle("إبطال الاقتران")
        .setMessage(
            "سيُلغى اقتران هذا الجوال بالشاشة: يُرسل أمر الإبطال " +
                "إلى المرافق إن أمكن، وتُمسح بيانات الاقتران " +
                "المحلية (الرمز والعنوان والبصمات المثبتة). " +
                "لن يعيد التطبيق الاقتران تلقائياً؛ ستحتاج إلى " +
                "الاتصال من جديد عند رغبتك. متابعة؟"
        )
        .setPositiveButton("إبطال الاقتران") { _, _ -> unpairNow() }
        .setNegativeButton("إلغاء", null)
        .show()
}

internal fun MainActivity.unpairNow() {
    activityScope.launch {
        var companionAcked = false
        if (companionTarget() != null) {
            show("جارٍ إبطال الاقتران…")
            val result = withTimeoutOrNull(6_000) {
                companionCommandSuspend(
                    CompanionClient.buildCommand("unpair")
                )
            }
            companionAcked = result?.first == true
        }
        clearPairingData()
        show(
            if (companionAcked) {
                "أُبطل الاقتران على الشاشة والجوال ✅"
            } else {
                "أُبطل الاقتران على الجوال ومُسحت بياناته ✅ " +
                    "لم يؤكد المرافق الاستلام؛ إن بقي مقترناً " +
                    "على الشاشة فسيُرفض رمزه القديم من هذا الجوال"
            }
        )
    }
}

/** Erases local pairing secrets and blocks silent re-pairing. */
internal fun MainActivity.clearPairingData() {
    val prefs = getSharedPreferences(
        "xiaomi_air_remote", Context.MODE_PRIVATE
    )
    val editor = prefs.edit()
    for (key in listOf(
        "companion_token", "companion_host",
        "wifi_host", "tv_mac", "tv_name", "wifi_adb_paired",
        "atv_voice_paired", "atv_voice_host",
        "atv_voice_cert_sha256",
        "companion_signing_sha256", "companion_apk_sha256"
    )) {
        editor.remove(key)
    }
    // Any pinned fingerprint a channel stored under its own key.
    for (key in prefs.all.keys) {
        if (key.contains("fingerprint") ||
            key.contains("cert_sha256") ||
            key.startsWith("companion_tls")
        ) {
            editor.remove(key)
        }
    }
    editor.putBoolean("pairing_revoked", true).apply()
    runCatching { CompanionClient.clearPairing() }
    companionConnected = false
    userDisconnected = true
    linkStateText = "المرافق: أُبطل الاقتران"
    renderConnectionState()
}

/** Explicit user connect/install re-allows pairing after revoke. */
internal fun MainActivity.allowPairingAgain() {
    getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
        .edit().remove("pairing_revoked").apply()
    userDisconnected = false
}

/**
 * TV maintenance through the companion over Wi-Fi/Bluetooth:
 * background apps with per-app stop (Arabic confirmation first;
 * system apps, the companion and the foreground app excluded by
 * the companion) and cache trim only. Never requests anything
 * else while Wi-Fi is connected.
 */
internal fun MainActivity.showMaintenanceDialog() {
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(12))
    }
    val status = makeText(
        if (companionTarget() == null) {
            "المرافق غير متصل؛ اتصل بالبلوتوث ثم الوايفاي أولاً."
        } else {
            "جارٍ قراءة التطبيقات العاملة في الخلفية عبر المرافق…"
        },
        13f, mutedColor, true
    ).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        includeFontPadding = true
    }
    form.addView(status, LinearLayout.LayoutParams(-1, -2).apply {
        bottomMargin = dp(10)
    })
    val appsColumn = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }
    form.addView(appsColumn)
    lateinit var dialog: AlertDialog
    val trimButton = makeButton("🧹  تنظيف الذاكرة المؤقتة (كاش فقط)") {
        if (companionTarget() == null) return@makeButton
        status.text = "جارٍ تنظيف الكاش عبر المرافق…"
        companionCommand(
            CompanionClient.buildCommand("trim_cache")
        ) { ok, resp ->
            status.text = if (ok) {
                val before = CompanionClient.longField(resp, "freeBeforeMb")
                val after = CompanionClient.longField(resp, "freeAfterMb")
                if (before != null && after != null && before >= 0) {
                    "نُظّف الكاش ✅ المساحة المتاحة: " +
                        "${before / 1024}GB ← ${after / 1024}GB " +
                        "(دون حذف أي بيانات تطبيقات)"
                } else {
                    "نُظّف الكاش ✅ دون حذف أي بيانات تطبيقات"
                }
            } else {
                "تعذر تنظيف الكاش: $resp"
            }
        }
    }.apply {
        background = shape(accentColor, 16, Color.rgb(240, 214, 130))
        setTextColor(Color.rgb(24, 20, 8))
        includeFontPadding = true
    }
    form.addView(trimButton, LinearLayout.LayoutParams(-1, dp(52)).apply {
        topMargin = dp(10)
    })
    val closeButton = makeButton("إغلاق") { dialog.dismiss() }.apply {
        background = shape(Color.rgb(42, 42, 48), 16, goldStroke())
        includeFontPadding = true
    }
    form.addView(closeButton, LinearLayout.LayoutParams(-1, dp(46)).apply {
        topMargin = dp(10)
    })
    val scroll = ScrollView(this).apply { addView(form) }
    dialog = themedBuilder()
        .setTitle("صيانة الشاشة")
        .setView(scroll)
        .create()
    dialog.show()
    if (companionTarget() == null) return
    companionCommand(
        CompanionClient.buildCommand("bg_apps")
    ) { ok, resp ->
        if (!ok) {
            status.text = "تعذر قراءة تطبيقات الخلفية: $resp"
            return@companionCommand
        }
        val apps = CompanionClient.stringField(resp, "apps").orEmpty()
            .split(";").mapNotNull { entry ->
                val parts = entry.split("|", limit = 2)
                if (parts.size == 2 && parts[0].isNotBlank()) {
                    parts[0] to parts[1]
                } else null
            }
        if (apps.isEmpty()) {
            status.text = "لا تطبيقات تعمل في الخلفية الآن ✅"
        } else {
            status.text = "تطبيقات تعمل في الخلفية (${apps.size}) — " +
                "اضغط أي تطبيق لإيقافه بعد التأكيد:"
            for ((pkg, label) in apps) {
                lateinit var row: TextView
                row = makeButton("⏹  $label") {
                    themedBuilder()
                        .setTitle("إيقاف $label؟")
                        .setMessage(
                            "سيُوقف التطبيق العامل في الخلفية " +
                                "($pkg) دون حذف بياناته."
                        )
                        .setPositiveButton("إيقاف") { _, _ ->
                            companionCommand(
                                CompanionClient.buildCommand(
                                    "kill_app", pkg = pkg
                                )
                            ) { done, msg ->
                                if (done) {
                                    row.visibility = View.GONE
                                    show("أُوقف $label ✅")
                                } else {
                                    show("تعذر إيقاف $label: $msg")
                                }
                            }
                        }
                        .setNegativeButton("إلغاء", null)
                        .show()
                }.apply {
                    background = shape(
                        Color.rgb(42, 42, 48), 16, goldStroke()
                    )
                    setTextColor(whiteColor)
                    includeFontPadding = true
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                }
                appsColumn.addView(
                    row,
                    LinearLayout.LayoutParams(-1, dp(50)).apply {
                        bottomMargin = dp(8)
                    }
                )
            }
        }
    }
}
