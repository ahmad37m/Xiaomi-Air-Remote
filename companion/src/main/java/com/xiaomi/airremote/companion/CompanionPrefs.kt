package com.xiaomi.airremote.companion

import android.content.Context
import java.security.SecureRandom

object CompanionPrefs {
    private fun prefs(context: Context) =
        context.getSharedPreferences("companion", Context.MODE_PRIVATE)

    fun token(context: Context): String {
        val prefs = prefs(context)
        // Strong token only: a short numeric code on a LAN server that
        // can drive accessibility, files and the mic is brute-forceable.
        // Old short tokens are rotated automatically; the phone refetches
        // the new one over its paired ADB setup connection.
        prefs.getString("token", null)?.takeIf { it.length >= 32 }
            ?.let { return it }
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("token", token).apply()
        return token
    }

    /**
     * Automatic pairing window: opening the companion on the TV opens
     * a 10-minute window in which the phone app pairs itself with no
     * code entry and no ADB. First successful pairing closes it.
     */
    fun openPairingWindow(context: Context) {
        prefs(context).edit()
            .putLong("pair_until", System.currentTimeMillis() + 600_000)
            .apply()
    }

    fun pairingWindowOpen(context: Context): Boolean =
        !prefs(context).getBoolean("paired", false) &&
            System.currentTimeMillis() <
            prefs(context).getLong("pair_until", 0L)

    fun markPaired(context: Context) {
        prefs(context).edit()
            .putBoolean("paired", true)
            .putLong("pair_until", 0L)
            .apply()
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
