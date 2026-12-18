package com.xiaomi.airremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureChannelTest {
    // Shared vectors: the companion copy of HmacAuth must produce
    // the exact same signatures (pinned in ProtocolSecurityTest).
    private val token = "a".repeat(48)
    private val nonce = "0123456789abcdef0123456789abcdef"

    @Test fun hmacMatchesRfc4231() {
        val key = ByteArray(20) { 0x0b }
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2" +
                "e32cff7",
            HmacAuth.hmacSha256Hex(key, "Hi There".toByteArray())
        )
    }

    @Test fun requestSignatureVector() {
        val bodyHash = HmacAuth.bodyHash("{\"cmd\":\"ping\"}".toByteArray())
        assertEquals(
            "ceeb6652b2654d2174e9c9d9a8c9768af980e18c84f729ba2f14ab" +
                "4bbf81da58",
            HmacAuth.requestSignature(token, nonce, "/command", bodyHash)
        )
        assertEquals(
            "5abb0f751f5b70f8356f9dd611a12c1e13cdd45185c3fde9124bd5" +
                "f6370e4531",
            HmacAuth.requestSignature(token, nonce, "/upload", "movie.mp4")
        )
    }

    @Test fun bleSignatureVector() {
        assertEquals(
            "11e5b37456e075e857e90bf842b1fc1efe36f769cd6368cfc9d229ab" +
                "9b0a7fd4",
            HmacAuth.bleSignature(
                token, "11111111-2222-3333-4444-555555555555",
                "launch", 1700000000000L
            )
        )
    }

    @Test fun buildCommandCarriesUniqueIdAndTimestamp() {
        val first = CompanionClient.buildCommand("ping")
        val second = CompanionClient.buildCommand("ping")
        val firstId = CompanionClient.idOf(first)
        assertTrue(!firstId.isNullOrBlank())
        assertNotEquals(firstId, CompanionClient.idOf(second))
        val ts = CompanionClient.tsOf(first)
        assertTrue(ts != null && ts > 0)
        assertTrue(HmacAuth.isTimestampFresh(ts, System.currentTimeMillis()))
        // seq/ACK behaviour is unchanged.
        assertTrue((CompanionClient.seqOf(first) ?: 0) > 0)
    }

    @Test fun signBleCommandInjectsSigNotToken() {
        val body = "{\"cmd\":\"launch\",\"seq\":1," +
            "\"id\":\"11111111-2222-3333-4444-555555555555\"," +
            "\"ts\":1700000000000,\"package\":\"com.example\"}"
        val signed = CompanionClient.signBleCommand(body, token)
        assertTrue(
            signed.contains(
                "\"sig\":\"11e5b37456e075e857e90bf842b1fc1efe36f769cd6368" +
                    "cfc9d229ab9b0a7fd4\""
            )
        )
        assertFalse(signed.contains(token))
        assertFalse(signed.contains("\"token\""))
    }

    @Test fun nonceIsRandomHex() {
        val a = HmacAuth.newNonce()
        assertEquals(32, a.length)
        assertTrue(a.all { it in "0123456789abcdef" })
        assertNotEquals(a, HmacAuth.newNonce())
    }
}
