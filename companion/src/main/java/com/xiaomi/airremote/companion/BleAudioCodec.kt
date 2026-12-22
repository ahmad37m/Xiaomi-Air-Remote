package com.xiaomi.airremote.companion

/**
 * IMA-ADPCM (4:1) codec + sequenced packet framing for assistant
 * voice over BLE. PCM16 mono in, one nibble per sample out.
 *
 * Packet layout (little-endian), [HEADER_SIZE] bytes + nibbles:
 *   0..1  magic 0xAD 0x50 (lets the companion tell ADPCM packets
 *         apart from legacy raw-PCM writes)
 *   2..3  sequence number, uint16, wraps
 *   4..5  ADPCM predictor at frame start, int16
 *   6     ADPCM step index at frame start, 0..88
 *   7     flags; bit0 = first frame of a stream (reset reorder)
 *   8..9  sample count, uint16
 *   10..  nibbles packed low-first, ceil(samples/2) bytes
 *
 * Carrying predictor+index in every header makes each frame
 * independently decodable: a lost frame costs only its own samples,
 * never the rest of the stream.
 *
 * NOTE: duplicated in the companion module
 * (companion/.../BleAudioCodec.kt) because the modules share no
 * code. Keep the two copies byte-compatible.
 */
object BleAudioCodec {
    const val HEADER_SIZE = 10
    const val FLAG_STREAM_START = 0x01
    private val MAGIC0: Byte = 0xAD.toByte()
    private val MAGIC1: Byte = 0x50.toByte()

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    // Standard IMA-ADPCM step table, 89 entries (index 0..88).
    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
        34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371,
        408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166,
        1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
        3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845,
        8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500,
        20350, 22385, 24623, 27086, 29794, 32767
    )

    class Header(
        val seq: Int,
        val predictor: Int,
        val index: Int,
        val flags: Int,
        val sampleCount: Int
    )

    fun isAdpcmPacket(data: ByteArray): Boolean =
        data.size >= HEADER_SIZE && data[0] == MAGIC0 && data[1] == MAGIC1

    fun parseHeader(data: ByteArray): Header? {
        if (!isAdpcmPacket(data)) return null
        val sampleCount = u16(data, 8)
        // Reject truncated packets instead of decoding garbage.
        if (data.size < HEADER_SIZE + (sampleCount + 1) / 2) return null
        return Header(
            seq = u16(data, 2),
            predictor = s16(data, 4),
            index = (data[6].toInt() and 0xFF).coerceIn(0, 88),
            flags = data[7].toInt() and 0xFF,
            sampleCount = sampleCount
        )
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun s16(data: ByteArray, offset: Int): Int {
        val v = u16(data, offset)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    private fun putU16(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    /** One nibble -> new predictor value; also advances [state]. */
    private fun decodeNibble(state: State, nibble: Int): Int {
        val step = STEP_TABLE[state.index]
        var diff = step shr 3
        if (nibble and 4 != 0) diff += step
        if (nibble and 2 != 0) diff += step shr 1
        if (nibble and 1 != 0) diff += step shr 2
        state.predictor = (state.predictor +
            if (nibble and 8 != 0) -diff else diff)
            .coerceIn(-32768, 32767)
        state.index = (state.index + INDEX_TABLE[nibble])
            .coerceIn(0, 88)
        return state.predictor
    }

    private class State(var predictor: Int, var index: Int)

    /**
     * Stateful encoder: predictor/index carry across frames so the
     * stream stays continuous, while each packet header snapshots
     * the state for loss-tolerant decoding. Not thread-safe; the
     * caller serializes mic writes.
     */
    class Encoder {
        private val state = State(0, 0)

        fun reset() {
            state.predictor = 0
            state.index = 0
        }

        /**
         * Encode [sampleCount] PCM16-LE samples from [pcm] starting
         * at byte [offset] into one packet. Caller sizes the frame
         * so the packet fits a single BLE write (MTU - 3).
         */
        fun encodeFrame(
            pcm: ByteArray,
            offset: Int,
            sampleCount: Int,
            seq: Int,
            streamStart: Boolean
        ): ByteArray {
            require(sampleCount in 0..0xFFFF)
            val out = ByteArray(HEADER_SIZE + (sampleCount + 1) / 2)
            out[0] = MAGIC0
            out[1] = MAGIC1
            putU16(out, 2, seq and 0xFFFF)
            putU16(out, 4, state.predictor and 0xFFFF)
            out[6] = state.index.toByte()
            out[7] = (if (streamStart) FLAG_STREAM_START else 0).toByte()
            putU16(out, 8, sampleCount)
            for (i in 0 until sampleCount) {
                val at = offset + i * 2
                val sample = s16(pcm, at)
                val nibble = encodeSample(sample)
                val pos = HEADER_SIZE + i / 2
                out[pos] = if (i % 2 == 0) {
                    (out[pos].toInt() or nibble).toByte()
                } else {
                    (out[pos].toInt() or (nibble shl 4)).toByte()
                }
            }
            return out
        }

        private fun encodeSample(sample: Int): Int {
            val step = STEP_TABLE[state.index]
            var diff = sample - state.predictor
            var nibble = 0
            if (diff < 0) {
                nibble = 8
                diff = -diff
            }
            if (diff >= step) {
                nibble = nibble or 4
                diff -= step
            }
            if (diff >= step shr 1) {
                nibble = nibble or 2
                diff -= step shr 1
            }
            if (diff >= step shr 2) {
                nibble = nibble or 1
            }
            decodeNibble(state, nibble)
            return nibble
        }
    }

    /** Decode one packet to PCM16-LE bytes; null if malformed. */
    fun decodeFrame(packet: ByteArray): ByteArray? {
        val header = parseHeader(packet) ?: return null
        val state = State(header.predictor, header.index)
        val out = ByteArray(header.sampleCount * 2)
        for (i in 0 until header.sampleCount) {
            val packed = packet[HEADER_SIZE + i / 2].toInt()
            val nibble = if (i % 2 == 0) packed and 0x0F
                else (packed shr 4) and 0x0F
            putU16(out, i * 2, decodeNibble(state, nibble) and 0xFFFF)
        }
        return out
    }
}

/**
 * Reorder/loss handling for sequenced ADPCM mic packets from one
 * phone. BLE writes normally arrive in order, but queue drops and
 * retries can gap or reorder them; this buffer:
 *  - plays frames in sequence order, holding early frames briefly,
 *  - drops late/duplicate frames (already played past),
 *  - when the gap exceeds [maxHold] frames, declares the missing
 *    frames lost and jumps forward instead of stalling the stream,
 *  - counts lost and late frames so loss is visible, not silent.
 * Sequence numbers are uint16 and wrap; comparisons use signed
 * 16-bit distance. Thread-safe.
 */
class MicReorderBuffer(private val maxHold: Int = 4) {
    private var expected: Int? = null
    private val held = sortedMapOf<Int, ByteArray>()

    @Volatile var lostPackets: Long = 0
        private set
    @Volatile var latePackets: Long = 0
        private set

    fun reset() {
        synchronized(this) {
            expected = null
            held.clear()
        }
    }

    /** Signed distance a-b in uint16 sequence space, -32768..32767. */
    private fun distance(a: Int, b: Int): Int {
        var d = (a - b) and 0xFFFF
        if (d >= 0x8000) d -= 0x10000
        return d
    }

    /**
     * Offer one ADPCM packet; returns PCM16 chunks ready to play,
     * in order (possibly empty while waiting on a gap, possibly
     * several when a gap fills). Malformed packets return empty.
     */
    fun offer(packet: ByteArray): List<ByteArray> {
        val header = BleAudioCodec.parseHeader(packet) ?: return emptyList()
        synchronized(this) {
            if (header.flags and BleAudioCodec.FLAG_STREAM_START != 0 ||
                expected == null
            ) {
                expected = header.seq
                held.clear()
            }
            val next = expected ?: header.seq
            val ahead = distance(header.seq, next)
            if (ahead < 0) {
                latePackets++
                return emptyList()
            }
            if (ahead > 0) {
                if (held.containsKey(header.seq)) {
                    latePackets++
                    return emptyList()
                }
                held[header.seq] = packet
                if (ahead <= maxHold && held.size <= maxHold) {
                    return emptyList()
                }
                // Gap too large: the missing frames are lost. Jump
                // to the oldest held frame and drain from there.
                val oldest = held.keys.minByOrNull {
                    distance(it, next)
                } ?: return emptyList()
                lostPackets += distance(oldest, next).coerceAtLeast(0)
                expected = oldest
            } else {
                held[header.seq] = packet
            }
            val ready = mutableListOf<ByteArray>()
            var cursor = expected ?: return emptyList()
            while (true) {
                val frame = held.remove(cursor) ?: break
                BleAudioCodec.decodeFrame(frame)?.let { ready += it }
                cursor = (cursor + 1) and 0xFFFF
            }
            expected = cursor
            return ready
        }
    }
}
