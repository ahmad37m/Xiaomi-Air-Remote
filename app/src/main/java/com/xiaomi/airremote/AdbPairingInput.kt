package com.xiaomi.airremote

/**
 * Pure parsing for the Wireless Debugging pairing form. The TV pairing
 * screen shows "IP:port" plus a 6-digit code; accepting that exact text
 * (or a separate optional port field) means pairing never depends on
 * mDNS discovery alone.
 */
object AdbPairingInput {
    data class Target(val host: String, val pairingPort: Int?)

    /**
     * @param hostField IP, optionally "IP:port" as shown on the TV.
     * @param portField optional manual pairing port; wins over hostField.
     * @return null when the host is blank or a supplied port is invalid.
     */
    fun parse(hostField: String, portField: String): Target? {
        val raw = hostField.trim()
        if (raw.isEmpty()) return null
        var host = raw
        var embeddedPort: Int? = null
        val colon = raw.lastIndexOf(':')
        if (colon > 0 && raw.count { it == ':' } == 1) {
            val suffix = raw.substring(colon + 1)
            if (suffix.isNotEmpty() && suffix.all { it.isDigit() }) {
                embeddedPort = suffix.toIntOrNull()
                host = raw.substring(0, colon).trim()
            }
        }
        if (host.isEmpty()) return null
        val manual = portField.trim()
        val port = when {
            manual.isEmpty() -> embeddedPort
            manual.all { it.isDigit() } -> manual.toIntOrNull()
            else -> return null
        }
        if (port != null && port !in 1..65535) return null
        return Target(host, port)
    }

    /** Arabic guidance shown instead of a stack trace when pairing fails. */
    fun failureGuidance(detail: String?): String = buildString {
        append("تعذر إقران التلفزيون عبر Wi-Fi.")
        if (!detail.isNullOrBlank()) append("\nالسبب: ").append(detail)
        append(
            "\n\nتأكد من الآتي ثم أعد المحاولة:\n" +
                "• أبقِ شاشة «الإقران برمز» في «تصحيح الأخطاء اللاسلكي» " +
                "مفتوحة على التلفزيون أثناء الإقران، فالرمز والمنفذ " +
                "يتغيران عند إغلاقها.\n" +
                "• الجوال والتلفزيون على شبكة Wi-Fi نفسها.\n" +
                "• أوقف أي VPN على الجوال.\n" +
                "• إن استمر الفشل، انسخ عنوان IP ومنفذ الإقران الظاهرين " +
                "على شاشة التلفزيون في حقلي العنوان والمنفذ هنا " +
                "(إدخال يدوي لا يعتمد على الاكتشاف التلقائي).",
        )
    }
}
