package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeOnLanTest {

    @Test
    fun normalizeMacAcceptsCommonForms() {
        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            WakeOnLan.normalizeMac("aa-bb-cc-dd-ee-ff")
        )
        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            WakeOnLan.normalizeMac("aabbccddeeff")
        )
        assertEquals(
            "AA:BB:CC:DD:EE:FF",
            WakeOnLan.normalizeMac(" AA:BB:CC:DD:EE:FF ")
        )
    }

    @Test
    fun normalizeMacRejectsBadAddresses() {
        assertNull(WakeOnLan.normalizeMac(null))
        assertNull(WakeOnLan.normalizeMac(""))
        assertNull(WakeOnLan.normalizeMac("AA:BB:CC"))
        assertNull(WakeOnLan.normalizeMac("ZZ:BB:CC:DD:EE:FF"))
        assertNull(WakeOnLan.normalizeMac("00:00:00:00:00:00"))
        assertNull(WakeOnLan.normalizeMac("FF:FF:FF:FF:FF:FF"))
    }

    @Test
    fun magicPacketShape() {
        val packet = WakeOnLan.magicPacket("01:02:03:04:05:06")!!
        assertEquals(102, packet.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), packet[i])
        for (repeat in 0 until 16) {
            for (i in 0 until 6) {
                assertEquals((i + 1).toByte(), packet[6 + repeat * 6 + i])
            }
        }
        assertNull(WakeOnLan.magicPacket("not-a-mac"))
    }

    @Test
    fun broadcastTargetsIncludeSubnetBroadcast() {
        assertEquals(
            listOf("255.255.255.255", "192.168.1.255"),
            WakeOnLan.broadcastTargets("192.168.1.20")
        )
        assertEquals(
            listOf("255.255.255.255"),
            WakeOnLan.broadcastTargets(null)
        )
        assertEquals(
            listOf("255.255.255.255"),
            WakeOnLan.broadcastTargets("bad")
        )
    }

    @Test
    fun wakeCooldownRateLimitsAutomaticSends() {
        assertTrue(WakeCooldown.canSend(0L, 1_000L))
        assertFalse(WakeCooldown.canSend(1_000L, 2_000L))
        assertTrue(
            WakeCooldown.canSend(
                1_000L, 1_000L + WakeCooldown.COOLDOWN_MS
            )
        )
    }

    @Test
    fun firstRunGuideShowsOnceOnly() {
        assertTrue(
            FirstRunGuide.shouldShow(
                alreadyShown = false, pairingRevoked = false
            )
        )
        assertFalse(
            FirstRunGuide.shouldShow(
                alreadyShown = true, pairingRevoked = false
            )
        )
        assertFalse(
            FirstRunGuide.shouldShow(
                alreadyShown = false, pairingRevoked = true
            )
        )
    }
}
