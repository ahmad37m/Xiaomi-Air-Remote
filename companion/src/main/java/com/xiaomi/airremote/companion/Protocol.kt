package com.xiaomi.airremote.companion

/**
 * Pure protocol helpers (unit-testable, no Android dependency).
 * All JSON reading/writing goes through [ProtocolJson], the strict
 * parser/serializer shared byte-identically with the phone module.
 */
object Protocol {
    const val PORT = 8765

    /**
     * Hard cap for one Wi-Fi file upload (2 GiB): generous for APKs
     * and videos, but a paired/buggy client can never fill the TV's
     * storage with a single unbounded Content-Length. Uploads above
     * this are rejected with 413 before anything is written.
     */
    const val MAX_UPLOAD_BYTES: Long = 2L * 1024 * 1024 * 1024

    data class Command(
        val cmd: String,
        val seq: Long? = null,
        val text: String? = null,
        val percent: Int? = null,
        val pkg: String? = null,
        /** Unique command id (UUID): dedupe key on both channels. */
        val id: String? = null,
        /** Sender wall-clock millis: freshness window check. */
        val ts: Long? = null,
        /** BLE only: HMAC signature, the token itself never travels. */
        val sig: String? = null,
    )

    fun parseCommand(body: String): Command? {
        val obj = ProtocolJson.parseObject(body) ?: return null
        val cmd = obj.string("cmd") ?: return null
        return Command(
            cmd = cmd,
            seq = obj.int("seq")?.toLong(),
            text = obj.string("text"),
            percent = obj.int("percent"),
            pkg = obj.string("package"),
            // buildCommand sends a UUID string; the BLE signer may
            // add a numeric fallback id, which signs as its digits.
            id = obj.string("id") ?: obj.long("id")?.toString(),
            ts = obj.long("ts"),
            sig = obj.string("sig"),
        )
    }

    fun longField(body: String, key: String): Long? =
        ProtocolJson.longField(body, key)

    /** Commands recorded in the audit log when they execute. */
    val SENSITIVE_COMMANDS = setOf(
        "launch", "type", "tap", "cursor_tap", "screenshot",
        "cast_media", "cast_stop", "upload_small", "unpair",
    )

    fun stringField(body: String, key: String): String? =
        ProtocolJson.stringField(body, key)

    fun intField(body: String, key: String): Int? =
        ProtocolJson.parseObject(body)?.int(key)

    fun escape(value: String): String = ProtocolJson.escape(value)

    /**
     * Inverse of [escape] for one escaped string body (without the
     * surrounding quotes), via the real parser. Input that is not a
     * valid escaped string body is returned unchanged instead of
     * being partially rewritten.
     */
    fun unescape(value: String): String =
        (ProtocolJson.parse("\"" + value + "\"") as? ProtocolJson.Str)
            ?.value ?: value

    fun okJson(extra: String = ""): String =
        if (extra.isEmpty()) "{\"ok\":true}" else "{\"ok\":true,$extra}"

    fun errorJson(message: String): String =
        "{\"ok\":false,\"error\":\"${escape(message)}\"}"

    fun volumeJson(index: Int, max: Int, muted: Boolean): String {
        val percent = if (max > 0) index * 100 / max else 0
        return "\"volume\":{\"index\":$index,\"max\":$max," +
            "\"percent\":$percent,\"muted\":$muted}"
    }

    /**
     * Echo the command sequence id as its ACK in a JSON payload:
     * "ack" becomes the first field, every other field keeps its
     * order and exact value. A payload that is not a JSON object
     * (never produced today) keeps the historical text prepend.
     */
    fun withAck(payload: String, seq: Long?): String {
        if (seq == null || !payload.startsWith("{")) return payload
        val obj = ProtocolJson.parseObject(payload)
            ?: return "{\"ack\":$seq," + payload.drop(1)
        val acked = ProtocolJson.Obj(
            listOf("ack" to ProtocolJson.num(seq)) +
                obj.without("ack").entries
        )
        return ProtocolJson.stringify(acked)
    }

    fun percentToIndex(percent: Int, max: Int): Int =
        (percent.coerceIn(0, 100) * max + 50) / 100

    /** Keep only a plain file name: no folders, no traversal, no controls. */
    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .filter { it.code >= 0x20 && it !in "<>:\"/\\|?*" }
            .trim().trim('.')
        return base.ifEmpty { "file" }.take(180)
    }
}

/**
 * Request authentication without sending the pairing token.
 *
 * The token itself is only ever returned once, by /pair inside TLS
 * during the pairing window. Every later request carries a random
 * nonce plus HMAC-SHA256 over (nonce, path, material) where material
 * is the hex SHA-256 of the body, or the file name for upload /
 * download. BLE commands carry HMAC over the complete canonical body.
 *
 * MUST stay byte-identical to the phone copy in
 * app/.../SecureChannel.kt; both test suites pin the same vectors.
 */
object HmacAuth {
    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    fun sha256Hex(bytes: ByteArray): String =
        hex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hmacSha256Hex(key: ByteArray, message: ByteArray): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        return hex(mac.doFinal(message))
    }

    /** Domain-separated key derived from the pairing token. */
    fun deriveKey(token: String): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest("mi-remote-hmac-v1:$token".toByteArray(Charsets.UTF_8))

    fun bodyHash(body: ByteArray): String = sha256Hex(body)

    /** Material for body-less requests (/status, /mic). */
    val EMPTY_BODY_HASH: String = sha256Hex(ByteArray(0))

    fun requestSignature(
        token: String, nonce: String, path: String, material: String
    ): String = hmacSha256Hex(
        deriveKey(token),
        "$nonce\n$path\n$material".toByteArray(Charsets.UTF_8)
    )

    /**
     * BLE construction, byte-identical to the phone's
     * BleCommandSigner: key = SHA-256(token), message =
     * "ble-v2\n" + the complete canonical JSON body exactly as
     * received minus the sig field, so every command field is
     * covered by the signature.
     */
    fun bleSignature(token: String, canonicalBody: String): String =
        hmacSha256Hex(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(token.toByteArray(Charsets.UTF_8)),
            ("ble-v2\n" + canonicalBody).toByteArray(Charsets.UTF_8)
        )

    /**
     * Body as signed: the received JSON object without its sig
     * field, re-serialized deterministically (field order and
     * number lexemes preserved, string escaping normalized to the
     * historical escape()). For every body the phone's signer
     * produces this is byte-identical to the text it signed, so
     * the HMAC construction is unchanged on the wire. A body that
     * does not parse as a JSON object is returned trimmed, exactly
     * as the historical regex strip left it; parseCommand has
     * already rejected such bodies before verification.
     */
    fun canonicalBleBody(body: String): String {
        val obj = ProtocolJson.parseObject(body) ?: return body.trim()
        return ProtocolJson.stringify(obj.without("sig"))
    }

    /** Mic packet tag key, bound to one authenticated session. */
    fun micTag(
        token: String, sessionId: String, packet: ByteArray
    ): ByteArray {
        val key = java.security.MessageDigest.getInstance("SHA-256")
            .digest(
                "mi-remote-mic-v1:$token:$sessionId"
                    .toByteArray(Charsets.UTF_8)
            )
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(packet).copyOf(8)
    }

    /** Constant-time comparison of a presented hex signature. */
    fun verify(expectedHex: String, presented: String?): Boolean {
        if (presented.isNullOrBlank()) return false
        return java.security.MessageDigest.isEqual(
            expectedHex.toByteArray(Charsets.UTF_8),
            presented.trim().lowercase().toByteArray(Charsets.UTF_8)
        )
    }

    /** 128-bit random nonce, hex. Fresh for every request attempt. */
    fun newNonce(): String =
        hex(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) })

    /** Command timestamp must be within +/-5 minutes of our clock. */
    fun isTimestampFresh(
        ts: Long?, nowMs: Long, windowMs: Long = 300_000L
    ): Boolean = ts != null && kotlin.math.abs(nowMs - ts) <= windowMs
}

/**
 * Seen-nonce memory: a nonce is accepted exactly once within its TTL,
 * so a captured signed request cannot be replayed. Record only after
 * the signature verified, so attackers cannot burn a victim's nonce.
 */
class ReplayGuard(
    private val ttlMs: Long = 600_000L,
    private val maxEntries: Int = 4096,
) {
    private val seen = LinkedHashMap<String, Long>()

    @Synchronized
    fun checkAndRecord(nonce: String, nowMs: Long): Boolean {
        val iterator = seen.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value <= nowMs) iterator.remove()
        }
        if (seen.containsKey(nonce)) return false
        while (seen.size >= maxEntries) {
            val eldest = seen.entries.iterator()
            if (!eldest.hasNext()) break
            eldest.next(); eldest.remove()
        }
        seen[nonce] = nowMs + ttlMs
        return true
    }
}

/**
 * Command-id dedupe shared by Wi-Fi and BLE: re-sending the same id
 * (retry after a lost ACK, or the same command on the other channel)
 * returns the first result without executing twice. A duplicate that
 * arrives while the first is still running waits for its result.
 * Oversized results (screenshots) are not cached.
 */
class CommandDedupe(
    private val ttlMs: Long = 600_000L,
    private val maxEntries: Int = 256,
    private val maxPayloadChars: Int = 1_000_000,
) {
    private class Entry(val expiresAt: Long) {
        var result: Pair<Int, String>? = null
    }

    private val entries = LinkedHashMap<String, Entry>()

    fun execute(
        id: String, nowMs: Long, block: () -> Pair<Int, String>
    ): Pair<Int, String> {
        val entry: Entry
        synchronized(entries) {
            purgeLocked(nowMs)
            val existing = entries[id]
            if (existing != null) {
                var waitedMs = 0L
                while (existing.result == null && waitedMs < 10_000L) {
                    (entries as Object).wait(500L)
                    waitedMs += 500L
                }
                existing.result?.let { return it }
                // First attempt never finished: take over below.
            }
            entry = Entry(nowMs + ttlMs)
            entries[id] = entry
            trimLocked()
        }
        val result = try {
            block()
        } catch (error: Exception) {
            synchronized(entries) {
                if (entries[id] === entry) entries.remove(id)
                (entries as Object).notifyAll()
            }
            throw error
        }
        synchronized(entries) {
            if (result.second.length <= maxPayloadChars) {
                entry.result = result
            } else if (entries[id] === entry) {
                entries.remove(id)
            }
            (entries as Object).notifyAll()
        }
        return result
    }

    private fun purgeLocked(nowMs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val e = iterator.next()
            if (e.value.result != null && e.value.expiresAt <= nowMs) {
                iterator.remove()
            }
        }
    }

    private fun trimLocked() {
        while (entries.size > maxEntries) {
            val eldestDone = entries.entries
                .firstOrNull { it.value.result != null } ?: return
            entries.remove(eldestDone.key)
        }
    }
}

/** Sliding-window request rate limit, keyed by source address. */
class RateLimiter(
    private val windowMs: Long,
    private val maxRequests: Int,
    private val maxKeys: Int = 1024,
) {
    private val hits = HashMap<String, java.util.ArrayDeque<Long>>()

    @Synchronized
    fun allow(key: String, nowMs: Long): Boolean {
        if (hits.size > maxKeys) {
            hits.entries.removeAll { (_, queue) ->
                while (queue.isNotEmpty() &&
                    queue.first() <= nowMs - windowMs
                ) queue.removeFirst()
                queue.isEmpty()
            }
        }
        val queue = hits.getOrPut(key) { java.util.ArrayDeque() }
        while (queue.isNotEmpty() && queue.first() <= nowMs - windowMs) {
            queue.removeFirst()
        }
        if (queue.size >= maxRequests) return false
        queue.addLast(nowMs)
        return true
    }
}

/**
 * Authenticated BLE sessions, keyed by the phone's Bluetooth device
 * address. The MIC characteristic carries raw audio with no room for
 * a signature, so mic packets are only accepted from an address that
 * recently executed a correctly HMAC-signed BLE command (see
 * CompanionService.executeBleCommand). Sessions expire after
 * [ttlMs] without a new signed command and are dropped on
 * disconnect, so an unpaired nearby device cannot play audio on the
 * TV speakers, and a spoofed address gains nothing once the real
 * phone disconnects.
 */
class BleAuthSessions(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = 16,
) {
    private val expiryByAddress = HashMap<String, Long>()

    /** Record/refresh authentication for [address] after a valid signature. */
    @Synchronized
    fun recordAuthenticated(address: String?, nowMs: Long) {
        if (address.isNullOrBlank()) return
        purgeLocked(nowMs)
        if (expiryByAddress.size >= maxEntries &&
            address !in expiryByAddress
        ) {
            // Evict the session expiring soonest; never grow unbounded.
            expiryByAddress.entries.minByOrNull { it.value }?.key
                ?.let { expiryByAddress.remove(it) }
        }
        expiryByAddress[address] = nowMs + ttlMs
    }

    /** True only while [address] holds an unexpired authenticated session. */
    @Synchronized
    fun isAuthenticated(address: String?, nowMs: Long): Boolean {
        if (address.isNullOrBlank()) return false
        val expiry = expiryByAddress[address] ?: return false
        if (nowMs >= expiry) {
            expiryByAddress.remove(address)
            return false
        }
        return true
    }

    /** Drop one device's session (BLE disconnect). */
    @Synchronized
    fun clear(address: String?) {
        if (!address.isNullOrBlank()) expiryByAddress.remove(address)
    }

    @Synchronized
    fun clearAll() = expiryByAddress.clear()

    private fun purgeLocked(nowMs: Long) {
        expiryByAddress.entries.removeAll { it.value <= nowMs }
    }

    companion object {
        /**
         * 5 minutes from the last signed BLE command. The phone must
         * send a signed command (e.g. ping) right before starting the
         * mic and at least once per TTL during a long mic stream;
         * mic packets themselves never refresh the session.
         */
        const val DEFAULT_TTL_MS: Long = 5 * 60_000L
    }
}

/**
 * Short on-screen pairing confirmation code. Opening the companion
 * shows a fresh 6-digit code on the TV; /pair only hands out the
 * token to a caller that presents that code, so the first device on
 * the LAN to reach /pair during the window no longer wins. Wrong
 * codes are attempt-limited (see CompanionPrefs): after
 * [MAX_ATTEMPTS] the window closes and the code is destroyed, and
 * only reopening the companion on the TV mints a new one.
 */
object PairingCode {
    const val LENGTH = 6
    const val MAX_ATTEMPTS = 5

    /** [nextInt] must be a CSPRNG bounded-int source (SecureRandom). */
    fun generate(nextInt: (Int) -> Int): String =
        nextInt(1_000_000).coerceIn(0, 999_999)
            .toString().padStart(LENGTH, '0')

    /** Accept the code as typed: spaces/dashes and Arabic digits ok. */
    fun normalize(presented: String?): String =
        presented.orEmpty()
            .map { c ->
                when (c) {
                    in '٠'..'٩' -> '0' + (c - '٠')
                    in '۰'..'۹' -> '0' + (c - '۰')
                    else -> c
                }
            }
            .filter { it.isDigit() }
            .joinToString("")

    fun isWellFormed(presented: String?): Boolean =
        normalize(presented).length == LENGTH

    /** Constant-time comparison of the normalized presented code. */
    fun matches(expected: String?, presented: String?): Boolean {
        if (expected.isNullOrBlank()) return false
        return java.security.MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            normalize(presented).toByteArray(Charsets.UTF_8)
        )
    }
}

/**
 * Resumable-transfer and persistent-mirror logic, mirrored from
 * the phone's TransferLogic (the modules share no code; both test
 * suites pin the same rules). The receiver keeps a private partial
 * keyed by (name, total, SHA-256), appends only a coherent
 * remainder chunk, and publishes only after size + SHA-256 match,
 * so interruption never corrupts an existing file.
 */
object TransferResume {
    const val MAX_FRAME_BYTES: Int = 8 * 1024 * 1024
    const val PARTIAL_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

    fun isSha256Hex(value: String?): Boolean =
        value != null && value.length == 64 &&
            value.all { it in '0'..'9' || it in 'a'..'f' }

    fun resumeOffset(partialBytes: Long, totalBytes: Long): Long = when {
        totalBytes <= 0 || totalBytes > Protocol.MAX_UPLOAD_BYTES -> 0L
        partialBytes < 0 || partialBytes > totalBytes -> 0L
        else -> partialBytes
    }

    fun isCoherentChunk(offset: Long, totalBytes: Long, chunkBytes: Long): Boolean =
        totalBytes in 1..Protocol.MAX_UPLOAD_BYTES &&
            offset in 0..totalBytes &&
            chunkBytes == totalBytes - offset

    fun isComplete(
        assembledBytes: Long, totalBytes: Long,
        assembledSha256: String?, expectedSha256: String?
    ): Boolean =
        totalBytes > 0 && assembledBytes == totalBytes &&
            isSha256Hex(expectedSha256) &&
            assembledSha256 == expectedSha256

    fun isStalePartial(lastModifiedMs: Long, nowMs: Long): Boolean =
        lastModifiedMs <= 0 || nowMs - lastModifiedMs > PARTIAL_TTL_MS

    fun partialKey(name: String, totalBytes: Long, sha256: String): String =
        HmacAuth.sha256Hex(
            "$name\n$totalBytes\n$sha256".toByteArray(Charsets.UTF_8)
        )

    /** Streaming SHA-256 of a stored file; caller owns [input]. */
    fun sha256Hex(input: java.io.InputStream): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n > 0) digest.update(buffer, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun skipFully(input: java.io.InputStream, bytes: Long): Boolean {
        var left = bytes
        val buffer = ByteArray(64 * 1024)
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                val n = input.read(
                    buffer, 0, minOf(buffer.size.toLong(), left).toInt()
                )
                if (n < 0) return false
                left -= n
            }
        }
        return true
    }

    // Persistent mirror framing: 4-byte big-endian length + JPEG.
    fun frameHeader(length: Int): ByteArray {
        require(length in 1..MAX_FRAME_BYTES) { "frame length out of range" }
        return byteArrayOf(
            (length ushr 24).toByte(), (length ushr 16).toByte(),
            (length ushr 8).toByte(), length.toByte()
        )
    }

    fun frameLength(header: ByteArray): Int? {
        if (header.size < 4) return null
        val length = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        return if (length in 1..MAX_FRAME_BYTES) length else null
    }

    fun writeFrame(output: java.io.OutputStream, jpeg: ByteArray) {
        output.write(frameHeader(jpeg.size))
        output.write(jpeg)
        output.flush()
    }

    fun readFrame(input: java.io.InputStream): ByteArray? {
        val header = ByteArray(4)
        if (!readFully(input, header)) return null
        val length = frameLength(header) ?: return null
        val frame = ByteArray(length)
        return if (readFully(input, frame)) frame else null
    }

    fun readFully(input: java.io.InputStream, target: ByteArray): Boolean {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    // v2 signature material: binds resume parameters into the
    // existing HMAC request signature. Must match the phone.
    fun uploadMaterial(name: String, offset: Long, total: Long, sha256: String): String =
        "v2\n$name\n$offset\n$total\n$sha256"

    fun uploadStatusMaterial(name: String, total: Long, sha256: String): String =
        "v2\n$name\n$total\n$sha256"

    fun downloadMaterial(name: String, offset: Long): String =
        "v2\n$name\n$offset"
}

/** Reference counting for the companion's shared Wi-Fi lock. */
class LockRefCounter {
    private var count = 0

    @Synchronized
    fun acquire(): Boolean {
        count++
        return count == 1
    }

    @Synchronized
    fun release(): Boolean {
        if (count <= 0) return false
        count--
        return count == 0
    }

    @Synchronized
    fun active(): Int = count
}
