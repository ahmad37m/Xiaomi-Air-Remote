package com.xiaomi.airremote

/**
 * The one connection status, identical in header and settings.
 * Bluetooth and Wi-Fi are independent connections: each is named
 * with its own state, so one being up never masks the other being
 * down, and neither is ever forced to accompany the other.
 */
internal object ConnectionStatus {

    fun text(bluetooth: Boolean, wifi: Boolean): String = when {
        bluetooth && wifi -> "البلوتوث متصل • الوايفاي متصل"
        bluetooth -> "البلوتوث متصل • الوايفاي غير متصل"
        wifi -> "الوايفاي متصل • البلوتوث غير متصل"
        else -> "البلوتوث والوايفاي غير متصلين"
    }

    /** One-word header status, readable at a glance. */
    fun shortText(bluetooth: Boolean, wifi: Boolean): String = when {
        bluetooth && wifi -> "متصل"
        bluetooth -> "بلوتوث"
        wifi -> "وايفاي"
        else -> "غير متصل"
    }
}
