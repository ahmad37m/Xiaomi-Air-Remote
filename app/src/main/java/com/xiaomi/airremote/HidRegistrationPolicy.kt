package com.xiaomi.airremote

/**
 * Pure policy for Bluetooth HID registration retries.
 *
 * Android allows exactly one registered HID app per phone.
 * Registration is requested directly (the original flow); a timed
 * out request is cleared before retrying, each attempt waits longer
 * than the old fixed 10s, and retries grow with backoff instead of
 * surfacing an error on the first timeout. Every stage is recorded
 * in the in-app error report.
 */
object HidRegistrationPolicy {
    const val MAX_ATTEMPTS = 5

    /** Registration wait for a 1-based attempt: 15s, 20s, 25s, 30s, 30s. */
    fun timeoutMs(attempt: Int): Long =
        (15_000L + 5_000L * (attempt.coerceIn(1, MAX_ATTEMPTS) - 1))
            .coerceAtMost(30_000L)

    /** Delay before the next attempt after [attempt] failed. */
    fun backoffMs(attempt: Int): Long = when (attempt) {
        1 -> 1_000L
        2 -> 2_000L
        3 -> 4_000L
        else -> 8_000L
    }

    fun shouldRetry(attempt: Int): Boolean = attempt < MAX_ATTEMPTS

    const val FINAL_ERROR =
        "تعذر تسجيل Bluetooth HID بعد عدة محاولات. " +
            "انسخ تقرير الأخطاء من الإعدادات وأرسله لمعرفة السبب."
}

/**
 * Preferred connection order: Bluetooth first, then Wi-Fi, and
 * after both complete they work together. The order is a
 * preference only: each connection is independent, so Wi-Fi
 * connects on its own even if Bluetooth fails, and vice versa.
 */
object ConnectionSequence {
    enum class Step { BLUETOOTH, WIFI, DONE }

    fun next(bluetoothConnected: Boolean, wifiConnected: Boolean): Step =
        when {
            !bluetoothConnected -> Step.BLUETOOTH
            !wifiConnected -> Step.WIFI
            else -> Step.DONE
        }

    /** Wi-Fi is independent: Bluetooth failure never blocks it. */
    fun wifiMayStart(bluetoothConnected: Boolean): Boolean = true
}
