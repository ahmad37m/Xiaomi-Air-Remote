package com.xiaomi.airremote

/** Pure command builders/parsers for Wireless ADB text input and volume. */
object AdbCommands {
    /** Single-quote a value for the TV's POSIX shell. */
    fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    fun needsUnicodePath(value: String): Boolean =
        value.any { it.code > 127 }

    /** Broadcast the companion app listens to for clipboard text. */
    const val COMPANION_CLIPBOARD_ACTION =
        "com.xiaomi.airremote.companion.SET_CLIPBOARD"

    /**
     * Explicit receiver component. An implicit broadcast with a custom
     * action is never delivered to a manifest receiver on Android 8+
     * (implicit-broadcast ban), which is why the clipboard bridge
     * silently never confirmed on the TV.
     */
    const val COMPANION_CLIPBOARD_COMPONENT =
        "com.xiaomi.airremote.companion/.ClipboardReceiver"

    const val PASTE_OK_MARKER = "MI_REMOTE_PASTED"
    const val PASTE_FAILED_MARKER = "MI_REMOTE_CLIPBOARD_FAILED"

    /**
     * Arabic/Unicode cannot go through HID key usages or `input text`
     * (ASCII only), and modern Android has no shell clipboard command at
     * all (`cmd clipboard` has no shell implementation), so the old
     * clipboard command failed silently. The companion app on the TV is
     * the clipboard bridge: this asks it (base64, so Arabic/spaces/quotes
     * survive the shell) to set the clipboard, and only pastes
     * (KEYCODE_PASTE 279) when the companion confirms with result=1.
     * The output marker lets the caller verify instead of assuming.
     */
    fun unicodeTextCommand(value: String): String {
        val encoded = java.util.Base64.getEncoder()
            .encodeToString(value.toByteArray(Charsets.UTF_8))
        return "out=\$(am broadcast -n $COMPANION_CLIPBOARD_COMPONENT " +
            "-a $COMPANION_CLIPBOARD_ACTION " +
            "--es text_b64 $encoded 2>/dev/null); echo \"\$out\"; " +
            "case \"\$out\" in *'result=1'*) input keyevent 279; " +
            "echo $PASTE_OK_MARKER;; *) echo $PASTE_FAILED_MARKER;; esac"
    }

    /** True only when the TV confirmed clipboard set + paste was sent. */
    fun unicodePasteConfirmed(output: String): Boolean =
        output.contains(PASTE_OK_MARKER)

    /** ASCII fallback through `input text` (%s encodes spaces). */
    fun asciiTextCommand(value: String): String {
        // shellQuote already escapes single quotes for the shell;
        // adding a backslash would type it literally on the TV.
        val escaped = value
            .replace("%", "%%")
            .replace(" ", "%s")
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
