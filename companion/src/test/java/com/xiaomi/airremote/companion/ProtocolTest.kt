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
    @Test fun parseCommandRejectsSpoofedAndMalformed() {
        // A cmd inside the typed text must not become the command.
        assertEquals("type", Protocol.parseCommand(
            "{\"cmd\":\"type\",\"text\":\"\\\"cmd\\\":\\\"launch\\\"\"}"
        )?.cmd)
        assertNull(Protocol.parseCommand(
            "{\"text\":\"\\\"cmd\\\":\\\"launch\\\"\"}"
        ))
        assertNull(Protocol.parseCommand(
            "{\"nested\":{\"cmd\":\"launch\"}}"
        ))
        // Duplicate keys: signer and companion must never disagree
        // about which cmd/id/sig counts.
        assertNull(Protocol.parseCommand(
            "{\"cmd\":\"ping\",\"cmd\":\"launch\"}"
        ))
        assertNull(Protocol.parseCommand(
            "{\"cmd\":\"ping\",\"id\":\"a\",\"id\":\"b\",\"ts\":1}"
        ))
        assertNull(Protocol.parseCommand("{\"cmd\":\"ping\",}"))
        assertNull(Protocol.parseCommand("{\"cmd\":\"ping\"} x"))
        assertNull(Protocol.parseCommand("{\"cmd\":42}"))
        // Typed fields stay typed: no silent truncation/coercion.
        assertNull(Protocol.parseCommand(
            "{\"cmd\":\"volume_set\",\"percent\":48.5}"
        )?.percent)
        assertNull(Protocol.parseCommand(
            "{\"cmd\":\"volume_set\",\"percent\":\"48\"}"
        )?.percent)
    }

    @Test fun withAckPrependsAndReplacesExistingAck() {
        assertEquals(
            "{\"ack\":7,\"ok\":true,\"version\":\"1.0.11\"}",
            Protocol.withAck(
                "{\"ok\":true,\"version\":\"1.0.11\"}", 7
            )
        )
        assertEquals(
            "{\"ack\":9,\"ok\":true}",
            Protocol.withAck("{\"ok\":true,\"ack\":1}", 9)
        )
        assertEquals(
            "{\"ok\":true}", Protocol.withAck("{\"ok\":true}", null)
        )
        // Nested volume object survives byte-identical.
        assertEquals(
            "{\"ack\":3,\"ok\":true,\"volume\":{\"index\":12," +
                "\"max\":25,\"percent\":48,\"muted\":false}}",
            Protocol.withAck(
                "{\"ok\":true," + Protocol.volumeJson(12, 25, false) +
                    "}", 3
            )
        )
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
