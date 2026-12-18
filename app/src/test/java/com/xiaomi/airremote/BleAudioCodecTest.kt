package com.xiaomi.airremote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class BleAudioCodecTest {
    private fun pcm(samples: IntArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            out[i * 2] = (samples[i] and 0xFF).toByte()
            out[i * 2 + 1] = ((samples[i] shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun samples(pcm: ByteArray): IntArray =
        IntArray(pcm.size / 2) { i ->
            val v = (pcm[i * 2].toInt() and 0xFF) or
                ((pcm[i * 2 + 1].toInt() and 0xFF) shl 8)
            if (v >= 0x8000) v - 0x10000 else v
        }

    @Test fun silenceRoundTripsExactly() {
        val encoder = BleAudioCodec.Encoder()
        val packet = encoder.encodeFrame(
            pcm(IntArray(468)), 0, 468, seq = 7, streamStart = true
        )
        val decoded = BleAudioCodec.decodeFrame(packet)!!
        assertTrue(samples(decoded).all { it == 0 })
    }

    @Test fun packetIsQuarterSizePlusHeader() {
        val encoder = BleAudioCodec.Encoder()
        val packet = encoder.encodeFrame(
            pcm(IntArray(468) { it }), 0, 468, seq = 0,
            streamStart = false
        )
        assertEquals(BleAudioCodec.HEADER_SIZE + 234, packet.size)
        val header = BleAudioCodec.parseHeader(packet)!!
        assertEquals(0, header.seq)
        assertEquals(468, header.sampleCount)
        assertEquals(0, header.flags)
    }

    @Test fun headerCarriesSeqAndStreamStartFlag() {
        val encoder = BleAudioCodec.Encoder()
        val packet = encoder.encodeFrame(
            pcm(IntArray(100) { 500 }), 0, 100, seq = 65535,
            streamStart = true
        )
        val header = BleAudioCodec.parseHeader(packet)!!
        assertEquals(65535, header.seq)
        assertTrue(
            header.flags and BleAudioCodec.FLAG_STREAM_START != 0
        )
    }

    @Test fun sineRoundTripStaysClose() {
        val total = 468 * 8
        val input = IntArray(total) { i ->
            (12000 * sin(2 * PI * 440 * i / 16000.0)).toInt()
        }
        val bytes = pcm(input)
        val encoder = BleAudioCodec.Encoder()
        val output = mutableListOf<Int>()
        var offset = 0
        var seq = 0
        while (offset < total) {
            val count = minOf(468, total - offset)
            val packet = encoder.encodeFrame(
                bytes, offset * 2, count, seq++,
                streamStart = offset == 0
            )
            output += samples(BleAudioCodec.decodeFrame(packet)!!)
                .toList()
            offset += count
        }
        assertEquals(total, output.size)
        // Skip the first frame (step adaptation warm-up).
        var errorSquares = 0.0
        var signalSquares = 0.0
        for (i in 468 until total) {
            val error = (input[i] - output[i]).toDouble()
            errorSquares += error * error
            signalSquares += input[i].toDouble() * input[i]
        }
        val rmsError = sqrt(errorSquares / (total - 468))
        val rmsSignal = sqrt(signalSquares / (total - 468))
        assertTrue(
            "rms error $rmsError vs signal $rmsSignal",
            rmsError < rmsSignal * 0.12
        )
    }

    @Test fun frameDecodesIndependentlyAfterLoss() {
        val input = IntArray(936) { i ->
            (9000 * sin(2 * PI * 300 * i / 16000.0)).toInt()
        }
        val bytes = pcm(input)
        val encoder = BleAudioCodec.Encoder()
        encoder.encodeFrame(bytes, 0, 468, seq = 0, streamStart = true)
        val second = encoder.encodeFrame(
            bytes, 468 * 2, 468, seq = 1, streamStart = false
        )
        // Decoding frame 2 alone (frame 1 "lost") must give the
        // same samples as decoding it in sequence, because the
        // header snapshots predictor and step index.
        val alone = BleAudioCodec.decodeFrame(second)!!
        val again = BleAudioCodec.decodeFrame(second)!!
        assertArrayEquals(alone, again)
        val decoded = samples(alone)
        var maxError = 0
        for (i in decoded.indices) {
            val error = kotlin.math.abs(input[468 + i] - decoded[i])
            if (error > maxError) maxError = error
        }
        assertTrue("max error $maxError", maxError < 3000)
    }

    @Test fun malformedPacketsRejected() {
        assertFalse(BleAudioCodec.isAdpcmPacket(ByteArray(64)))
        assertNull(BleAudioCodec.decodeFrame(ByteArray(64)))
        val encoder = BleAudioCodec.Encoder()
        val packet = encoder.encodeFrame(
            pcm(IntArray(100) { 1000 }), 0, 100, seq = 0,
            streamStart = true
        )
        assertNull(
            BleAudioCodec.decodeFrame(packet.copyOf(packet.size - 5))
        )
    }
}
