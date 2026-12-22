package com.xiaomi.airremote

/**
 * Pure policy for Bluetooth HID registration.
 *
 * Android allows exactly one registered HID app per phone, and the
 * holder is recorded by UID in the Bluetooth stack: while a request
 * is pending, asking again returns false immediately -- even when
 * the holder is this same app. So registration is single-flight:
 * one request per process, a long undisturbed wait for the native
 * callback, and on failure one unregister whose callback (or a
 * bounded grace wait) is awaited before a single re-register.
 * Automatic restarts after a final failure cool down instead of
 * churning the stack every couple of minutes; an explicit user
 * retry always starts immediately. Every stage is recorded in the
 * in-app error report.
 */
object HidRegistrationPolicy {
    const val MAX_ATTEMPTS = 2

    /** Undisturbed wait for onAppStatusChanged per attempt. */
    fun timeoutMs(attempt: Int): Long = 45_000L

    /** Delay before the single re-register after unregistering. */
    fun backoffMs(attempt: Int): Long = 5_000L

    /** Grace wait for the unregister callback before proceeding. */
    const val UNREGISTER_WAIT_MS = 10_000L

    /** Automatic cycles do not restart sooner than this. */
    const val AUTO_RETRY_COOLDOWN_MS = 600_000L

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
