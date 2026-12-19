package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoritesTest {

    @Test
    fun defaultsAreTheFourKnownApps() {
        assertEquals(
            listOf(
                "com.intigral.jawwytv",
                "com.netflix.ninja",
                "net.mbc.shahidTV",
                "com.google.android.youtube.tv"
            ),
            KnownTvApps.defaults.map { it.packageName }
        )
        assertEquals(
            listOf("com.intigral.jawwytv", "net.gadm.tv"),
            KnownTvApps.candidatesFor("com.intigral.jawwytv")
        )
        assertEquals(
            listOf("net.mbc.shahidTV", "net.mbc.shahid"),
            KnownTvApps.candidatesFor("net.mbc.shahid")
        )
    }

    @Test
    fun seedingPrependsDefaultsOnceAndKeepsSavedOrder() {
        val seeded = FavoritesLogic.seedDefaults(
            listOf("com.example.custom", "com.netflix.ninja"),
            alreadySeeded = false
        )
        assertEquals(
            listOf(
                "com.intigral.jawwytv",
                "net.mbc.shahidTV",
                "com.google.android.youtube.tv",
                "com.example.custom",
                "com.netflix.ninja"
            ),
            seeded
        )
        // After seeding, a deleted default stays deleted.
        val afterDelete = FavoritesLogic.remove(seeded, "com.netflix.ninja")
        assertEquals(
            afterDelete,
            FavoritesLogic.seedDefaults(afterDelete, alreadySeeded = true)
        )
    }

    @Test
    fun addRejectsDuplicatesIncludingAliases() {
        val current = listOf("net.mbc.shahidTV")
        assertNull(FavoritesLogic.add(current, "net.mbc.shahidTV"))
        assertNull(FavoritesLogic.add(current, "net.mbc.shahid"))
        assertEquals(
            listOf("net.mbc.shahidTV", "com.example.new"),
            FavoritesLogic.add(current, "com.example.new")
        )
    }

    @Test
    fun moveAndRemoveKeepOrder() {
        val current = listOf("a.a", "b.b", "c.c")
        assertEquals(listOf("b.b", "a.a", "c.c"), FavoritesLogic.move(current, 1, -1))
        assertEquals(current, FavoritesLogic.move(current, 0, -1))
        assertEquals(current, FavoritesLogic.move(current, 2, 1))
        assertEquals(listOf("a.a", "c.c"), FavoritesLogic.remove(current, "b.b"))
    }

    @Test
    fun launchAttemptsAreOrdered() {
        assertEquals(
            listOf(
                "am start -n 'com.netflix.ninja/.MainActivity'",
                "monkey -p com.netflix.ninja " +
                    "-c android.intent.category.LEANBACK_LAUNCHER 1",
                "monkey -p com.netflix.ninja 1"
            ),
            TvLaunchCommands.attempts("com.netflix.ninja", ".MainActivity")
        )
        assertEquals(
            2,
            TvLaunchCommands.attempts("com.netflix.ninja", "bad;rm").size
        )
        // A $ in an inner-class component must not expand in the shell.
        assertEquals(
            "am start -n 'com.example/.Main\$Inner'",
            TvLaunchCommands.attempts("com.example", ".Main\$Inner").first()
        )
    }

    @Test
    fun resolvedComponentParsing() {
        val output = "priority=0 preferredOrder=0 match=0x108000\n" +
            "com.google.android.youtube.tv/com.google.android.apps.youtube.tv.activity.ShellActivity\n"
        assertEquals(
            "com.google.android.apps.youtube.tv.activity.ShellActivity",
            TvLaunchCommands.parseResolvedComponent(
                output, "com.google.android.youtube.tv"
            )
        )
        assertNull(
            TvLaunchCommands.parseResolvedComponent(output, "com.netflix.ninja")
        )
    }

    @Test
    fun foregroundDetection() {
        val focused = "  mCurrentFocus=Window{abc u0 com.netflix.ninja/.MainActivity}"
        assertTrue(
            TvLaunchCommands.isPackageForeground(focused, "com.netflix.ninja")
        )
        assertFalse(
            TvLaunchCommands.isPackageForeground(
                focused, "com.google.android.youtube.tv"
            )
        )
        val unrelated = "  mCurrentFocus=Window{abc u0 com.example/.Main}\n" +
            "  some other line mentioning com.netflix.ninja"
        assertFalse(
            TvLaunchCommands.isPackageForeground(unrelated, "com.netflix.ninja")
        )
    }

    @Test
    fun parseSavedRecoversLiteralSeparatorAndDropsCorrupt() {
        // Older build saved with a literal backslash-n separator.
        val raw = "com.netflix.ninja\\nnet.mbc.shahidTV\\n!!corrupt!!\\ncom.netflix.ninja"
        assertEquals(
            listOf("com.netflix.ninja", "net.mbc.shahidTV"),
            FavoritesLogic.parseSaved(raw)
        )
        assertEquals(
            listOf("com.netflix.ninja"),
            FavoritesLogic.parseSaved("com.netflix.ninja\n@@@")
        )
    }

    @Test
    fun parseSavedWhollyCorruptReturnsNullForDefaults() {
        assertEquals(null, FavoritesLogic.parseSaved("!!@@##"))
        assertEquals(emptyList<String>(), FavoritesLogic.parseSaved(""))
        assertEquals(emptyList<String>(), FavoritesLogic.parseSaved(null))
    }

    @Test
    fun moveToIsSafeOnBadIndices() {
        val list = listOf("a.b", "c.d", "e.f")
        assertEquals(listOf("c.d", "e.f", "a.b"),
            FavoritesLogic.moveTo(list, "a.b", 99))
        assertEquals(list, FavoritesLogic.moveTo(list, "x.y", 1))
        assertEquals(list, FavoritesLogic.moveTo(list, "a.b", -5))
        assertEquals(emptyList<String>(),
            FavoritesLogic.moveTo(emptyList(), "a.b", 0))
    }
}
