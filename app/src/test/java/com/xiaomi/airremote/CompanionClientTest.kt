package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionClientTest {
    @Test fun buildsArabicCommand() {
        val body = CompanionClient.buildCommand("type", text = "شاهد")
        assertEquals("{\"cmd\":\"type\",\"text\":\"شاهد\"}", body)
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
}
