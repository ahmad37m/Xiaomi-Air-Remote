package com.xiaomi.airremote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class TransferLogicTest {
    private val sha = "a".repeat(64)

    @Test fun resumeOffsetOnlyForTruePrefix() {
        assertEquals(0L, TransferLogic.resumeOffset(0, 100))
        assertEquals(40L, TransferLogic.resumeOffset(40, 100))
        assertEquals(100L, TransferLogic.resumeOffset(100, 100))
        // Partial longer than the file: different file, restart.
        assertEquals(0L, TransferLogic.resumeOffset(101, 100))
        assertEquals(0L, TransferLogic.resumeOffset(-1, 100))
        assertEquals(0L, TransferLogic.resumeOffset(10, 0))
        assertEquals(
            0L,
            TransferLogic.resumeOffset(
                10, TransferLogic.MAX_FILE_BYTES + 1
            )
        )
    }

    @Test fun coherentChunkIsExactRemainder() {
        assertTrue(TransferLogic.isCoherentChunk(0, 100, 100))
        assertTrue(TransferLogic.isCoherentChunk(40, 100, 60))
        assertTrue(TransferLogic.isCoherentChunk(100, 100, 0))
        assertFalse(TransferLogic.isCoherentChunk(40, 100, 59))
        assertFalse(TransferLogic.isCoherentChunk(40, 100, 61))
        assertFalse(TransferLogic.isCoherentChunk(101, 100, 0))
        assertFalse(TransferLogic.isCoherentChunk(0, 0, 0))
        assertEquals(60L, TransferLogic.remainingBytes(40, 100))
        assertEquals(-1L, TransferLogic.remainingBytes(101, 100))
    }

    @Test fun completeRequiresSizeAndHash() {
        val data = "hello".toByteArray()
        val hash = TransferLogic.sha256Hex(data)
        assertTrue(
            TransferLogic.isComplete(5, 5, hash, hash)
        )
        assertFalse(TransferLogic.isComplete(4, 5, hash, hash))
        assertFalse(
            TransferLogic.isComplete(5, 5, sha, hash)
        )
        assertFalse(TransferLogic.isComplete(5, 5, hash, null))
        assertFalse(TransferLogic.isComplete(5, 5, hash, "xyz"))
        assertTrue(TransferLogic.isSha256Hex(hash))
        assertFalse(TransferLogic.isSha256Hex(hash.uppercase()))
    }

    @Test fun partialKeyBindsNameSizeAndHash() {
        val a = TransferLogic.partialKey("f.mp4", 100, sha)
        assertEquals(a, TransferLogic.partialKey("f.mp4", 100, sha))
        assertFalse(a == TransferLogic.partialKey("g.mp4", 100, sha))
        assertFalse(a == TransferLogic.partialKey("f.mp4", 101, sha))
        assertFalse(
            a == TransferLogic.partialKey("f.mp4", 100, "b".repeat(64))
        )
    }

    @Test fun stalePartialExpires() {
        val now = 100L * 24 * 60 * 60 * 1000
        assertFalse(TransferLogic.isStalePartial(now - 1000, now))
        assertTrue(
            TransferLogic.isStalePartial(
                now - TransferLogic.PARTIAL_TTL_MS - 1, now
            )
        )
        assertTrue(TransferLogic.isStalePartial(0, now))
    }

    @Test fun skipFullySkipsPrefixOrFails() {
        val input = ByteArrayInputStream("0123456789".toByteArray())
        assertTrue(TransferLogic.skipFully(input, 4))
        assertEquals("456789", input.readBytes().toString(Charsets.UTF_8))
        assertFalse(
            TransferLogic.skipFully(
                ByteArrayInputStream("ab".toByteArray()), 5
            )
        )
        assertTrue(
            TransferLogic.skipFully(ByteArrayInputStream(ByteArray(0)), 0)
        )
    }

    @Test fun frameRoundTripAndGuards() {
        val out = ByteArrayOutputStream()
        TransferLogic.writeFrame(out, byteArrayOf(1, 2, 3))
        TransferLogic.writeFrame(out, byteArrayOf(9))
        val input = ByteArrayInputStream(out.toByteArray())
        assertArrayEquals(
            byteArrayOf(1, 2, 3), TransferLogic.readFrame(input)
        )
        assertArrayEquals(byteArrayOf(9), TransferLogic.readFrame(input))
        assertNull(TransferLogic.readFrame(input))
        // Truncated frame and implausible length are rejected.
        assertNull(
            TransferLogic.readFrame(
                ByteArrayInputStream(byteArrayOf(0, 0, 0, 5, 1))
            )
        )
        assertNull(
            TransferLogic.frameLength(byteArrayOf(0x7F, 0, 0, 0))
        )
        assertNull(TransferLogic.frameLength(byteArrayOf(0, 0, 0, 0)))
        assertEquals(
            3, TransferLogic.frameLength(TransferLogic.frameHeader(3))
        )
    }

    @Test fun signedMaterialBindsResumeParameters() {
        assertEquals(
            "v2\nf.mp4\n40\n100\n$sha",
            TransferLogic.uploadMaterial("f.mp4", 40, 100, sha)
        )
        assertEquals(
            "v2\nf.mp4\n100\n$sha",
            TransferLogic.uploadStatusMaterial("f.mp4", 100, sha)
        )
        assertEquals(
            "v2\nf.mp4\n40",
            TransferLogic.downloadMaterial("f.mp4", 40)
        )
    }

    @Test fun lockRefCounterHoldsUntilLastRelease() {
        val counter = LockRefCounter()
        assertTrue(counter.acquire())
        assertFalse(counter.acquire())
        assertEquals(2, counter.active())
        assertFalse(counter.release())
        assertTrue(counter.release())
        assertEquals(0, counter.active())
        // Extra release never drives it negative.
        assertFalse(counter.release())
        assertTrue(counter.acquire())
        assertTrue(counter.release())
    }
}
