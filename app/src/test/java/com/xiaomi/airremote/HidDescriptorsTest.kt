package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HidDescriptorsTest {

    private fun ByteArray.containsSequence(vararg bytes: Int): Boolean {
        val needle = ByteArray(bytes.size) { bytes[it].toByte() }
        if (needle.isEmpty() || needle.size > size) return false
        for (start in 0..size - needle.size) {
            var matches = true
            for (offset in needle.indices) {
                if (this[start + offset] != needle[offset]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }

    @Test
    fun fullDescriptorContainsMouseKeyboardAndConsumer() {
        val descriptor = HidDescriptors.fullDescriptor()
        // Usage Page (Generic Desktop), Usage (Mouse)
        assertTrue(descriptor.containsSequence(0x05, 0x01, 0x09, 0x02))
        // Report ID 1 (mouse)
        assertTrue(descriptor.containsSequence(0x85, 0x01))
        // Usage (Keyboard), Report ID 2
        assertTrue(descriptor.containsSequence(0x05, 0x01, 0x09, 0x06))
        assertTrue(descriptor.containsSequence(0x85, 0x02))
        // Usage Page (Consumer), Usage (Consumer Control), Report ID 3
        assertTrue(descriptor.containsSequence(0x05, 0x0C, 0x09, 0x01))
        assertTrue(descriptor.containsSequence(0x85, 0x03))
    }

    @Test
    fun shahidDescriptorHasNoMouseButKeepsKeyboardAndConsumer() {
        val descriptor = HidDescriptors.keyboardConsumerDescriptor()
        // No mouse usage and no mouse report ID.
        assertFalse(descriptor.containsSequence(0x05, 0x01, 0x09, 0x02))
        assertFalse(descriptor.containsSequence(0x85, 0x01))
        // Keyboard and consumer collections remain, with stable report IDs.
        assertTrue(descriptor.containsSequence(0x05, 0x01, 0x09, 0x06))
        assertTrue(descriptor.containsSequence(0x85, 0x02))
        assertTrue(descriptor.containsSequence(0x05, 0x0C, 0x09, 0x01))
        assertTrue(descriptor.containsSequence(0x85, 0x03))
    }

    @Test
    fun descriptorsHaveBalancedCollections() {
        for (descriptor in listOf(
            HidDescriptors.fullDescriptor(),
            HidDescriptors.keyboardConsumerDescriptor()
        )) {
            val opens = descriptor.count { it == 0xA1.toByte() }
            val closes = descriptor.count { it == 0xC0.toByte() }
            assertEquals(opens, closes)
        }
    }

    @Test
    fun sensitivityConversionRoundTripsAndClamps() {
        assertEquals(
            AirMouseSensitivity.DEFAULT,
            AirMouseSensitivity.progressToSensitivity(
                AirMouseSensitivity.sensitivityToProgress(
                    AirMouseSensitivity.DEFAULT
                )
            ),
            0.001f
        )
        assertEquals(
            AirMouseSensitivity.MIN,
            AirMouseSensitivity.progressToSensitivity(-50),
            0.001f
        )
        assertEquals(
            AirMouseSensitivity.MAX,
            AirMouseSensitivity.progressToSensitivity(5000),
            0.001f
        )
        assertEquals(0, AirMouseSensitivity.sensitivityToProgress(0f))
        assertEquals(
            AirMouseSensitivity.SLIDER_MAX,
            AirMouseSensitivity.sensitivityToProgress(99999f)
        )
    }

    @Test
    fun shahidPackageDetection() {
        assertTrue(isShahidPackage("net.mbc.shahidTV"))
        assertTrue(isShahidPackage("net.mbc.shahid"))
        assertFalse(isShahidPackage("com.google.android.youtube.tv"))
    }
}
