package com.xiaomi.airremote.companion

/** Pure protocol helpers (unit-testable, no Android/JSON dependency). */
object Protocol {
    const val PORT = 8765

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
        val cmd = stringField(body, "cmd") ?: return null
        return Command(
            cmd = cmd,
            seq = intField(body, "seq")?.toLong(),
            text = stringField(body, "text"),
            percent = intField(body, "percent"),
            pkg = stringField(body, "package"),
            // buildCommand sends a UUID string; the BLE signer may
            // add a numeric fallback id, which signs as its digits.
            id = stringField(body, "id") ?: longField(body, "id")?.toString(),
            ts = longField(body, "ts"),
            sig = stringField(body, "sig"),
        )
    }

    fun longField(body: String, key: String): Long? =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)")
            .find(body)?.groupValues?.get(1)?.toLongOrNull()

    /** Commands recorded in the audit log when they execute. */
    val SENSITIVE_COMMANDS = setOf(
        "launch", "type", "tap", "cursor_tap", "screenshot",
        "cast_media", "cast_stop", "upload_small", "unpair",
    )

    fun stringField(body: String, key: String): String? {
        val match = Regex(
            "\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\""
        ).find(body) ?: return null
        return unescape(match.groupValues[1])
    }

    fun intField(body: String, key: String): Int? =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)")
            .find(body)?.groupValues?.get(1)?.toIntOrNull()

    fun escape(value: String): String = buildString {
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }

    fun unescape(value: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (val n = value[i + 1]) {
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'u' -> {
                        val hex = value.substring(i + 2, minOf(i + 6, value.length))
                        out.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                        i += 2 + hex.length
                    }
                    else -> { out.append(n); i += 2 }
                }
            } else {
                out.append(c); i++
            }
        }
        return out.toString()
    }

    fun okJson(extra: String = ""): String =
        if (extra.isEmpty()) "{\"ok\":true}" else "{\"ok\":true,$extra}"

    fun errorJson(message: String): String =
        "{\"ok\":false,\"error\":\"${escape(message)}\"}"

    fun volumeJson(index: Int, max: Int, muted: Boolean): String {
        val percent = if (max > 0) index * 100 / max else 0
        return "\"volume\":{\"index\":$index,\"max\":$max," +
            "\"percent\":$percent,\"muted\":$muted}"
    }

    /** Echo the command sequence id as its ACK in a JSON payload. */
    fun withAck(payload: String, seq: Long?): String {
        if (seq == null || !payload.startsWith("{")) return payload
        return "{\"ack\":$seq," + payload.drop(1)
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
 * download. BLE commands carry HMAC over (id, cmd, ts) instead.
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
     * BleCommandSigner: key = SHA-256(token), message = id+cmd+ts
     * concatenated with no separators.
     */
    fun bleSignature(
        token: String, id: String, cmd: String, ts: Long
    ): String = hmacSha256Hex(
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8)),
        "$id$cmd$ts".toByteArray(Charsets.UTF_8)
    )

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
