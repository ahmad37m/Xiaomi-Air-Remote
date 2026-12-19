package com.xiaomi.airremote.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ProtocolSecurityTest {
    // Shared vectors: the phone copy of HmacAuth must produce the
    // exact same signatures (pinned in its SecureChannelTest too).
    private val token = "a".repeat(48)
    private val nonce = "0123456789abcdef0123456789abcdef"

    @Test fun hmacMatchesRfc4231() {
        val key = ByteArray(20) { 0x0b }
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2" +
                "e32cff7",
            HmacAuth.hmacSha256Hex(key, "Hi There".toByteArray())
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61" +
                "f20015ad",
            HmacAuth.sha256Hex("abc".toByteArray())
        )
    }

    @Test fun requestSignatureVector() {
        val bodyHash = HmacAuth.bodyHash("{\"cmd\":\"ping\"}".toByteArray())
        assertEquals(
            "fe8a68dfc0975e6278a2b7167ba90c6d24ff0523c8dce9be0fd53b2" +
                "f431a8120",
            bodyHash
        )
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

    @Test fun bleSignatureVectorAndVerify() {
        val body = "{\"cmd\":\"launch\",\"id\":\"11111111-2222-3333-4444-555555555555\",\"ts\":1700000000000,\"package\":\"net.mbc.shahidTV\"}"
        val sig = HmacAuth.bleSignature(token, body)
        assertEquals("427d2834951189bab400a3fad7f955ef180c85392a5b2f87f3772d3953734165", sig)
        assertTrue(HmacAuth.verify(sig, sig))
        assertTrue(HmacAuth.verify(sig, sig.uppercase()))
        assertFalse(HmacAuth.verify(sig, sig.dropLast(1) + "0"))
        assertFalse(HmacAuth.verify(sig, null))
        assertFalse(HmacAuth.verify(sig, ""))
        // Tampering with any field (here the package) must not verify.
        val tampered = body.replace("net.mbc.shahidTV", "com.evil.app")
        assertFalse(
            HmacAuth.verify(sig, HmacAuth.bleSignature(token, tampered))
        )
        // Canonical body strips only the sig field.
        assertEquals(
            body,
            HmacAuth.canonicalBleBody(
                body.dropLast(1) + ",\"sig\":\"$sig\"}"
            )
        )
    }

    @Test fun micTagBindsSessionAndPacket() {
        val packet = byteArrayOf(1, 2, 3, 4)
        val tag = HmacAuth.micTag(token, "session-1", packet)
        assertEquals(8, tag.size)
        assertTrue(tag.contentEquals(
            HmacAuth.micTag(token, "session-1", packet)
        ))
        assertFalse(tag.contentEquals(
            HmacAuth.micTag(token, "session-2", packet)
        ))
        assertFalse(tag.contentEquals(
            HmacAuth.micTag(token, "session-1", byteArrayOf(1, 2, 3, 5))
        ))
    }

    @Test fun nonceIsRandomHex() {
        val a = HmacAuth.newNonce()
        val b = HmacAuth.newNonce()
        assertEquals(32, a.length)
        assertTrue(a.all { it in "0123456789abcdef" })
        assertFalse(a == b)
    }

    @Test fun timestampWindow() {
        val now = 1700000000000L
        assertTrue(HmacAuth.isTimestampFresh(now, now))
        assertTrue(HmacAuth.isTimestampFresh(now - 300_000L, now))
        assertTrue(HmacAuth.isTimestampFresh(now + 300_000L, now))
        assertFalse(HmacAuth.isTimestampFresh(now - 300_001L, now))
        assertFalse(HmacAuth.isTimestampFresh(now + 300_001L, now))
        assertFalse(HmacAuth.isTimestampFresh(null, now))
    }

    @Test fun replayGuardAcceptsNonceOnce() {
        val guard = ReplayGuard(ttlMs = 60_000L)
        assertTrue(guard.checkAndRecord("n1", 1000L))
        assertFalse(guard.checkAndRecord("n1", 2000L))
        assertTrue(guard.checkAndRecord("n2", 2000L))
        // After the TTL the nonce may legitimately recur.
        assertTrue(guard.checkAndRecord("n1", 1000L + 60_001L))
    }

    @Test fun dedupeExecutesOncePerId() {
        val dedupe = CommandDedupe()
        val runs = AtomicInteger(0)
        val block = { runs.incrementAndGet(); 200 to "{\"ok\":true}" }
        assertEquals(200 to "{\"ok\":true}", dedupe.execute("id-1", 0L, block))
        assertEquals(200 to "{\"ok\":true}", dedupe.execute("id-1", 1L, block))
        assertEquals(1, runs.get())
        dedupe.execute("id-2", 2L, block)
        assertEquals(2, runs.get())
    }

    @Test fun dedupeDoesNotCacheOversizedResult() {
        val dedupe = CommandDedupe(maxPayloadChars = 4)
        val runs = AtomicInteger(0)
        val block = { runs.incrementAndGet(); 200 to "12345" }
        dedupe.execute("big", 0L, block)
        dedupe.execute("big", 1L, block)
        assertEquals(2, runs.get())
    }

    @Test fun rateLimiterWindow() {
        val limiter = RateLimiter(windowMs = 60_000L, maxRequests = 3)
        assertTrue(limiter.allow("10.0.0.2", 0L))
        assertTrue(limiter.allow("10.0.0.2", 1000L))
        assertTrue(limiter.allow("10.0.0.2", 2000L))
        assertFalse(limiter.allow("10.0.0.2", 3000L))
        // Other addresses have their own budget.
        assertTrue(limiter.allow("10.0.0.3", 3000L))
        // The window slides.
        assertTrue(limiter.allow("10.0.0.2", 60_001L))
    }

    @Test fun bleAuthSessionGatesMicByAddressAndExpiry() {
        val sessions = BleAuthSessions(ttlMs = 300_000L)
        // No signed command yet: mic packets must be dropped.
        assertFalse(sessions.isAuthenticated("AA:BB", 1_000L))
        sessions.recordAuthenticated("AA:BB", 1_000L)
        assertTrue(sessions.isAuthenticated("AA:BB", 2_000L))
        // A different (unpaired) device gains nothing.
        assertFalse(sessions.isAuthenticated("CC:DD", 2_000L))
        assertFalse(sessions.isAuthenticated(null, 2_000L))
        // Expires without a fresh signed command.
        assertFalse(sessions.isAuthenticated("AA:BB", 301_001L))
        // Refresh extends; disconnect clears immediately.
        sessions.recordAuthenticated("AA:BB", 400_000L)
        assertTrue(sessions.isAuthenticated("AA:BB", 699_999L))
        sessions.clear("AA:BB")
        assertFalse(sessions.isAuthenticated("AA:BB", 401_000L))
    }

    @Test fun pairingCodeGenerateNormalizeMatch() {
        assertEquals("000042", PairingCode.generate { 42 })
        assertEquals("123456", PairingCode.generate { 123456 })
        assertTrue(PairingCode.matches("123456", "123456"))
        assertTrue(PairingCode.matches("123456", "123 456"))
        assertTrue(PairingCode.matches("123456", "١٢٣٤٥٦"))
        assertFalse(PairingCode.matches("123456", "123457"))
        assertFalse(PairingCode.matches("123456", ""))
        assertFalse(PairingCode.matches("123456", null))
        assertFalse(PairingCode.matches(null, "123456"))
        assertTrue(PairingCode.isWellFormed("123-456"))
        assertFalse(PairingCode.isWellFormed("12345"))
        assertEquals(5, PairingCode.MAX_ATTEMPTS)
    }

    @Test fun uploadCapIsTwoGiB() {
        assertEquals(2L * 1024 * 1024 * 1024, Protocol.MAX_UPLOAD_BYTES)
    }

    @Test fun canonicalBleBodyDropsSigWhereverItSits() {
        val canonical = "{\"cmd\":\"launch\",\"seq\":1," +
            "\"id\":\"abc\",\"ts\":99," +
            "\"package\":\"net.mbc.shahidTV\"}"
        val sig = HmacAuth.bleSignature(token, canonical)
        // Sig last (what the phone signer emits), first, and middle
        // all re-derive the same canonical body and verify.
        val variants = listOf(
            canonical.dropLast(1) + ",\"sig\":\"$sig\"}",
            "{\"sig\":\"$sig\"," + canonical.drop(1),
            "{\"cmd\":\"launch\",\"sig\":\"$sig\",\"seq\":1," +
                "\"id\":\"abc\",\"ts\":99," +
                "\"package\":\"net.mbc.shahidTV\"}",
        )
        for (body in variants) {
            assertEquals(canonical, HmacAuth.canonicalBleBody(body))
            assertTrue(HmacAuth.verify(
                HmacAuth.bleSignature(
                    token, HmacAuth.canonicalBleBody(body)
                ),
                Protocol.parseCommand(body)?.sig
            ))
        }
    }

    @Test fun tamperingWithAnySignedFieldFailsVerification() {
        val canonical = "{\"cmd\":\"type\",\"seq\":1,\"id\":\"abc\"," +
            "\"ts\":1700000000000,\"text\":\"شاهد\",\"percent\":48}"
        val sig = HmacAuth.bleSignature(token, canonical)
        val signed = canonical.dropLast(1) + ",\"sig\":\"$sig\"}"
        fun verifies(body: String): Boolean = HmacAuth.verify(
            HmacAuth.bleSignature(
                token, HmacAuth.canonicalBleBody(body)
            ),
            Protocol.parseCommand(body)?.sig
        )
        assertTrue(verifies(signed))
        val tampered = listOf(
            signed.replace("\"type\"", "\"unpair\""),
            signed.replace("\"seq\":1", "\"seq\":2"),
            signed.replace("\"abc\"", "\"evil\""),
            signed.replace("1700000000000", "1700000000001"),
            signed.replace("شاهد", "شرير"),
            signed.replace("\"percent\":48", "\"percent\":100"),
            // Field added after signing, and field removed.
            signed.dropLast(1) + ",\"package\":\"com.evil\"}",
            signed.replace(",\"percent\":48", ""),
            // Duplicate cmd smuggled in after signing: the whole
            // body is rejected before verification even runs.
            signed.dropLast(1) + ",\"cmd\":\"unpair\"}",
        )
        for (body in tampered) {
            assertFalse(body, verifies(body))
        }
    }

    @Test fun parseCommandReadsIdTsSig() {
        val command = Protocol.parseCommand(
            "{\"cmd\":\"launch\",\"seq\":7,\"id\":\"abc-123\"," +
                "\"ts\":1700000000000,\"sig\":\"deadbeef\"," +
                "\"package\":\"com.example\"}"
        )
        assertEquals("abc-123", command?.id)
        assertEquals(1700000000000L, command?.ts)
        assertEquals("deadbeef", command?.sig)
        assertEquals("com.example", command?.pkg)
    }
}
