package com.xiaomi.airremote.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleAudioCodecTest {
    /** Frame whose decoded PCM size identifies it (samples * 2). */
    private fun frame(
        encoder: BleAudioCodec.Encoder,
        seq: Int,
        samples: Int,
        streamStart: Boolean = false
    ): ByteArray {
        val pcm = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val value = 4000
            pcm[i * 2] = (value and 0xFF).toByte()
            pcm[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return encoder.encodeFrame(pcm, 0, samples, seq, streamStart)
    }

    @Test fun decodesToPcm16() {
        val encoder = BleAudioCodec.Encoder()
        val packet = frame(encoder, seq = 0, samples = 200,
            streamStart = true)
        val pcm = BleAudioCodec.decodeFrame(packet)!!
        assertEquals(400, pcm.size)
        // Constant input: decoded samples converge toward 4000.
        val last = (pcm[398].toInt() and 0xFF) or
            ((pcm[399].toInt() and 0xFF) shl 8)
        assertTrue("last sample $last", last in 3000..5000)
        assertNull(BleAudioCodec.decodeFrame(ByteArray(32)))
    }

    @Test fun inOrderFramesPlayImmediately() {
        val encoder = BleAudioCodec.Encoder()
        val buffer = MicReorderBuffer()
        assertEquals(
            1, buffer.offer(frame(encoder, 0, 100, true)).size
        )
        assertEquals(1, buffer.offer(frame(encoder, 1, 110)).size)
        assertEquals(0L, buffer.lostPackets)
        assertEquals(0L, buffer.latePackets)
    }

    @Test fun outOfOrderFramesAreReordered() {
        val encoder = BleAudioCodec.Encoder()
        val buffer = MicReorderBuffer()
        buffer.offer(frame(encoder, 0, 100, true))
        // seq 2 arrives before seq 1: held, nothing plays yet.
        assertTrue(buffer.offer(frame(encoder, 2, 120)).isEmpty())
        val ready = buffer.offer(frame(encoder, 1, 110))
        assertEquals(2, ready.size)
        assertEquals(220, ready[0].size) // seq 1 first
        assertEquals(240, ready[1].size) // then seq 2
        assertEquals(0L, buffer.lostPackets)
    }

    @Test fun lateAndDuplicateFramesDropped() {
        val encoder = BleAudioCodec.Encoder()
        val buffer = MicReorderBuffer()
        buffer.offer(frame(encoder, 0, 100, true))
        buffer.offer(frame(encoder, 1, 100))
        // Replay of an already-played frame.
        assertTrue(buffer.offer(frame(encoder, 1, 100)).isEmpty())
        assertEquals(1L, buffer.latePackets)
        assertEquals(0L, buffer.lostPackets)
    }

    @Test fun largeGapCountsLossAndJumpsForward() {
        val encoder = BleAudioCodec.Encoder()
        val buffer = MicReorderBuffer(maxHold = 4)
        buffer.offer(frame(encoder, 0, 100, true))
        // seq 1 never arrives; 2..5 are held within the window.
        for (seq in 2..5) {
            assertTrue(buffer.offer(frame(encoder, seq, 100)).isEmpty())
        }
        // seq 6 is beyond the hold window: seq 1 declared lost and
        // everything held plays instead of stalling.
        val ready = buffer.offer(frame(encoder, 6, 100))
        assertEquals(5, ready.size)
        assertEquals(1L, buffer.lostPackets)
    }

    @Test fun sequenceWrapsAtUint16() {
        val encoder = BleAudioCodec.Encoder()
        val buffer = MicReorderBuffer()
        buffer.offer(frame(encoder, 65534, 100, true))
        buffer.offer(frame(encoder, 65535, 100))
        assertTrue(buffer.offer(frame(encoder, 1, 120)).isEmpty())
        val ready = buffer.offer(frame(encoder, 0, 110))
        assertEquals(2, ready.size)
        assertEquals(220, ready[0].size)
        assertEquals(240, ready[1].size)
        assertEquals(0L, buffer.lostPackets)
    }

    @Test fun streamStartResetsExpectation() {
        val encoder = BleAudioCodec.Encoder()
        val buffer = MicReorderBuffer()
        buffer.offer(frame(encoder, 50, 100, true))
        buffer.offer(frame(encoder, 51, 100))
        // A new stream restarts sequencing wherever it likes.
        val ready = buffer.offer(frame(encoder, 7, 100, true))
        assertEquals(1, ready.size)
        assertEquals(0L, buffer.lostPackets)
        assertEquals(0L, buffer.latePackets)
    }
}
