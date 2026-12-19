package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbCommandsTest {
    @Test
    fun shellQuoteEscapesSingleQuotes() {
        assertEquals("'مرحبا بالعالم'", AdbCommands.shellQuote("مرحبا بالعالم"))
        assertEquals("'it'\\''s'", AdbCommands.shellQuote("it's"))
    }

    @Test
    fun arabicNeedsUnicodePath() {
        assertTrue(AdbCommands.needsUnicodePath("بحث عن فيلم"))
        assertFalse(AdbCommands.needsUnicodePath("search 123"))
        val command = AdbCommands.unicodeTextCommand("مرحبا")
        assertTrue(command.contains("input keyevent 279"))
        // Clipboard goes through the companion bridge (no shell
        // clipboard command exists), base64-encoded, and paste only
        // happens on confirmed result=1.
        assertTrue(command.contains(AdbCommands.COMPANION_CLIPBOARD_ACTION))
        // Explicit component: implicit broadcasts never reach manifest
        // receivers on Android 8+.
        assertTrue(command.contains("-n " + AdbCommands.COMPANION_CLIPBOARD_COMPONENT))
        assertTrue(command.contains("result=1"))
        assertTrue(!command.contains("cmd clipboard"))
        val encoded = java.util.Base64.getEncoder()
            .encodeToString("مرحبا".toByteArray(Charsets.UTF_8))
        assertTrue(command.contains(encoded))
    }

    @Test
    fun unicodePasteNeedsConfirmationMarker() {
        assertTrue(
            AdbCommands.unicodePasteConfirmed(
                "Broadcast completed: result=1\nMI_REMOTE_PASTED"
            )
        )
        assertFalse(
            AdbCommands.unicodePasteConfirmed("MI_REMOTE_CLIPBOARD_FAILED")
        )
        assertFalse(AdbCommands.unicodePasteConfirmed(""))
    }

    @Test
    fun parsesMediaSessionVolume() {
        val level = AdbCommands.parseVolume(
            "volume is 12 in range [0..25]"
        )
        assertEquals(12, level?.index)
        assertEquals(25, level?.max)
        assertEquals(48, level?.percent)
    }

    @Test
    fun parsesDumpsysAudioVolume() {
        val output = """
            - STREAM_MUSIC:
               Muted: false
               Min: 0
               Max: 25
               Current: 20 (speaker): 2, (headset): 10
        """.trimIndent()
        val level = AdbCommands.parseVolume(output)
        assertEquals(20, level?.index)
        assertEquals(80, level?.percent)
    }

    @Test
    fun unknownVolumeOutputIsNull() {
        assertNull(AdbCommands.parseVolume(""))
        assertNull(AdbCommands.parseVolume("no volume here"))
    }

    @Test
    fun asciiTextEscapesForInputTextAndShell() {
        assertEquals(
            "input text 'hello%sworld'",
            AdbCommands.asciiTextCommand("hello world")
        )
        // Quote is shell-escaped by shellQuote, never backslash-typed.
        assertEquals(
            "input text 'it'\\''s%%'",
            AdbCommands.asciiTextCommand("it's%")
        )
    }
}
