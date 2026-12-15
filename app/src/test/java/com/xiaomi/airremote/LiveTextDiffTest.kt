package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveTextDiffTest {

    @Test
    fun singleArabicCharInsertsImmediately() {
        assertEquals(LiveTextDiff.Ops(0, "ب"), LiveTextDiff.diff("", "ب"))
        assertEquals(LiveTextDiff.Ops(0, "ح"), LiveTextDiff.diff("ب", "بح"))
        assertEquals(LiveTextDiff.Ops(0, "ث"), LiveTextDiff.diff("بح", "بحث"))
    }

    @Test
    fun backspaceDeletesOneChar() {
        assertEquals(LiveTextDiff.Ops(1, ""), LiveTextDiff.diff("بحث", "بح"))
        assertEquals(LiveTextDiff.Ops(1, ""), LiveTextDiff.diff("a", ""))
    }

    @Test
    fun spaceAndEnterInsert() {
        assertEquals(LiveTextDiff.Ops(0, " "), LiveTextDiff.diff("بحث", "بحث "))
        assertEquals(LiveTextDiff.Ops(0, "\n"), LiveTextDiff.diff("بحث", "بحث\n"))
    }

    @Test
    fun replacementAndPaste() {
        assertEquals(LiveTextDiff.Ops(1, "x"), LiveTextDiff.diff("abc", "abx"))
        assertEquals(
            LiveTextDiff.Ops(0, "مرحبا بالعالم"),
            LiveTextDiff.diff("", "مرحبا بالعالم")
        )
        assertEquals(LiveTextDiff.Ops(0, ""), LiveTextDiff.diff("نفس", "نفس"))
    }

    @Test
    fun applyingOpsReproducesNewText() {
        val cases = listOf(
            "" to "a", "بحث" to "بحث عن", "hello" to "hallo",
            "abc" to "xyz", "مرحبا" to "مرحب", "test" to "testing"
        )
        for ((old, new) in cases) {
            val ops = LiveTextDiff.diff(old, new)
            // Simulate a TV field with the cursor at the end of the
            // common prefix region: delete then insert.
            var prefix = 0
            while (prefix < minOf(old.length, new.length) &&
                old[prefix] == new[prefix]
            ) prefix++
            val result = old.substring(0, prefix) + ops.insert +
                old.substring(prefix + ops.backspaces)
            assertEquals(new, result)
        }
    }
}
