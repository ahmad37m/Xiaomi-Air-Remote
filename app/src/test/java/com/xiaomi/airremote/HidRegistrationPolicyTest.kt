package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HidRegistrationPolicyTest {

    @Test
    fun singleLongUndisturbedWaitPerAttempt() {
        assertEquals(45_000L, HidRegistrationPolicy.timeoutMs(1))
        assertEquals(45_000L, HidRegistrationPolicy.timeoutMs(2))
        assertEquals(2, HidRegistrationPolicy.MAX_ATTEMPTS)
        assertEquals(10_000L, HidRegistrationPolicy.UNREGISTER_WAIT_MS)
        assertEquals(
            600_000L, HidRegistrationPolicy.AUTO_RETRY_COOLDOWN_MS
        )
    }

    @Test
    fun onlyOneReRegisterAfterUnregister() {
        assertEquals(5_000L, HidRegistrationPolicy.backoffMs(1))
        assertTrue(HidRegistrationPolicy.shouldRetry(1))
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
        assertTrue(ConnectionSequence.wifiMayStart(false))
        assertTrue(ConnectionSequence.wifiMayStart(true))
    }
}
