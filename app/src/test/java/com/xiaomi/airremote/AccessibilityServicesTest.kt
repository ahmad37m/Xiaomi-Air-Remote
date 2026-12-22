package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityServicesTest {

    private val monet = "com.klevico.monet/.HomeKeyService"
    private val tvService = "com.example.tvservice/.TvService"
    private val companion = AccessibilityServices.COMPANION_COMPONENT

    @Test
    fun `appending companion preserves MONET and TVSERVICE`() {
        val merged = AccessibilityServices.mergedWith(
            "$monet:$tvService", companion
        )
        assertEquals("$monet:$tvService:$companion", merged)
    }

    @Test
    fun `empty and null lists become just the companion`() {
        assertEquals(companion, AccessibilityServices.mergedWith(null, companion))
        assertEquals(companion, AccessibilityServices.mergedWith("", companion))
        assertEquals(
            companion, AccessibilityServices.mergedWith("null", companion)
        )
    }

    @Test
    fun `already enabled companion is not duplicated`() {
        val raw = "$monet:$companion"
        assertEquals(raw, AccessibilityServices.mergedWith(raw, companion))
    }

    @Test
    fun `short component form counts as already present`() {
        val raw = "$monet:com.xiaomi.airremote.companion" +
            "/.TypingAccessibilityService"
        assertEquals(raw, AccessibilityServices.mergedWith(raw, companion))
    }

    @Test
    fun `duplicates and blanks in the existing list are cleaned`() {
        val merged = AccessibilityServices.mergedWith(
            "$monet::$monet: $tvService ", companion
        )
        assertEquals("$monet:$tvService:$companion", merged)
    }

    @Test
    fun `package enabled check matches whole package only`() {
        val raw = "$monet:$tvService"
        assertTrue(
            AccessibilityServices.isPackageEnabled(raw, "com.klevico.monet")
        )
        assertFalse(
            AccessibilityServices.isPackageEnabled(
                raw, "com.xiaomi.airremote.companion"
            )
        )
        assertFalse(AccessibilityServices.isPackageEnabled(null, "com.klevico.monet"))
    }
}
