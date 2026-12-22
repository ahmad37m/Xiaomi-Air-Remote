package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionStatusTest {

    @Test
    fun `both connections up are both named`() {
        assertEquals(
            "البلوتوث متصل • الوايفاي متصل",
            ConnectionStatus.text(bluetooth = true, wifi = true)
        )
    }

    @Test
    fun `bluetooth alone never masks missing wifi`() {
        assertEquals(
            "البلوتوث متصل • الوايفاي غير متصل",
            ConnectionStatus.text(bluetooth = true, wifi = false)
        )
    }

    @Test
    fun `wifi alone never masks missing bluetooth`() {
        assertEquals(
            "الوايفاي متصل • البلوتوث غير متصل",
            ConnectionStatus.text(bluetooth = false, wifi = true)
        )
    }

    @Test
    fun `header status is one word`() {
        assertEquals(
            "متصل",
            ConnectionStatus.shortText(bluetooth = true, wifi = true)
        )
        assertEquals(
            "بلوتوث",
            ConnectionStatus.shortText(bluetooth = true, wifi = false)
        )
        assertEquals(
            "وايفاي",
            ConnectionStatus.shortText(bluetooth = false, wifi = true)
        )
        assertEquals(
            "غير متصل",
            ConnectionStatus.shortText(bluetooth = false, wifi = false)
        )
    }

    @Test
    fun `neither connection up`() {
        assertEquals(
            "البلوتوث والوايفاي غير متصلين",
            ConnectionStatus.text(bluetooth = false, wifi = false)
        )
    }
}
