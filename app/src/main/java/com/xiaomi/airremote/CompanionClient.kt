package com.xiaomi.airremote

import android.content.Context
import java.net.Socket

/**
 * Client for the TV companion app: mutual TLS on port 8765 with
 * pinned certificates (see SecureChannel). The pairing token is
 * received once from /pair during the pairing window and is never
 * sent again; every request is authenticated with a random nonce
 * plus an HMAC signature derived from the token.
 */
object CompanionClient {
    const val PORT = 8765

    /**
     * Must be called once before any other function, e.g. from
     * MainActivity.onCreate: CompanionClient.init(this).
     * The TLS client identity and the pinned TV fingerprint live in
     * SharedPreferences / AndroidKeyStore, which need a Context.
     */
    fun init(context: Context) = SecureChannel.init(context)

    /** Forget the pinned TV certificate locally (after unpair). */
    fun clearPairing() = SecureChannel.clearPairing()

    /** Pinned companion certificate fingerprint, for display. */
    fun pinnedFingerprint(): String? = SecureChannel.pinnedFingerprint()

    /** Monotonic sequence id: every command expects an ACK echoing it. */
    private val sequence = java.util.concurrent.atomic.AtomicLong(0)
    fun nextSeq(): Long = sequence.incrementAndGet()
    fun seqOf(body: String): Long? =
        Regex("\"seq\"\\s*:\\s*(\\d+)").find(body)
            ?.groupValues?.get(1)?.toLongOrNull()
    fun ackOf(response: String): Long? =
        Regex("\"ack\"\\s*:\\s*(\\d+)").find(response)
            ?.groupValues?.get(1)?.toLongOrNull()
    fun idOf(body: String): String? = stringField(body, "id")
    fun tsOf(body: String): Long? = longField(body, "ts")

    /**
     * Every command carries seq (ACK matching), a unique id (the
     * companion dedupes retries / cross-channel resends by it) and
     * ts (the companion rejects commands outside a 5-minute window).
     */
    fun buildCommand(cmd: String, text: String? = null,
                     percent: Int? = null, pkg: String? = null): String {
        val parts = mutableListOf(
            "\"cmd\":\"${escape(cmd)}\"",
            "\"seq\":${nextSeq()}",
            "\"id\":\"${java.util.UUID.randomUUID()}\"",
            "\"ts\":${System.currentTimeMillis()}",
        )
        text?.let { parts += "\"text\":\"${escape(it)}\"" }
        percent?.let { parts += "\"percent\":$it" }
        pkg?.let { parts += "\"package\":\"${escape(it)}\"" }
        return "{" + parts.joinToString(",") + "}"
    }

    /**
     * BLE authentication: HMAC over the complete canonical body
     * (every field except sig) derived from the token. The token
     * itself must never be put in the BLE payload.
     */
    fun bleSignature(token: String, body: String): String? {
        if (idOf(body) == null || stringField(body, "cmd") == null ||
            tsOf(body) == null
        ) return null
        return HmacAuth.bleSignature(token, body.trim())
    }

    /** Return [body] with its BLE "sig" field injected. */
    fun signBleCommand(body: String, token: String): String {
        val sig = bleSignature(token, body) ?: return body
        val trimmed = body.trimEnd()
        if (!trimmed.endsWith("}")) return body
        return trimmed.dropLast(1) + ",\"sig\":\"$sig\"}"
    }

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

    fun isOk(response: String): Boolean =
        Regex("\"ok\"\\s*:\\s*true").containsMatchIn(response)

    fun errorOf(response: String): String? =
        Regex("\"error\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            .find(response)?.groupValues?.get(1)

    fun parseVolume(response: String): AdbCommands.VolumeLevel? {
        val index = Regex("\"index\"\\s*:\\s*(\\d+)").find(response)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val max = Regex("\"max\"\\s*:\\s*(\\d+)").find(response)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        if (max <= 0) return null
        return AdbCommands.VolumeLevel(index, max)
    }

    /** Outcome of one companion pairing attempt. */
    sealed interface AutoPairResult {
        /** Paired; [token] is the strong pairing token to store. */
        data class Paired(val token: String) : AutoPairResult

        /**
         * The companion requires the short confirmation code shown
         * on the TV screen. Ask the user for it and retry with
         * [autoPair] passing the code; never prompt before this.
         */
        data object NeedsCode : AutoPairResult

        /** Pairing window closed, wrong code, or unreachable. */
        data object Failed : AutoPairResult
    }

    /**
     * Automatic pairing after manual install: while the companion
     * app is open on the TV its pairing window returns the strong
     * token to the phone app, inside mutual TLS, and both sides pin
     * each other's certificate fingerprint. No ADB. Blocking; call
     * from IO.
     *
     * Assumed companion interface (to be matched on the companion
     * side): plain `GET /pair` pairs directly while the window is
     * open. If the companion instead requires the confirmation code
     * displayed on the TV, it answers with a JSON body such as
     * {"ok":false,"error":"code_required"} (also accepted:
     * "needs_code" / "pairing_code_required", or a boolean
     * "code_required":true field), and the phone retries once as
     * `GET /pair?code=XXXXXX` with the code the user typed. A wrong
     * code is answered the same way, so the caller may re-prompt.
     */
    fun autoPair(host: String, code: String? = null): AutoPairResult {
        val path = if (code.isNullOrBlank()) "/pair"
            else "/pair?code=" + java.net.URLEncoder.encode(
                code.trim(), "UTF-8"
            )
        val response = runCatching {
            SecureChannel.connect(host, PORT, 3000, pairing = true)
                .use { socket ->
                    socket.soTimeout = 5000
                    val head = "GET $path HTTP/1.1\r\n" +
                        "Host: $host:$PORT\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(head.toByteArray(Charsets.UTF_8)); flush()
                    }
                    socket.getInputStream().readBytes()
                        .toString(Charsets.UTF_8)
                }
        }.getOrNull() ?: return AutoPairResult.Failed
        val body = response.substringAfter("\r\n\r\n", response)
        val token = stringField(body, "token")?.takeIf { it.length >= 32 }
        if (token != null) {
            SecureChannel.confirmPairingPin()
            return AutoPairResult.Paired(token)
        }
        val error = errorOf(body)?.lowercase().orEmpty()
        // Only an explicit marker prompts for a code: a bare
        // 401/403 also means "pairing window closed" today, and
        // must never make the user type a code that cannot work.
        val codeRequired = boolField(body, "code_required") ||
            boolField(body, "needs_code") ||
            (error.contains("code") && (
                error.contains("required") || error.contains("needs") ||
                    error.contains("wrong") ||
                    error.contains("invalid")
                ))
        return if (codeRequired) AutoPairResult.NeedsCode
            else AutoPairResult.Failed
    }

    fun command(host: String, token: String, body: String): String =
        post(host, "/command", token, body, "application/json")

    /** Signed companion state request (no command execution). */
    fun status(host: String, token: String): String =
        request(host, "GET", "/status", token, null, null)

    /**
     * Unpair: the companion wipes its token and the pinned phone
     * fingerprint; on success the pinned TV fingerprint is forgotten
     * locally too. The caller must also drop its stored token.
     * Blocking; call from IO.
     */
    fun unpair(host: String, token: String): String {
        val response = commandWithRetry(host, token, buildCommand("unpair"))
        if (isOk(response)) clearPairing()
        return response
    }

    private fun post(
        host: String, path: String, token: String,
        body: String, contentType: String
    ): String = request(
        host, "POST", path, token,
        body.toByteArray(Charsets.UTF_8), contentType
    )

    /**
     * One signed request over mutual TLS. Headers carry a fresh
     * nonce and HMAC(nonce, path, body-hash); the token never
     * leaves the phone. Blocking; call from IO dispatcher.
     */
    private fun request(
        host: String, method: String, path: String, token: String,
        body: ByteArray?, contentType: String?
    ): String {
        val nonce = HmacAuth.newNonce()
        val sig = HmacAuth.requestSignature(
            token, nonce, path,
            body?.let { HmacAuth.bodyHash(it) } ?: HmacAuth.EMPTY_BODY_HASH
        )
        SecureChannel.connect(host, PORT, 3000, pairing = false)
            .use { socket ->
                socket.soTimeout = 5000
                val head = "$method $path HTTP/1.1\r\n" +
                    "Host: $host:$PORT\r\n" +
                    "X-Nonce: $nonce\r\n" +
                    "X-Sig: $sig\r\n" +
                    (contentType?.let { "Content-Type: $it\r\n" } ?: "") +
                    "Content-Length: ${body?.size ?: 0}\r\n" +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(head.toByteArray(Charsets.UTF_8))
                    body?.let { write(it) }
                    flush()
                }
                val response = socket.getInputStream().readBytes()
                    .toString(Charsets.UTF_8)
                return response.substringAfter("\r\n\r\n", response)
            }
    }

    /**
     * Reliable send: waits for the companion ACK echoing this command's
     * sequence id and re-sends on transport failure / missing ACK with
     * backoff. Each attempt uses a fresh nonce; the command id stays
     * the same, so the companion executes it at most once and returns
     * the cached result for a retry. A definitive companion error
     * (ok:false) is returned as-is without retrying.
     * Blocking; call from IO dispatcher.
     */
    fun commandWithRetry(
        host: String, token: String, body: String, attempts: Int = 3
    ): String {
        val seq = seqOf(body)
        var lastError: Exception? = null
        var delayMs = 400L
        repeat(attempts) { attempt ->
            try {
                val response = command(host, token, body)
                if (!isOk(response)) return response
                if (seq == null || ackOf(response) == seq) return response
                lastError = IllegalStateException("لم يصل تأكيد استلام الأمر")
            } catch (error: Exception) {
                lastError = error
            }
            if (attempt < attempts - 1) {
                Thread.sleep(delayMs)
                delayMs *= 2
            }
        }
        throw lastError ?: IllegalStateException("تعذر الاتصال بالمرافق")
    }

    const val EXPECTED_COMPANION_VERSION = "1.0.9"

    fun stringField(response: String, key: String): String? =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            .find(response)?.groupValues?.get(1)
    fun longField(response: String, key: String): Long? =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)")
            .find(response)?.groupValues?.get(1)?.toLongOrNull()
    fun boolField(response: String, key: String): Boolean =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*true")
            .containsMatchIn(response)

    /** Share Screen frame (base64 JPEG) to the companion viewer. */
    fun postFrame(host: String, token: String, base64Jpeg: String): String =
        post(host, "/frame", token, base64Jpeg, "text/plain")

    /**
     * Open the signed TLS microphone stream (PCM16 mono 16 kHz):
     * headers are already written; the caller writes audio bytes and
     * closes the socket to end the stream. Replaces the old raw
     * socket + X-Token head. Blocking; call from IO.
     */
    fun openMicStream(host: String, token: String): Socket {
        val nonce = HmacAuth.newNonce()
        val sig = HmacAuth.requestSignature(
            token, nonce, "/mic", HmacAuth.EMPTY_BODY_HASH
        )
        val socket = SecureChannel.connect(host, PORT, 5000, pairing = false)
        try {
            socket.soTimeout = 0
            val head = "POST /mic HTTP/1.1\r\n" +
                "Host: $host:$PORT\r\n" +
                "X-Nonce: $nonce\r\n" +
                "X-Sig: $sig\r\n" +
                "Content-Type: audio/L16;rate=16000\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8)); flush()
            }
            return socket
        } catch (error: Exception) {
            runCatching { socket.close() }
            throw error
        }
    }

    /** Human-readable Arabic file size, e.g. "١٫٥ ميغابايت" style digits. */
    fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes بايت"
        bytes < 1024 * 1024 -> "%.1f كيلوبايت".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 ->
            "%.1f ميغابايت".format(bytes / (1024.0 * 1024))
        else -> "%.2f غيغابايت".format(bytes / (1024.0 * 1024 * 1024))
    }

    /**
     * Stream one file to the companion hub, which saves it under
     * Download/Mi Remote on the TV internal storage. The signature
     * covers the file name. Reports progress bytes; throws on
     * transport failure. Blocking; call from IO.
     */
    fun uploadFile(
        host: String, token: String, name: String, mimeType: String,
        size: Long, overwrite: Boolean,
        openStream: () -> java.io.InputStream,
        onProgress: (Long) -> Unit
    ): String {
        SecureChannel.connect(host, PORT, 5000, pairing = false)
            .use { socket ->
                socket.soTimeout = 120_000
                val encodedName = java.net.URLEncoder.encode(name, "UTF-8")
                val nonce = HmacAuth.newNonce()
                val sig = HmacAuth.requestSignature(
                    token, nonce, "/upload", name
                )
                val head = "POST /upload HTTP/1.1\r\n" +
                    "Host: $host:$PORT\r\n" +
                    "X-Nonce: $nonce\r\n" +
                    "X-Sig: $sig\r\n" +
                    "X-File-Name: $encodedName\r\n" +
                    "X-Overwrite: ${if (overwrite) 1 else 0}\r\n" +
                    "Content-Type: $mimeType\r\n" +
                    "Content-Length: $size\r\n" +
                    "Connection: close\r\n\r\n"
                val out = socket.getOutputStream()
                out.write(head.toByteArray(Charsets.UTF_8))
                var sent = 0L
                openStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        sent += n
                        onProgress(sent)
                    }
                }
                out.flush()
                val response = socket.getInputStream().readBytes()
                    .toString(Charsets.UTF_8)
                return response.substringAfter("\r\n\r\n", response)
            }
    }

    /**
     * Companion self-update over Wi-Fi: sends the verified embedded
     * companion APK to the already-installed companion on the
     * authenticated channel; it verifies its own package/signature
     * and installs itself. Blocking; call from IO dispatcher.
     */
    fun uploadCompanionUpdate(
        host: String, token: String, apk: java.io.File
    ): String {
        SecureChannel.connect(host, PORT, 5000, pairing = false)
            .use { socket ->
                socket.soTimeout = 120_000
                val name = "companion-update.apk"
                val nonce = HmacAuth.newNonce()
                val sig = HmacAuth.requestSignature(
                    token, nonce, "/update-apk", name
                )
                val head = "POST /update-apk HTTP/1.1\r\n" +
                    "Host: $host:$PORT\r\n" +
                    "X-Nonce: $nonce\r\n" +
                    "X-Sig: $sig\r\n" +
                    "X-File-Name: $name\r\n" +
                    "Content-Type: application/vnd.android.package-archive\r\n" +
                    "Content-Length: ${apk.length()}\r\n" +
                    "Connection: close\r\n\r\n"
                val out = socket.getOutputStream()
                out.write(head.toByteArray(Charsets.UTF_8))
                java.io.FileInputStream(apk).use { it.copyTo(out) }
                out.flush()
                val response = socket.getInputStream().readBytes()
                    .toString(Charsets.UTF_8)
                return response.substringAfter("\r\n\r\n", response)
            }
    }

    /**
     * TV -> phone: stream one file stored on the TV back to the phone.
     * The signature covers the file name. Returns null on success, or
     * the companion error text. Blocking; call from IO dispatcher.
     */
    fun downloadFile(
        host: String, token: String, name: String,
        openOutput: (Long) -> java.io.OutputStream,
        onProgress: (Long) -> Unit
    ): String? {
        SecureChannel.connect(host, PORT, 5000, pairing = false)
            .use { socket ->
                socket.soTimeout = 120_000
                val encodedName = java.net.URLEncoder.encode(name, "UTF-8")
                val nonce = HmacAuth.newNonce()
                val sig = HmacAuth.requestSignature(
                    token, nonce, "/download", name
                )
                val head = "POST /download HTTP/1.1\r\n" +
                    "Host: $host:$PORT\r\n" +
                    "X-Nonce: $nonce\r\n" +
                    "X-Sig: $sig\r\n" +
                    "X-File-Name: $encodedName\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(head.toByteArray(Charsets.UTF_8)); flush()
                }
                val input = java.io.BufferedInputStream(
                    socket.getInputStream()
                )
                val headerBytes = java.io.ByteArrayOutputStream()
                var matched = 0
                while (matched < 4) {
                    val b = input.read()
                    if (b < 0) return "انقطع الاتصال بالشاشة"
                    headerBytes.write(b)
                    matched = when {
                        matched == 0 && b == '\r'.code -> 1
                        matched == 1 && b == '\n'.code -> 2
                        matched == 2 && b == '\r'.code -> 3
                        matched == 3 && b == '\n'.code -> 4
                        b == '\r'.code -> 1
                        else -> 0
                    }
                    if (headerBytes.size() > 16_384) {
                        return "رد غير مفهوم من الشاشة"
                    }
                }
                val lines = headerBytes.toString("UTF-8").split("\r\n")
                val status = lines.firstOrNull()?.split(' ')
                    ?.getOrNull(1)?.toIntOrNull() ?: 0
                val headers = lines.drop(1).mapNotNull { line ->
                    val i = line.indexOf(':')
                    if (i <= 0) null
                    else line.substring(0, i).trim().lowercase() to
                        line.substring(i + 1).trim()
                }.toMap()
                val length = headers["content-length"]?.toLongOrNull() ?: -1L
                if (status != 200) {
                    val body = input.readBytes().toString(Charsets.UTF_8)
                    return errorOf(body) ?: "رفضت الشاشة إرسال الملف"
                }
                var received = 0L
                openOutput(length).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (length < 0 || received < length) {
                        val want = if (length < 0) buffer.size else
                            minOf(buffer.size.toLong(), length - received)
                                .toInt()
                        if (want <= 0) break
                        val n = input.read(buffer, 0, want)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        received += n
                        onProgress(received)
                    }
                }
                if (length >= 0 && received != length) {
                    return "انقطع النقل قبل اكتمال الملف؛ أعد المحاولة"
                }
                return null
            }
    }

    /** Companion state from a ping/status response, for the link bar. */
    fun accessibilityOf(response: String): Boolean =
        Regex("\"accessibility\"\\s*:\\s*true").containsMatchIn(response)
}
