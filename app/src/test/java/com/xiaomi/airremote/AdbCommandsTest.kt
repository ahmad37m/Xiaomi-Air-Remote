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
        assertTrue(
            AdbCommands.unicodeTextCommand("مرحبا")
                .contains("input keyevent 279")
        )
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
}
