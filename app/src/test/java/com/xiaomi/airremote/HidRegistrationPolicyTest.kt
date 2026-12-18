package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HidRegistrationPolicyTest {

    @Test
    fun timeoutsGrowBeyondOldFixedTenSeconds() {
        assertEquals(15_000L, HidRegistrationPolicy.timeoutMs(1))
        assertEquals(20_000L, HidRegistrationPolicy.timeoutMs(2))
        assertEquals(30_000L, HidRegistrationPolicy.timeoutMs(5))
        assertEquals(30_000L, HidRegistrationPolicy.timeoutMs(99))
    }

    @Test
    fun backoffGrowsAndRetriesAreBounded() {
        assertEquals(1_000L, HidRegistrationPolicy.backoffMs(1))
        assertEquals(2_000L, HidRegistrationPolicy.backoffMs(2))
        assertEquals(4_000L, HidRegistrationPolicy.backoffMs(3))
        assertEquals(8_000L, HidRegistrationPolicy.backoffMs(4))
        assertTrue(HidRegistrationPolicy.shouldRetry(1))
        assertTrue(HidRegistrationPolicy.shouldRetry(4))
        assertFalse(
            HidRegistrationPolicy.shouldRetry(
                HidRegistrationPolicy.MAX_ATTEMPTS
            )
        )
    }

    @Test
    fun bluetoothConnectsBeforeWifi() {
        assertEquals(
            ConnectionSequence.Step.BLUETOOTH,
            ConnectionSequence.next(
                bluetoothConnected = false, wifiConnected = false
            )
        )
        assertEquals(
            ConnectionSequence.Step.BLUETOOTH,
            ConnectionSequence.next(
                bluetoothConnected = false, wifiConnected = true
            )
        )
        assertEquals(
            ConnectionSequence.Step.WIFI,
            ConnectionSequence.next(
                bluetoothConnected = true, wifiConnected = false
            )
        )
        assertEquals(
            ConnectionSequence.Step.DONE,
            ConnectionSequence.next(
                bluetoothConnected = true, wifiConnected = true
            )
        )
        assertFalse(ConnectionSequence.wifiMayStart(false))
        assertTrue(ConnectionSequence.wifiMayStart(true))
    }
}
