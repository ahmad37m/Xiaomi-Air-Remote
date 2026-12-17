package com.xiaomi.airremote.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolTest {
    @Test fun parsesArabicTypeCommand() {
        val cmd = Protocol.parseCommand(
            "{\"cmd\":\"type\",\"text\":\"بحث شاهد \\\"جديد\\\"\"}"
        )
        assertEquals("type", cmd?.cmd)
        assertEquals("بحث شاهد \"جديد\"", cmd?.text)
    }
    @Test fun parsesVolumeAndLaunch() {
        assertEquals(48, Protocol.parseCommand(
            "{\"cmd\":\"volume_set\",\"percent\":48}")?.percent)
        assertEquals("com.shahid", Protocol.parseCommand(
            "{\"cmd\":\"launch\",\"package\":\"com.shahid\"}")?.pkg)
        assertNull(Protocol.parseCommand("{}"))
    }
    @Test fun percentToIndexClamps() {
        assertEquals(12, Protocol.percentToIndex(48, 25))
        assertEquals(25, Protocol.percentToIndex(150, 25))
        assertEquals(0, Protocol.percentToIndex(-5, 25))
    }
    @Test fun escapeRoundTrip() {
        val original = "عربي \"x\" \\ سطر\nجديد"
        assertEquals(original, Protocol.unescape(Protocol.escape(original)))
    }
    @Test fun sanitizesUploadedFileNames() {
        assertEquals("movie.mp4", Protocol.sanitizeFileName("movie.mp4"))
        assertEquals(
            "passwd", Protocol.sanitizeFileName("../../etc/passwd")
        )
        assertEquals(
            "a b.txt", Protocol.sanitizeFileName("C:\\tmp\\a b.txt")
        )
        assertEquals("file", Protocol.sanitizeFileName("..."))
    }
}
