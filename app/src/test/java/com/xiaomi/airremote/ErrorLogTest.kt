package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorLogTest {

    @Test
    fun sanitizeMasksSecretsAndAddresses() {
        val clean = ErrorLog.sanitize(
            "فشل token=abcdef0123456789abcdef عند 192.168.1.50:5555 " +
                "و AA:BB:CC:DD:EE:FF ورمز 123456"
        )
        assertFalse(clean.contains("abcdef0123456789"))
        assertFalse(clean.contains("192.168"))
        assertFalse(clean.contains("AA:BB"))
        assertFalse(clean.contains("123456"))
        assertTrue(clean.contains("فشل"))
    }

    @Test
    fun sanitizeFlattensToOneLine() {
        assertEquals(
            "سطر أول سطر ثانٍ",
            ErrorLog.sanitize("سطر أول\nسطر\tثانٍ")
        )
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val entries = listOf(
            ErrorLog.Entry(1_700_000_000_000, "بلوتوث", "اتصل البلوتوث بالشاشة"),
            ErrorLog.Entry(1_700_000_060_000, "تسجيل HID", "لم يستجب النظام")
        )
        assertEquals(entries, ErrorLog.decode(ErrorLog.encode(entries)))
    }

    @Test
    fun decodeToleratesGarbageAndCapsEntries() {
        assertTrue(ErrorLog.decode(null).isEmpty())
        assertTrue(ErrorLog.decode("garbage\n\n1\tفقط").isEmpty())
        val many = (1..150).map {
            ErrorLog.Entry(it.toLong(), "وايفاي", "حدث $it")
        }
        assertEquals(
            ErrorLog.MAX_ENTRIES,
            ErrorLog.decode(ErrorLog.encode(many)).size
        )
    }
}
