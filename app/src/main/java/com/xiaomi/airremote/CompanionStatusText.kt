package com.xiaomi.airremote

/**
 * Arabic summaries of companion (TV) state shown in settings and
 * maintenance. Pure formatting over CompanionClient parsing,
 * extracted verbatim from MainActivity.
 */
internal object CompanionStatusText {

    /** Arabic system-state summary from the companion heartbeat. */
    fun describe(response: String): String {
        fun str(key: String) =
            CompanionClient.stringField(response, key)?.ifBlank { null } ?: "—"
        val storage = CompanionClient.longField(response, "storageFreeMb")
        val memory = CompanionClient.longField(response, "memoryFreeMb")
        val volume = CompanionClient.parseVolume(response)
        return buildString {
            append("الجهاز: ${str("model")} • Android ${str("android")}\n")
            append("التطبيق الحالي: ${str("foreground")}\n")
            append(
                "الصوت: " + (volume?.let { "${it.index} من ${it.max}" } ?: "—") +
                    " • الشاشة: ${CompanionClient.longField(response, "width") ?: "—"}" +
                    "×${CompanionClient.longField(response, "height") ?: "—"}\n"
            )
            append(
                "إمكانية الوصول: " +
                    if (CompanionClient.accessibilityOf(response)) "مفعّلة ✅" else "غير مفعّلة"
            )
            append("\nالشبكة: ${str("ip")}")
            if (storage != null && storage >= 0) {
                append(" • تخزين متاح: ${storage / 1024}GB")
            }
            if (memory != null && memory >= 0) {
                append(" • ذاكرة متاحة: ${memory}MB")
            }
            append("\nإصدار المرافق: ${str("version")}")
            val error = CompanionClient.stringField(response, "lastError")
            if (!error.isNullOrBlank()) append("\nآخر خطأ: $error")
        }
    }
}
