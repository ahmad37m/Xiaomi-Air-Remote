package com.xiaomi.airremote

import org.junit.Assert.assertEquals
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
    @Test fun formatsFileSizesInArabic() {
        assertEquals("512 بايت", CompanionClient.formatBytes(512))
        assertTrue(CompanionClient.formatBytes(1536).contains("كيلوبايت"))
        assertTrue(
            CompanionClient.formatBytes(5L * 1024 * 1024)
                .contains("ميغابايت")
        )
    }
}
