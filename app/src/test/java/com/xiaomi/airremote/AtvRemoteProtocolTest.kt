package com.xiaomi.airremote

import java.math.BigInteger
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AtvRemoteProtocolTest {

    @Test
    fun varintEncoding() {
        assertArrayEquals(byteArrayOf(0), AtvRemoteProtocol.varint(0))
        assertArrayEquals(byteArrayOf(0x7F), AtvRemoteProtocol.varint(127))
        assertArrayEquals(
            byteArrayOf(0x80.toByte(), 0x01),
            AtvRemoteProtocol.varint(128)
        )
        assertArrayEquals(
            byteArrayOf(0xAC.toByte(), 0x02),
            AtvRemoteProtocol.varint(300)
        )
    }

    @Test
    fun frameAndParseRoundTrip() {
        val message = AtvRemoteProtocol.remoteKeyInject(84)
        val framed = AtvRemoteProtocol.frame(message)
        assertEquals(message.size, framed[0].toInt())
        val fields = AtvRemoteProtocol.parseFields(message)
        val inject = AtvRemoteProtocol.firstBytes(fields, 10)!!
        val inner = AtvRemoteProtocol.parseFields(inject)
        assertEquals(84L, AtvRemoteProtocol.firstVarint(inner, 1))
        assertEquals(3L, AtvRemoteProtocol.firstVarint(inner, 2))
    }

    @Test
    fun pairingMessagesHaveOuterEnvelope() {
        val request = AtvRemoteProtocol.pairingRequest("Mi Remote")
        assertEquals(200L, AtvRemoteProtocol.pairingStatus(request))
        assertTrue(AtvRemoteProtocol.pairingHasField(request, 10))
        assertTrue(
            AtvRemoteProtocol.pairingHasField(
                AtvRemoteProtocol.pairingOptions(), 20
            )
        )
        assertTrue(
            AtvRemoteProtocol.pairingHasField(
                AtvRemoteProtocol.pairingConfiguration(), 30
            )
        )
        assertTrue(
            AtvRemoteProtocol.pairingHasField(
                AtvRemoteProtocol.pairingSecret(ByteArray(32)), 40
            )
        )
    }

    @Test
    fun pairingSecretMatchesSpecAndChecksum() {
        val clientMod = BigInteger("12345678901234567890")
        val clientExp = BigInteger.valueOf(65537)
        val serverMod = BigInteger("98765432109876543210")
        val serverExp = BigInteger.valueOf(65537)
        // Build a code whose first byte is the digest checksum.
        val tail = byteArrayOf(0xAB.toByte(), 0xCD.toByte())
        fun unsigned(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()
            return if (bytes.size > 1 && bytes[0] == 0.toByte()) {
                bytes.copyOfRange(1, bytes.size)
            } else {
                bytes
            }
        }
        val expected = MessageDigest.getInstance("SHA-256").apply {
            update(unsigned(clientMod))
            update(unsigned(clientExp))
            update(unsigned(serverMod))
            update(unsigned(serverExp))
            update(tail)
        }.digest()
        val code = "%02XABCD".format(expected[0])
        val secret = AtvRemoteProtocol.pairingSecretDigest(
            clientMod, clientExp, serverMod, serverExp, code
        )
        assertArrayEquals(expected, secret)
        // Wrong checksum / malformed codes are rejected.
        assertNull(
            AtvRemoteProtocol.pairingSecretDigest(
                clientMod, clientExp, serverMod, serverExp, "00ABCD"
            )
        )
        assertNull(
            AtvRemoteProtocol.pairingSecretDigest(
                clientMod, clientExp, serverMod, serverExp, "XYZ"
            )
        )
    }

    @Test
    fun remoteParsers() {
        val configure = AtvRemoteProtocol.bytesField(
            1, AtvRemoteProtocol.varintField(1, 619)
        )
        assertEquals(619, AtvRemoteProtocol.parseConfigureFeatures(configure))

        val ping = AtvRemoteProtocol.bytesField(
            8, AtvRemoteProtocol.varintField(1, 42)
        )
        assertEquals(42L, AtvRemoteProtocol.parsePingValue(ping))

        val begin = AtvRemoteProtocol.remoteVoiceBegin(7)
        assertEquals(7, AtvRemoteProtocol.parseVoiceSessionId(begin))
    }

    @Test
    fun voiceChunkerEmitsMinChunksAndPadsFlush() {
        val chunker = VoiceChunker()
        assertTrue(chunker.offer(ByteArray(1000), 1000).isEmpty())
        val chunks = chunker.offer(ByteArray(8000), 8000)
        assertEquals(1, chunks.size)
        assertEquals(AtvRemoteProtocol.VOICE_CHUNK_MIN, chunks[0].size)
        val tail = chunker.flush()!!
        assertEquals(AtvRemoteProtocol.VOICE_CHUNK_MIN, tail.size)
        assertNull(chunker.flush())
    }

    @Test
    fun friendlyPairingErrorHidesSslAddressAndNamesStage() {
        val message = AtvRemoteProtocol.friendlyPairingError(
            "طلب الإقران", "Read error ssl=0xb4000074fa0f3898"
        )
        assertTrue(message.contains("طلب الإقران"))
        assertTrue(!message.contains("ssl="))
        assertTrue(!message.contains("0xb400"))
    }

    @Test
    fun requestedFeaturesIncludeVoice() {
        assertTrue(
            AtvRemoteProtocol.REQUESTED_FEATURES and
                AtvRemoteProtocol.FEATURE_VOICE != 0
        )
    }
}
