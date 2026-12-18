package com.xiaomi.airremote

/**
 * Pure policy for Bluetooth HID registration retries.
 *
 * Android allows exactly one registered HID app per phone, and on
 * Samsung/One UI a stale registration (from a previous process or
 * another remote app) can make registerApp() return true while
 * onAppStatusChanged never fires. The service therefore clears any
 * stale registration before every attempt, waits longer than the old
 * fixed 10s, and retries with growing backoff instead of surfacing
 * an error on the first timeout.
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

    /** How long to wait for a stale registration to clear. */
    const val STALE_CLEAR_TIMEOUT_MS = 2_500L

    const val FINAL_ERROR =
        "تعذر تسجيل Bluetooth HID. أغلق أي تطبيق ريموت بلوتوث آخر ثم أعد المحاولة."
}

/**
 * Connection order Ahmad asked for: Bluetooth first, then Wi-Fi,
 * and after both complete they work together.
 */
object ConnectionSequence {
    enum class Step { BLUETOOTH, WIFI, DONE }

    fun next(bluetoothConnected: Boolean, wifiConnected: Boolean): Step =
        when {
            !bluetoothConnected -> Step.BLUETOOTH
            !wifiConnected -> Step.WIFI
            else -> Step.DONE
        }

    /** Wi-Fi may only start once Bluetooth is up (or already was). */
    fun wifiMayStart(bluetoothConnected: Boolean): Boolean =
        bluetoothConnected
}
