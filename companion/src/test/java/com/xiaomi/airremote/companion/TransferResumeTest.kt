package com.xiaomi.airremote.companion

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Pins the same resume/framing rules as the phone's tests. */
class TransferResumeTest {
    private val sha = "a".repeat(64)

    @Test fun resumeOffsetOnlyForTruePrefix() {
        assertEquals(40L, TransferResume.resumeOffset(40, 100))
        assertEquals(100L, TransferResume.resumeOffset(100, 100))
        assertEquals(0L, TransferResume.resumeOffset(101, 100))
        assertEquals(0L, TransferResume.resumeOffset(10, 0))
        assertEquals(
            0L,
            TransferResume.resumeOffset(
                10, Protocol.MAX_UPLOAD_BYTES + 1
            )
        )
    }

    @Test fun coherentChunkIsExactRemainder() {
        assertTrue(TransferResume.isCoherentChunk(40, 100, 60))
        assertTrue(TransferResume.isCoherentChunk(100, 100, 0))
        assertFalse(TransferResume.isCoherentChunk(40, 100, 61))
        assertFalse(TransferResume.isCoherentChunk(0, 0, 0))
    }

    @Test fun completeRequiresSizeAndHash() {
        val hash = HmacAuth.sha256Hex("hello".toByteArray())
        assertTrue(TransferResume.isComplete(5, 5, hash, hash))
        assertFalse(TransferResume.isComplete(5, 5, sha, hash))
        assertFalse(TransferResume.isComplete(4, 5, hash, hash))
        assertFalse(TransferResume.isComplete(5, 5, hash, null))
    }

    @Test fun partialKeyBindsNameSizeAndHash() {
        val a = TransferResume.partialKey("f.mp4", 100, sha)
        assertEquals(a, TransferResume.partialKey("f.mp4", 100, sha))
        assertFalse(a == TransferResume.partialKey("f.mp4", 101, sha))
        assertFalse(
            a == TransferResume.partialKey("f.mp4", 100, "b".repeat(64))
        )
    }

    @Test fun frameRoundTripAndGuards() {
        val out = ByteArrayOutputStream()
        TransferResume.writeFrame(out, byteArrayOf(1, 2, 3))
        val input = ByteArrayInputStream(out.toByteArray())
        assertArrayEquals(
            byteArrayOf(1, 2, 3), TransferResume.readFrame(input)
        )
        assertNull(TransferResume.readFrame(input))
        assertNull(
            TransferResume.readFrame(
                ByteArrayInputStream(byteArrayOf(0, 0, 0, 5, 1))
            )
        )
        assertNull(
            TransferResume.frameLength(byteArrayOf(0x7F, 0, 0, 0))
        )
    }

    @Test fun skipAndStaleAndMaterial() {
        val input = ByteArrayInputStream("0123456789".toByteArray())
        assertTrue(TransferResume.skipFully(input, 4))
        assertEquals(
            "456789", input.readBytes().toString(Charsets.UTF_8)
        )
        assertFalse(
            TransferResume.skipFully(
                ByteArrayInputStream("ab".toByteArray()), 5
            )
        )
        val now = 100L * 24 * 60 * 60 * 1000
        assertTrue(
            TransferResume.isStalePartial(
                now - TransferResume.PARTIAL_TTL_MS - 1, now
            )
        )
        // Must stay byte-identical to the phone's material.
        assertEquals(
            "v2\nf.mp4\n40\n100\n$sha",
            TransferResume.uploadMaterial("f.mp4", 40, 100, sha)
        )
        assertEquals(
            "v2\nf.mp4\n40",
            TransferResume.downloadMaterial("f.mp4", 40)
        )
    }

    @Test fun lockRefCounterHoldsUntilLastRelease() {
        val counter = LockRefCounter()
        assertTrue(counter.acquire())
        assertFalse(counter.acquire())
        assertFalse(counter.release())
        assertTrue(counter.release())
        assertFalse(counter.release())
    }
}
