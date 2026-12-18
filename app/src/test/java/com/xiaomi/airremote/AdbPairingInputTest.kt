package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbPairingInputTest {
    @Test
    fun plainIpWithoutPortUsesDiscovery() {
        assertEquals(
            AdbPairingInput.Target("192.168.1.63", null),
            AdbPairingInput.parse(" 192.168.1.63 ", ""),
        )
    }

    @Test
    fun ipColonPortAsShownOnTv() {
        assertEquals(
            AdbPairingInput.Target("192.168.1.63", 37123),
            AdbPairingInput.parse("192.168.1.63:37123", ""),
        )
    }

    @Test
    fun manualPortFieldWins() {
        assertEquals(
            AdbPairingInput.Target("192.168.1.63", 40000),
            AdbPairingInput.parse("192.168.1.63:37123", "40000"),
        )
    }

    @Test
    fun invalidInputRejected() {
        assertNull(AdbPairingInput.parse("", ""))
        assertNull(AdbPairingInput.parse("192.168.1.63", "abc"))
        assertNull(AdbPairingInput.parse("192.168.1.63", "70000"))
        assertNull(AdbPairingInput.parse("192.168.1.63:0", ""))
    }

    @Test
    fun guidanceMentionsAutomaticPairingAndVpn() {
        val text = AdbPairingInput.failureGuidance("انتهت المهلة")
        assertTrue(text.contains("انتهت المهلة"))
        assertTrue(text.contains("VPN"))
        assertTrue(text.contains("لا حاجة لإدخال عنوان أو منفذ أو رمز"))
    }
}
