package com.xiaomi.airremote.companion

import android.content.Context
import kotlin.random.Random

object CompanionPrefs {
    private fun prefs(context: Context) =
        context.getSharedPreferences("companion", Context.MODE_PRIVATE)

    fun token(context: Context): String {
        val prefs = prefs(context)
        prefs.getString("token", null)?.let { return it }
        val token = (100000 + Random.nextInt(900000)).toString()
        prefs.edit().putString("token", token).apply()
        return token
    }

    /** Last unexpected error, shown on the TV screen instead of a silent close. */
    fun recordError(context: Context, where: String, error: Throwable) {
        runCatching {
            prefs(context).edit()
                .putString(
                    "last_error",
                    "$where: ${error.javaClass.simpleName}: ${error.message ?: ""}",
                )
                .apply()
        }
    }

    fun lastError(context: Context): String? =
        runCatching { prefs(context).getString("last_error", null) }.getOrNull()

    fun clearError(context: Context) {
        runCatching { prefs(context).edit().remove("last_error").apply() }
    }
}
