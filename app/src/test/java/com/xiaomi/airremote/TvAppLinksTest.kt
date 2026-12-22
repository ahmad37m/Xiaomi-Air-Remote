package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvAppLinksTest {

    @Test
    fun knownAppsGetDirectLinks() {
        assertEquals(
            "https://www.netflix.com",
            TvAppLinks.linkFor("com.netflix.ninja")
        )
        assertEquals(
            "https://www.youtube.com",
            TvAppLinks.linkFor("com.google.android.youtube.tv")
        )
        assertEquals(
            "https://shahid.mbc.net",
            TvAppLinks.linkFor("net.mbc.shahidTV")
        )
        assertEquals(
            "https://www.stctv.com",
            TvAppLinks.linkFor("com.intigral.jawwytv")
        )
    }

    @Test
    fun unknownAppsUseMarketLaunch() {
        assertEquals(
            "market://launch?id=com.example.tvapp",
            TvAppLinks.linkFor("com.example.tvapp")
        )
    }

    @Test
    fun nonPackageValuesAreRejected() {
        assertNull(TvAppLinks.linkFor(""))
        assertNull(TvAppLinks.linkFor("https://evil.example"))
        assertNull(TvAppLinks.linkFor("a b.c"))
        assertNull(TvAppLinks.linkFor("single"))
    }

    @Test
    fun launchListMergesDefaultsAndFavoritesOnce() {
        val list = TvAppLinks.launchList(
            listOf("com.netflix.ninja", "com.example.tvapp", "bad")
        )
        assertEquals(
            listOf(
                "com.intigral.jawwytv",
                "com.netflix.ninja",
                "net.mbc.shahidTV",
                "com.google.android.youtube.tv",
                "com.example.tvapp"
            ),
            list.map { it.first }
        )
        assertTrue(list.all { it.second.isNotBlank() })
    }

    @Test
    fun appLinkMessageEncoding() {
        val message = AtvRemoteProtocol.remoteAppLinkLaunch(
            "market://launch?id=com.example.tvapp"
        )
        // Field 90, wire type 2 -> tag varint 0xD2 0x05.
        assertEquals(0xD2.toByte(), message[0])
        assertEquals(0x05.toByte(), message[1])
        val inner = AtvRemoteProtocol.firstBytes(
            AtvRemoteProtocol.parseFields(message), 90
        )!!
        val link = AtvRemoteProtocol.firstBytes(
            AtvRemoteProtocol.parseFields(inner), 1
        )!!
        assertEquals(
            "market://launch?id=com.example.tvapp",
            String(link, Charsets.UTF_8)
        )
    }
}
