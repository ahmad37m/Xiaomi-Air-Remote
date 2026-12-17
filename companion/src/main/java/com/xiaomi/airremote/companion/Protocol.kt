package com.xiaomi.airremote.companion

/** Pure protocol helpers (unit-testable, no Android/JSON dependency). */
object Protocol {
    const val PORT = 8765

    data class Command(
        val cmd: String,
        val seq: Long? = null,
        val text: String? = null,
        val percent: Int? = null,
        val pkg: String? = null,
    )

    fun parseCommand(body: String): Command? {
        val cmd = stringField(body, "cmd") ?: return null
        return Command(
            cmd = cmd,
            seq = intField(body, "seq")?.toLong(),
            text = stringField(body, "text"),
            percent = intField(body, "percent"),
            pkg = stringField(body, "package"),
        )
    }

    fun stringField(body: String, key: String): String? {
        val match = Regex(
            "\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\""
        ).find(body) ?: return null
        return unescape(match.groupValues[1])
    }

    fun intField(body: String, key: String): Int? =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)")
            .find(body)?.groupValues?.get(1)?.toIntOrNull()

    fun escape(value: String): String = buildString {
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }

    fun unescape(value: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (val n = value[i + 1]) {
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'u' -> {
                        val hex = value.substring(i + 2, minOf(i + 6, value.length))
                        out.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                        i += 2 + hex.length
                    }
                    else -> { out.append(n); i += 2 }
                }
            } else {
                out.append(c); i++
            }
        }
        return out.toString()
    }

    fun okJson(extra: String = ""): String =
        if (extra.isEmpty()) "{\"ok\":true}" else "{\"ok\":true,$extra}"

    fun errorJson(message: String): String =
        "{\"ok\":false,\"error\":\"${escape(message)}\"}"

    fun volumeJson(index: Int, max: Int, muted: Boolean): String {
        val percent = if (max > 0) index * 100 / max else 0
        return "\"volume\":{\"index\":$index,\"max\":$max," +
            "\"percent\":$percent,\"muted\":$muted}"
    }

    /** Echo the command sequence id as its ACK in a JSON payload. */
    fun withAck(payload: String, seq: Long?): String {
        if (seq == null || !payload.startsWith("{")) return payload
        return "{\"ack\":$seq," + payload.drop(1)
    }

    fun percentToIndex(percent: Int, max: Int): Int =
        (percent.coerceIn(0, 100) * max + 50) / 100

    /** Keep only a plain file name: no folders, no traversal, no controls. */
    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .filter { it.code >= 0x20 && it !in "<>:\"/\\|?*" }
            .trim().trim('.')
        return base.ifEmpty { "file" }.take(180)
    }
}
