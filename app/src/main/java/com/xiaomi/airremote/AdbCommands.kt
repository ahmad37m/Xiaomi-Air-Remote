package com.xiaomi.airremote

/** Pure command builders/parsers for Wireless ADB text input and volume. */
object AdbCommands {
    /** Single-quote a value for the TV's POSIX shell. */
    fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    fun needsUnicodePath(value: String): Boolean =
        value.any { it.code > 127 }

    /**
     * Arabic/Unicode cannot go through HID key usages or `input text`
     * (ASCII only). Put the text on the TV clipboard, then paste.
     * Tries, in order: ROM clipboard shell command, Clipper broadcast
     * (if installed), then reports failure so the caller can fall back.
     * The text travels base64-free but shell-quoted, so Arabic, spaces
     * and quotes survive.
     */
    fun unicodeTextCommand(value: String): String {
        val quoted = shellQuote(value)
        return "cmd clipboard set-primary-clip --text $quoted 2>/dev/null" +
            " || am broadcast -a clipper.set -e text $quoted >/dev/null 2>&1" +
            "; input keyevent 279"
    }

    /** ASCII fallback through `input text` (%s encodes spaces). */
    fun asciiTextCommand(value: String): String {
        val escaped = value
            .replace("%", "%%")
            .replace(" ", "%s")
            .replace("'", "\\'")
        return "input text " + shellQuote(escaped)
    }

    fun volumeGetCommand(): String =
        "cmd media_session volume --stream 3 --get 2>/dev/null" +
            " || dumpsys audio | grep -A 12 'STREAM_MUSIC'"

    fun volumeSetCommand(index: Int): String =
        "cmd media_session volume --stream 3 --set ${index.coerceAtLeast(0)}"

    data class VolumeLevel(val index: Int, val max: Int) {
        val percent: Int
            get() = if (max > 0) (index * 100 / max).coerceIn(0, 100) else 0
    }

    /** Parses `cmd media_session volume --get` or `dumpsys audio` output. */
    fun parseVolume(output: String): VolumeLevel? {
        Regex("""volume is (\d+) in range \[0\.\.(\d+)]""")
            .find(output)?.let {
                return VolumeLevel(
                    it.groupValues[1].toInt(),
                    it.groupValues[2].toInt()
                )
            }
        // dumpsys audio STREAM_MUSIC block:
        //   Max: 25
        //   Current: 12 (speaker): ...
        val block = output.substringAfter("STREAM_MUSIC", "")
        if (block.isEmpty()) return null
        val max = Regex("""Max:\s*(\d+)""").find(block)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val current = Regex("""Current:\s*(\d+)""").find(block)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (max <= 0) return null
        return VolumeLevel(current.coerceIn(0, max), max)
    }
}
