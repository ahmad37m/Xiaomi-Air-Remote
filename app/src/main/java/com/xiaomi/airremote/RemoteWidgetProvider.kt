package com.xiaomi.airremote

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.SizeF
import android.widget.RemoteViews
import kotlin.concurrent.thread

/**
 * Home-screen mini remote, resizable with adaptive content.
 * Everything works over Wi-Fi through the companion without
 * opening the app. The
 * pitch-black option applies to this widget only; the app itself
 * stays charcoal.
 */
class RemoteWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        for (id in ids) updateWidget(context, manager, id)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        id: Int,
        newOptions: Bundle
    ) {
        updateWidget(context, manager, id)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (!action.startsWith(ACTION_PREFIX)) return
        val pending = goAsync()
        thread(name = "mi-remote-widget") {
            try {
                handleAction(context, action.removePrefix(ACTION_PREFIX))
            } finally {
                pending.finish()
                refreshAll(context)
            }
        }
    }

    private fun handleAction(context: Context, name: String) {
        runCatching { CompanionClient.init(context) }
        ErrorLog.init(context)
        val prefs = context.getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        var host = prefs.getString("companion_host", null)
        var token = prefs.getString("companion_token", null)

        // The widget used to depend entirely on a saved host/token:
        // with the companion running on the TV but nothing saved,
        // every button silently did nothing. Discover and pair
        // from the widget itself on first use, then act.
        if (host.isNullOrBlank() || (token?.length ?: 0) < 32) {
            val found = runCatching {
                kotlinx.coroutines.runBlocking {
                    TvDiscovery.discover(context)
                }
            }.getOrNull()
            if (found != null) {
                host = found.host
                prefs.edit()
                    .putString("companion_host", found.host)
                    .putString("wifi_host", found.host)
                    .apply()
                if ((token?.length ?: 0) < 32 && found.viaCompanion) {
                    val result = runCatching {
                        CompanionClient.autoPair(found.host)
                    }.getOrNull()
                    if (result is CompanionClient.AutoPairResult.Paired) {
                        token = result.token
                        prefs.edit()
                            .putString("companion_token", result.token)
                            .apply()
                    }
                }
            }
            ErrorLog.record(
                "الويدجت",
                "زر $name: اكتشاف المرافق=" +
                    "${found != null}، رمز جاهز=${(token?.length ?: 0) >= 32}"
            )
        }

        var acted = false
        fun companion(cmd: String, text: String? = null, pkg: String? = null): Boolean {
            if (host.isNullOrBlank() || (token?.length ?: 0) < 32) return false
            val ok = runCatching {
                CompanionClient.isOk(
                    CompanionClient.commandWithRetry(
                        host!!, token!!,
                        CompanionClient.buildCommand(cmd, text = text, pkg = pkg),
                        attempts = 2
                    )
                )
            }.getOrDefault(false)
            if (ok) acted = true
            return ok
        }


        when {
            name.startsWith("fav") -> {
                val index = name.removePrefix("fav").toIntOrNull() ?: return
                val packages = favoritePackages(context)
                val pkg = packages.getOrNull(index) ?: return
                companion("launch", pkg = pkg)
            }
            name == "power" -> companion("key", "power")
name == "assistant" -> companion("key", "assistant")
            name == "up" -> companion("key", "up")
            name == "down" -> companion("key", "down")
            name == "left" -> companion("key", "left")
            name == "right" -> companion("key", "right")
            name == "ok" -> if (!companion("cursor_tap")) {
                companion("key", "ok")
            }
            name == "back" -> companion("key", "back")
            name == "home" -> companion("key", "home")
            name == "vol_up" -> companion("volume_up")
            name == "vol_down" -> companion("volume_down")
            name == "mute" -> companion("mute")
        }
        if (!acted) {
            // One notice naming the needed connection, and the
            // reason in the error report -- never silent death.
            ErrorLog.record(
                "الويدجت",
                "زر $name لم يعمل: عنوان محفوظ=" +
                    "${!host.isNullOrBlank()}، رمز جاهز=" +
                    "${(token?.length ?: 0) >= 32}"
            )
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching {
                    android.widget.Toast.makeText(
                        context, "اتصل بالوايفاي",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun favoritePackages(context: Context): List<String> {
        val prefs = context.getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        val saved = prefs.getString("tv_shortcut_packages", "")
            .orEmpty().split("\n").filter { it.isNotBlank() }
        val defaults = KnownTvApps.defaults.map { it.packageName }
        return (saved + defaults).distinct().take(4)
    }

    private fun buildViews(
        context: Context,
        layout: Int,
        connected: Boolean
    ): RemoteViews {
        val prefs = context.getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        val pitchBlack = prefs.getBoolean("widget_pitch_black", false)
        val views = RemoteViews(context.packageName, layout)
        views.setInt(
            R.id.widget_root, "setBackgroundResource",
            if (pitchBlack) R.drawable.widget_bg_black
            else R.drawable.widget_bg_charcoal
        )
        views.setTextViewText(
            R.id.widget_status,
            if (connected) "● متصل • Wi-Fi" else "● Wi-Fi غير متصل"
        )
        views.setTextColor(
            R.id.widget_status,
            if (connected) 0xFF58C978.toInt() else 0xFFB2A68E.toInt()
        )
        val actions = mapOf(
            R.id.widget_power to "power",
            R.id.widget_assistant to "assistant",
            R.id.widget_up to "up",
            R.id.widget_down to "down",
            R.id.widget_left to "left",
            R.id.widget_right to "right",
            R.id.widget_ok to "ok",
            R.id.widget_back to "back",
            R.id.widget_home to "home",
            R.id.widget_vol_down to "vol_down",
            R.id.widget_mute to "mute",
            R.id.widget_vol_up to "vol_up",
            R.id.widget_fav0 to "fav0",
            R.id.widget_fav1 to "fav1",
            R.id.widget_fav2 to "fav2",
            R.id.widget_fav3 to "fav3"
        )
        for ((viewId, name) in actions) {
            val intent = Intent(context, RemoteWidgetProvider::class.java)
                .setAction(ACTION_PREFIX + name)
            val pending = PendingIntent.getBroadcast(
                context, name.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(viewId, pending)
        }
        val labels = listOf(
            R.id.widget_fav0_label, R.id.widget_fav1_label,
            R.id.widget_fav2_label, R.id.widget_fav3_label
        )
        favoritePackages(context).forEachIndexed { index, pkg ->
            val label = prefs.getString("tv_label_$pkg", null)
                ?: KnownTvApps.labelFor(pkg)
                ?: pkg.substringAfterLast('.')
            views.setTextViewText(labels[index], label)
        }
        return views
    }

    private fun updateWidget(
        context: Context,
        manager: AppWidgetManager,
        id: Int
    ) {
        val options = manager.getAppWidgetOptions(id)
        val minWidth = options.getInt(
            AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 320
        )
        val minHeight = options.getInt(
            AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 420
        )
        // Adaptive content: small shows header + bottom row, medium
        // adds the dial, large adds the four favorites too.
        val layout = when {
            minWidth < 260 && minHeight >= 380 -> R.layout.widget_tall
            minHeight < 220 || minWidth < 220 -> R.layout.widget_small
            minHeight < 380 -> R.layout.widget_medium
            else -> R.layout.widget_large
        }
        val prefs = context.getSharedPreferences(
            "xiaomi_air_remote", Context.MODE_PRIVATE
        )
        val connected = !prefs.getString("companion_host", null)
            .isNullOrBlank() &&
            (prefs.getString("companion_token", null)?.length ?: 0) >= 32
        val views = if (android.os.Build.VERSION.SDK_INT >= 31) {
            RemoteViews(
                mapOf(
                    SizeF(180f, 110f) to buildViews(
                        context, R.layout.widget_small, connected
                    ),
                    SizeF(250f, 250f) to buildViews(
                        context, R.layout.widget_medium, connected
                    ),
                    SizeF(320f, 420f) to buildViews(
                        context, R.layout.widget_large, connected
                    ),
                    SizeF(180f, 420f) to buildViews(
                        context, R.layout.widget_tall, connected
                    )
                )
            )
        } else {
            buildViews(context, layout, connected)
        }
        manager.updateAppWidget(id, views)
    }

    companion object {
        private const val ACTION_PREFIX = "com.xiaomi.airremote.WIDGET_"

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, RemoteWidgetProvider::class.java)
            )
            if (ids.isNotEmpty()) {
                RemoteWidgetProvider().onUpdate(context, manager, ids)
            }
        }
    }
}
