package com.xiaomi.airremote

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Pure wire codec for the Android TV Remote protocol v2 (the protocol the
 * Google TV app uses): Polo pairing messages on port 6467 and remote
 * messages on port 6466, both varint-length-framed protobuf over mutual TLS.
 *
 * Field numbers follow the schemas published by the open-source
 * androidtvremote2 project (Apache License 2.0,
 * https://github.com/tronikos/androidtvremote2), which are based on the
 * AOSP google-tv-pairing-protocol polo.proto. No code from that project is
 * included; this codec is written from the message schemas.
 */
object AtvRemoteProtocol {

    const val PAIRING_PORT = 6467
    const val REMOTE_PORT = 6466

    // Remote feature flags (RemoteConfigure.code1).
    const val FEATURE_PING = 1
    const val FEATURE_KEY = 2
    const val FEATURE_IME = 4
    const val FEATURE_VOICE = 8
    const val FEATURE_POWER = 32
    const val FEATURE_VOLUME = 64
    const val FEATURE_APP_LINK = 512

    /** Features Mi Remote requests: voice is the point; IME is omitted. */
    const val REQUESTED_FEATURES =
        FEATURE_PING or FEATURE_KEY or FEATURE_VOICE or
            FEATURE_POWER or FEATURE_VOLUME or FEATURE_APP_LINK

    const val KEYCODE_SEARCH = 84
    const val DIRECTION_SHORT = 3

    // Voice payload limits observed in the protocol: chunks are split at
    // 20 KB and padded to at least 8 KB (some TVs reject smaller chunks).
    const val VOICE_CHUNK_MAX = 20 * 1024
    const val VOICE_CHUNK_MIN = 8 * 1024

    // ---- protobuf primitives ----

    fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var remaining = value
        while (true) {
            val byte = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining == 0L) {
                out.write(byte)
                break
            }
            out.write(byte or 0x80)
        }
        return out.toByteArray()
    }

    fun varintField(field: Int, value: Long): ByteArray =
        varint((field shl 3).toLong()) + varint(value)

    fun bytesField(field: Int, value: ByteArray): ByteArray =
        varint(((field shl 3) or 2).toLong()) + varint(value.size.toLong()) + value

    fun stringField(field: Int, value: String): ByteArray =
        bytesField(field, value.toByteArray(Charsets.UTF_8))

    /** Length-prefix framing used by both pairing and remote sessions. */
    fun frame(message: ByteArray): ByteArray =
        varint(message.size.toLong()) + message

    /**
     * Parses protobuf fields into field-number -> values, where varint
     * fields are [Long] and length-delimited fields are [ByteArray].
     * Unknown wire types stop parsing (the rest is ignored).
     */
    fun parseFields(message: ByteArray): Map<Int, List<Any>> {
        val fields = mutableMapOf<Int, MutableList<Any>>()
        var pos = 0
        fun readVarint(): Long? {
            var result = 0L
            var shift = 0
            while (pos < message.size && shift < 64) {
                val byte = message[pos++].toInt() and 0xFF
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
            }
            return null
        }
        while (pos < message.size) {
            val tag = readVarint() ?: break
            val field = (tag ushr 3).toInt()
            when ((tag and 0x7).toInt()) {
                0 -> {
                    val value = readVarint() ?: return fields
                    fields.getOrPut(field) { mutableListOf() }.add(value)
                }
                2 -> {
                    val length = readVarint()?.toInt() ?: return fields
                    if (length < 0 || pos + length > message.size) return fields
                    fields.getOrPut(field) { mutableListOf() }
                        .add(message.copyOfRange(pos, pos + length))
                    pos += length
                }
                1 -> pos += 8
                5 -> pos += 4
                else -> return fields
            }
        }
        return fields
    }

    fun firstVarint(fields: Map<Int, List<Any>>, field: Int): Long? =
        fields[field]?.firstOrNull() as? Long

    fun firstBytes(fields: Map<Int, List<Any>>, field: Int): ByteArray? =
        fields[field]?.firstOrNull() as? ByteArray

    // ---- Polo pairing messages (OuterMessage) ----

    private fun outerMessage(innerField: Int, inner: ByteArray): ByteArray =
        varintField(1, 2) + // protocol_version = 2
            varintField(2, 200) + // status = STATUS_OK
            bytesField(innerField, inner)

    fun pairingRequest(clientName: String): ByteArray = outerMessage(
        10,
        stringField(1, "atvremote") + stringField(2, clientName)
    )

    fun pairingOptions(): ByteArray {
        val encoding = varintField(1, 3) + varintField(2, 6) // hex, 6 symbols
        return outerMessage(
            20,
            bytesField(1, encoding) + varintField(3, 1) // input, ROLE_TYPE_INPUT
        )
    }

    fun pairingConfiguration(): ByteArray {
        val encoding = varintField(1, 3) + varintField(2, 6)
        return outerMessage(
            30,
            bytesField(1, encoding) + varintField(2, 1) // client_role = INPUT
        )
    }

    fun pairingSecret(secret: ByteArray): ByteArray =
        outerMessage(40, bytesField(1, secret))

    /** OuterMessage status (200 = OK), or null if absent. */
    fun pairingStatus(message: ByteArray): Long? =
        firstVarint(parseFields(message), 2)

    fun pairingHasField(message: ByteArray, field: Int): Boolean =
        parseFields(message).containsKey(field)

    /**
     * Pairing secret: SHA-256 over client modulus, client exponent, server
     * modulus, server exponent (big-endian, no sign byte) and the last two
     * bytes of the 6-hex-digit code shown on the TV. The first byte of the
     * digest must equal the code's first byte (checksum), otherwise the
     * code is wrong and null is returned.
     */
    fun pairingSecretDigest(
        clientModulus: BigInteger,
        clientExponent: BigInteger,
        serverModulus: BigInteger,
        serverExponent: BigInteger,
        code: String
    ): ByteArray? {
        val normalized = code.trim().uppercase()
        if (normalized.length != 6) return null
        val codeBytes = try {
            ByteArray(3) { i ->
                normalized.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            return null
        }
        fun unsignedBytes(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()
            return if (bytes.size > 1 && bytes[0] == 0.toByte()) {
                bytes.copyOfRange(1, bytes.size)
            } else {
                bytes
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(unsignedBytes(clientModulus))
            update(unsignedBytes(clientExponent))
            update(unsignedBytes(serverModulus))
            update(unsignedBytes(serverExponent))
            update(codeBytes.copyOfRange(1, 3))
        }.digest()
        if (digest[0] != codeBytes[0]) return null
        return digest
    }

    // ---- Remote messages (RemoteMessage) ----

    fun remoteConfigure(features: Int, packageName: String, appVersion: String): ByteArray {
        val deviceInfo = varintField(3, 1) + stringField(4, "1") +
            stringField(5, packageName) + stringField(6, appVersion)
        return bytesField(1, varintField(1, features.toLong()) + bytesField(2, deviceInfo))
    }

    fun remoteSetActive(features: Int): ByteArray =
        bytesField(2, varintField(1, features.toLong()))

    fun remotePong(val1: Long): ByteArray =
        bytesField(9, varintField(1, val1))

    fun remoteKeyInject(keyCode: Int, direction: Int = DIRECTION_SHORT): ByteArray =
        bytesField(
            10,
            varintField(1, keyCode.toLong()) + varintField(2, direction.toLong())
        )

    fun remoteVoiceBegin(sessionId: Int): ByteArray =
        bytesField(30, varintField(1, sessionId.toLong()))

    fun remoteVoicePayload(sessionId: Int, samples: ByteArray): ByteArray =
        bytesField(31, varintField(1, sessionId.toLong()) + bytesField(2, samples))

    fun remoteVoiceEnd(sessionId: Int): ByteArray =
        bytesField(32, varintField(1, sessionId.toLong()))

    /**
     * RemoteAppLinkLaunchRequest (field 90, app_link = 1): the TV
     * resolves the link to the installed app and opens it. This
     * is how app buttons on physical remotes launch apps, and it
     * needs no companion on the TV.
     */
    fun remoteAppLinkLaunch(appLink: String): ByteArray =
        bytesField(90, stringField(1, appLink))

    /** Features the TV supports, from a remote_configure message. */
    fun parseConfigureFeatures(message: ByteArray): Int? {
        val configure = firstBytes(parseFields(message), 1) ?: return null
        return firstVarint(parseFields(configure), 1)?.toInt()
    }

    /** Ping value to echo back, from a remote_ping_request message. */
    fun parsePingValue(message: ByteArray): Long? {
        val ping = firstBytes(parseFields(message), 8) ?: return null
        return firstVarint(parseFields(ping), 1)
    }

    /** Voice session id, from a remote_voice_begin message. */
    fun parseVoiceSessionId(message: ByteArray): Int? {
        val begin = firstBytes(parseFields(message), 30) ?: return null
        return firstVarint(parseFields(begin), 1)?.toInt()
    }

    fun hasRemoteField(message: ByteArray, field: Int): Boolean =
        parseFields(message).containsKey(field)

    /**
     * Turns a raw pairing failure into an Arabic message naming the
     * stage that failed (connect / handshake / pairing request / code),
     * without leaking technical values such as SSL object addresses.
     */
    fun friendlyPairingError(stage: String, rawMessage: String?): String {
        val detail = rawMessage.orEmpty()
            .replace(Regex("ssl=0x[0-9a-fA-F]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        val hint = when {
            detail.contains("Read error", ignoreCase = true) ||
                detail.contains("أغلقت الشاشة") ->
                "أغلقت الشاشة الاتصال قبل إظهار الرمز — تأكد أن عنوان IP " +
                    "هو عنوان الشاشة الصحيح، وأن الهاتف والشاشة على نفس " +
                    "Wi-Fi دون VPN، ثم أعد المحاولة"
            detail.contains("timed out", ignoreCase = true) ||
                detail.contains("timeout", ignoreCase = true) ->
                "انتهت مهلة الاتصال — تأكد أن الشاشة تعمل وعلى نفس " +
                    "شبكة Wi-Fi، ثم أعد المحاولة"
            detail.contains("refused", ignoreCase = true) ->
                "رفضت الشاشة الاتصال — قد يكون عنوان IP غير صحيح أو " +
                    "خدمة الريموت غير متاحة على هذه الشاشة"
            else -> detail.ifBlank { "خطأ غير معروف" }
        }
        return "فشل في مرحلة «$stage»: $hint"
    }
}

/**
 * Accumulates microphone PCM and emits protocol-sized voice chunks:
 * exactly [AtvRemoteProtocol.VOICE_CHUNK_MIN] bytes while streaming, and a
 * zero-padded final chunk on [flush]. Audio is never stored beyond this
 * in-memory buffer.
 */
class VoiceChunker {
    private var buffer = ByteArray(0)

    fun offer(data: ByteArray, length: Int): List<ByteArray> {
        if (length <= 0) return emptyList()
        buffer += data.copyOf(length)
        val chunks = mutableListOf<ByteArray>()
        while (buffer.size >= AtvRemoteProtocol.VOICE_CHUNK_MIN) {
            chunks.add(buffer.copyOf(AtvRemoteProtocol.VOICE_CHUNK_MIN))
            buffer = buffer.copyOfRange(AtvRemoteProtocol.VOICE_CHUNK_MIN, buffer.size)
        }
        return chunks
    }

    /** Final chunk, zero-padded to the minimum size; null if nothing buffered. */
    fun flush(): ByteArray? {
        if (buffer.isEmpty()) return null
        val chunk = buffer.copyOf(AtvRemoteProtocol.VOICE_CHUNK_MIN)
        buffer = ByteArray(0)
        return chunk
    }
}
