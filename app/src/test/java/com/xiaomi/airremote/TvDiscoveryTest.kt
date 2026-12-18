package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvDiscoveryTest {
    @Test
    fun subnetCandidatesCoverWholeSlash24ExceptSelf() {
        val candidates = TvDiscovery.subnetCandidates("192.168.1.50")
        assertEquals(253, candidates.size)
        assertFalse(candidates.contains("192.168.1.50"))
        assertTrue(candidates.contains("192.168.1.1"))
        assertTrue(candidates.contains("192.168.1.254"))
        assertEquals("192.168.1.49", candidates.first())
    }

    @Test
    fun subnetCandidatesRejectInvalidAddress() {
        assertTrue(TvDiscovery.subnetCandidates("not-an-ip").isEmpty())
        assertTrue(TvDiscovery.subnetCandidates("").isEmpty())
    }

    @Test
    fun discoveryCoversPairingRemoteCastAndCompanionServices() {
        assertTrue(TvDiscovery.SERVICE_TYPES.contains("_adb-tls-pairing._tcp"))
        assertTrue(TvDiscovery.SERVICE_TYPES.contains("_androidtvremote2._tcp"))
        assertTrue(TvDiscovery.SERVICE_TYPES.contains("_googlecast._tcp"))
        assertTrue(TvDiscovery.SERVICE_TYPES.contains("_mi-remote._tcp"))
    }
}
