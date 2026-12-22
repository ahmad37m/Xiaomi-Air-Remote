package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionClientTest {
    @Test fun buildsArabicCommand() {
        val body = CompanionClient.buildCommand("type", text = "شاهد")
        assertTrue(body.contains("\"cmd\":\"type\""))
        assertTrue(body.contains("\"text\":\"شاهد\""))
        val seq = CompanionClient.seqOf(body)
        assertTrue(seq != null && seq > 0)
        assertEquals(seq, CompanionClient.ackOf("{\"ack\":$seq,\"ok\":true}"))
    }
    @Test fun parsesVolumeResponse() {
        val level = CompanionClient.parseVolume(
            "{\"ok\":true,\"volume\":{\"index\":12,\"max\":25," +
                "\"percent\":48,\"muted\":false}}"
        )
        assertEquals(12, level?.index)
        assertEquals(48, level?.percent)
        assertTrue(CompanionClient.isOk("{\"ok\":true}"))
    }
    @Test fun buildCommandWireShapeUnchanged() {
        // Same fields, order and escaping as the historical
        // hand-built body, so an old companion parses it identically
        // and the BLE canonical body/HMAC are unchanged.
        val body = CompanionClient.buildCommand(
            "type", text = "شاهد \"جديد\"\nسطر", percent = 48,
            pkg = "net.mbc.shahidTV"
        )
        val obj = ProtocolJson.parseObject(body)!!
        assertEquals(
            listOf("cmd", "seq", "id", "ts", "text", "percent",
                "package"),
            obj.entries.map { it.first }
        )
        assertEquals("شاهد \"جديد\"\nسطر", obj.string("text"))
        assertTrue(body.startsWith("{\"cmd\":\"type\",\"seq\":"))
        assertTrue(body.contains(
            "\"text\":\"شاهد \\\"جديد\\\"\\nسطر\""
        ))
        assertEquals(body, ProtocolJson.stringify(obj))
    }

    @Test fun responseFieldsCannotBeSpoofed() {
        // A fake ok/index inside an error string or nested object
        // fooled the historical regex extraction.
        val spoofed = "{\"ok\":false,\"error\":" +
            "\"failed \\\"ok\\\":true \\\"index\\\":99\"}"
        assertFalse(CompanionClient.isOk(spoofed))
        assertEquals(
            "failed \"ok\":true \"index\":99",
            CompanionClient.errorOf(spoofed)
        )
        assertNull(CompanionClient.parseVolume(spoofed))
        assertFalse(CompanionClient.accessibilityOf(
            "{\"ok\":true,\"nested\":{\"accessibility\":true}}"
        ))
        assertFalse(CompanionClient.isOk("{\"ok\":true,\"ok\":false}"))
        assertFalse(CompanionClient.isOk("not json"))
    }

    @Test fun stringFieldsAreFullyUnescaped() {
        val response = "{\"ok\":true,\"apps\":" +
            "\"com.a|تطبيق \\\"أ\\\";com.b|سطر\\nجديد\"}"
        assertEquals(
            "com.a|تطبيق \"أ\";com.b|سطر\nجديد",
            CompanionClient.stringField(response, "apps")
        )
    }

    @Test fun parsesFileListWithEscapedNames() {
        val response = "{\"ack\":3,\"ok\":true,\"files\":[" +
            "{\"name\":\"فيلم \\\"جديد\\\".mp4\",\"size\":123," +
            "\"mime\":\"video/mp4\"}," +
            "{\"name\":\"a\\\\b.txt\",\"size\":0," +
            "\"mime\":\"text/plain\"}]}"
        val files = CompanionClient.parseFileList(response)
        assertEquals(2, files.size)
        assertEquals("فيلم \"جديد\".mp4", files[0].name)
        assertEquals(123L, files[0].size)
        assertEquals("a\\b.txt", files[1].name)
        assertTrue(CompanionClient.parseFileList(
            "{\"ok\":true,\"files\":[]}"
        ).isEmpty())
        assertTrue(CompanionClient.parseFileList("garbage").isEmpty())
        // A files array buried in a string is not a file list.
        assertTrue(CompanionClient.parseFileList(
            "{\"ok\":true,\"error\":\"\\\"files\\\":[]\"}"
        ).isEmpty())
    }

    @Test fun formatsFileSizesInArabic() {
        assertEquals("512 بايت", CompanionClient.formatBytes(512))
        assertTrue(CompanionClient.formatBytes(1536).contains("كيلوبايت"))
        assertTrue(
            CompanionClient.formatBytes(5L * 1024 * 1024)
                .contains("ميغابايت")
        )
    }
}
