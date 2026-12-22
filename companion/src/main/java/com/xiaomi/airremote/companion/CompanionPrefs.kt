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

    fun isPaired(context: Context): Boolean =
        prefs(context).getBoolean("paired", false)

    /**
     * Pairing window: opening the companion on the TV opens a
     * 10-minute window and shows a short confirmation code on
     * screen. /pair hands the token only to a caller presenting
     * that code (typed on the phone), so merely being the first
     * device on the LAN to reach /pair is no longer enough.
     * Returns the code to display, or null when already paired.
     * Reopening while a window is live keeps the same code (the
     * user may be typing it) and only extends the window; a fresh
     * code is minted after expiry, lockout or successful pairing.
     */
    @Synchronized
    fun openPairingWindow(context: Context): String? {
        val prefs = prefs(context)
        if (prefs.getBoolean("paired", false)) {
            prefs.edit()
                .remove("pair_code")
                .remove("pair_attempts")
                .putLong("pair_until", 0L)
                .apply()
            return null
        }
        val now = System.currentTimeMillis()
        val existing = prefs.getString("pair_code", null)
        val attempts = prefs.getInt("pair_attempts", 0)
        if (!existing.isNullOrBlank() &&
            attempts < PairingCode.MAX_ATTEMPTS &&
            now < prefs.getLong("pair_until", 0L)
        ) {
            prefs.edit().putLong("pair_until", now + 600_000).apply()
            return existing
        }
        val random = SecureRandom()
        val code = PairingCode.generate { bound -> random.nextInt(bound) }
        prefs.edit()
            .putString("pair_code", code)
            .putInt("pair_attempts", 0)
            .putLong("pair_until", now + 600_000)
            .apply()
        return code
    }

    fun pairingWindowOpen(context: Context): Boolean =
        !prefs(context).getBoolean("paired", false) &&
            System.currentTimeMillis() <
            prefs(context).getLong("pair_until", 0L)

    /** Code currently shown on the TV, or null if no window is open. */
    fun pairingCode(context: Context): String? =
        if (pairingWindowOpen(context)) {
            prefs(context).getString("pair_code", null)
        } else {
            null
        }

    enum class PairCodeResult { OK, REQUIRED, WRONG, LOCKED, CLOSED }

    /**
     * Verify a code presented to /pair. A missing code is REQUIRED
     * and does not burn an attempt (older phone builds probe /pair
     * with no code first); a wrong code burns one, and after
     * [PairingCode.MAX_ATTEMPTS] wrong codes the window closes and
     * the code is destroyed (LOCKED) until the companion is
     * reopened on the TV. On OK the caller pairs and markPaired
     * destroys the code.
     */
    @Synchronized
    fun verifyPairCode(
        context: Context, presented: String?
    ): PairCodeResult {
        if (!pairingWindowOpen(context)) return PairCodeResult.CLOSED
        if (presented.isNullOrBlank()) return PairCodeResult.REQUIRED
        val prefs = prefs(context)
        if (PairingCode.matches(
                prefs.getString("pair_code", null), presented
            )
        ) {
            return PairCodeResult.OK
        }
        val attempts = prefs.getInt("pair_attempts", 0) + 1
        return if (attempts >= PairingCode.MAX_ATTEMPTS) {
            prefs.edit()
                .remove("pair_code")
                .putInt("pair_attempts", attempts)
                .putLong("pair_until", 0L)
                .apply()
            PairCodeResult.LOCKED
        } else {
            prefs.edit().putInt("pair_attempts", attempts).apply()
            PairCodeResult.WRONG
        }
    }

    /** Wrong-code attempts left before lockout (for the /pair reply). */
    fun pairAttemptsRemaining(context: Context): Int =
        (PairingCode.MAX_ATTEMPTS -
            prefs(context).getInt("pair_attempts", 0)).coerceAtLeast(0)

    /** Forget the paired phone so re-pairing from the TV works. */
    fun resetPairing(context: Context) {
        prefs(context).edit()
            .remove("token")
            .remove("paired")
            .remove("pair_until")
            .remove("pair_code")
            .remove("pair_attempts")
            .commit()
    }

    fun markPaired(context: Context) {
        prefs(context).edit()
            .putBoolean("paired", true)
            .putLong("pair_until", 0L)
            .remove("pair_code")
            .remove("pair_attempts")
            .apply()
    }

    /**
     * Last unexpected error, shown on the TV screen instead of a
     * silent close. Written with commit(), not apply(): apply() is
     * asynchronous and the record was lost when the process died
     * right after recording, so the next launch showed nothing.
     */
    fun recordError(context: Context, where: String, error: Throwable) {
        runCatching {
            val time = java.text.SimpleDateFormat(
                "yyyy/MM/dd HH:mm:ss", java.util.Locale.US
            ).format(java.util.Date())
            prefs(context).edit()
                .putString(
                    "last_error",
                    "$time • $where: ${error.javaClass.simpleName}: " +
                        (error.message ?: ""),
                )
                .commit()
        }
    }

    /**
     * Fatal crash record, kept apart from [recordError] so later
     * retry noise (BLE advertising, port bind) can never overwrite
     * the crash that actually closed the companion. Committed
     * synchronously from the uncaught-exception handler.
     */
    fun recordCrash(context: Context, threadName: String, error: Throwable) {
        runCatching {
            val time = java.text.SimpleDateFormat(
                "yyyy/MM/dd HH:mm:ss", java.util.Locale.US
            ).format(java.util.Date())
            val frame = error.stackTrace.firstOrNull {
                it.className.startsWith("com.xiaomi.airremote")
            } ?: error.stackTrace.firstOrNull()
            prefs(context).edit()
                .putString(
                    "last_crash",
                    "$time • خيط $threadName: " +
                        "${error.javaClass.simpleName}: " +
                        (error.message ?: "") +
                        (frame?.let {
                            " @ ${it.className.substringAfterLast('.')}" +
                                ".${it.methodName}:${it.lineNumber}"
                        } ?: ""),
                )
                .commit()
        }
    }

    fun lastError(context: Context): String? =
        runCatching { prefs(context).getString("last_error", null) }.getOrNull()

    fun lastCrash(context: Context): String? =
        runCatching { prefs(context).getString("last_crash", null) }.getOrNull()

    fun clearError(context: Context) {
        runCatching {
            prefs(context).edit()
                .remove("last_error")
                .remove("last_crash")
                .commit()
        }
    }
}
