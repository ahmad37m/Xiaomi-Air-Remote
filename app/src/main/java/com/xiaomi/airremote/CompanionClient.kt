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
    fun seqOf(body: String): Long? = longField(body, "seq")
    fun ackOf(response: String): Long? = longField(response, "ack")
    /** Command id as text: UUID string, or the signer's numeric id. */
    fun idOf(body: String): String? =
        stringField(body, "id") ?: longField(body, "id")?.toString()
    fun tsOf(body: String): Long? = longField(body, "ts")

    /**
     * Every command carries seq (ACK matching), a unique id (the
     * companion dedupes retries / cross-channel resends by it) and
     * ts (the companion rejects commands outside a 5-minute window).
     */
    fun buildCommand(cmd: String, text: String? = null,
                     percent: Int? = null, pkg: String? = null): String =
        // Same fields, same order, same escaping as the historical
        // hand-built body: byte-identical on the wire.
        ProtocolJson.stringify(
            ProtocolJson.obj(
                "cmd" to ProtocolJson.str(cmd),
                "seq" to ProtocolJson.num(nextSeq()),
                "id" to ProtocolJson.str(
                    java.util.UUID.randomUUID().toString()
                ),
                "ts" to ProtocolJson.num(System.currentTimeMillis()),
                "text" to text?.let { ProtocolJson.str(it) },
                "percent" to percent?.let { ProtocolJson.num(it) },
                "package" to pkg?.let { ProtocolJson.str(it) },
            )
        )

    /**
     * BLE authentication: HMAC over the complete canonical body
     * (every field except sig) derived from the token. The token
     * itself must never be put in the BLE payload.
     */
    fun bleSignature(token: String, body: String): String? {
        val obj = ProtocolJson.parseObject(body) ?: return null
        if (obj.string("cmd") == null ||
            (obj.string("id") == null && obj.long("id") == null) ||
            obj.long("ts") == null
        ) return null
        // Canonical body: every field except sig/token, exactly as
        // the companion re-derives it before verifying.
        val canonical = ProtocolJson.stringify(
            obj.without("sig", "token")
        )
        return HmacAuth.bleSignature(token, canonical)
    }

    fun escape(value: String): String = ProtocolJson.escape(value)

    /** True only for a top-level `"ok":true` in a JSON object. */
    fun isOk(response: String): Boolean = boolField(response, "ok")

    fun errorOf(response: String): String? =
        stringField(response, "error")

    fun parseVolume(response: String): AdbCommands.VolumeLevel? {
        val obj = ProtocolJson.parseObject(response) ?: return null
        // The companion nests volume as {"volume":{index,max,...}};
        // a flat index/max is still accepted for compatibility.
        val volume = obj.obj("volume") ?: obj
        val index = volume.int("index") ?: return null
        val max = volume.int("max") ?: return null
        if (max <= 0) return null
        return AdbCommands.VolumeLevel(index, max)
    }

    /** One entry of the companion's file_list response. */
    data class FileEntry(val name: String, val size: Long, val mime: String)

    /** Files from a file_list response; empty if malformed/absent. */
    fun parseFileList(response: String): List<FileEntry> {
        val files = ProtocolJson.parseObject(response)?.arr("files")
            ?: return emptyList()
        return files.items.mapNotNull { item ->
            val entry = item as? ProtocolJson.Obj ?: return@mapNotNull null
            val name = entry.string("name") ?: return@mapNotNull null
            FileEntry(
                name = name,
                size = entry.long("size") ?: 0L,
                mime = entry.string("mime").orEmpty(),
            )
        }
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

    const val EXPECTED_COMPANION_VERSION = "1.0.12"

    /**
     * Top-level string field, fully unescaped. (The historical regex
     * returned the raw escaped text; callers displaying or splitting
     * the value now get the actual string the companion sent.)
     */
    fun stringField(response: String, key: String): String? =
        ProtocolJson.stringField(response, key)
    fun longField(response: String, key: String): Long? =
        ProtocolJson.longField(response, key)
    fun boolField(response: String, key: String): Boolean =
        ProtocolJson.boolField(response, key)

    /** Share Screen frame (base64 JPEG) to the companion viewer. */
    fun postFrame(host: String, token: String, base64Jpeg: String): String =
        post(host, "/frame", token, base64Jpeg, "text/plain")

    /**
     * Persistent phone -> TV frame stream: one signed TLS connection
     * carrying length-prefixed raw JPEG frames (no per-frame TLS
     * handshake, no base64 inflation). Signed like /mic (empty-body
     * material); the caller writes frames with [writeMirrorFrame]
     * and closes the socket to end. [postFrame] stays as fallback
     * for an older companion. Blocking; call from IO.
     */
    fun openFrameStream(host: String, token: String): Socket =
        openSignedStream(host, token, "/frame-stream")

    /**
     * Persistent TV -> phone mirror stream: the companion pushes
     * length-prefixed raw JPEG screenshots as fast as it captures
     * them. Read with [readMirrorFrame]; close to stop. The old
     * per-frame "screenshot" command stays as fallback.
     */
    fun openMirrorStream(host: String, token: String): Socket =
        openSignedStream(host, token, "/mirror-stream")

    private fun openSignedStream(
        host: String, token: String, path: String
    ): Socket {
        val nonce = HmacAuth.newNonce()
        val sig = HmacAuth.requestSignature(
            token, nonce, path, HmacAuth.EMPTY_BODY_HASH
        )
        val socket = SecureChannel.connect(host, PORT, 5000, pairing = false)
        try {
            socket.soTimeout = 30_000
            socket.tcpNoDelay = true
            val head = "POST $path HTTP/1.1\r\n" +
                "Host: $host:$PORT\r\n" +
                "X-Nonce: $nonce\r\n" +
                "X-Sig: $sig\r\n" +
                "Content-Type: application/octet-stream\r\n" +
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

    fun writeMirrorFrame(output: java.io.OutputStream, jpeg: ByteArray) =
        TransferLogic.writeFrame(output, jpeg)

    /** Next mirror JPEG, or null when the stream ended/broke. */
    fun readMirrorFrame(input: java.io.InputStream): ByteArray? =
        TransferLogic.readFrame(input)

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
    /**
     * Resumable upload: hash the file first, ask the companion how
     * many bytes of this exact file (name+size+SHA-256) it already
     * holds in its private partial, then stream only the remainder.
     * A dropped connection retries from the new offset instead of
     * zero. The companion publishes the file only after the full
     * size and SHA-256 verify, so an existing TV file is never
     * corrupted by an interrupted overwrite. Resume parameters are
     * bound into the existing HMAC signature (v2 material); an
     * older companion that does not know /upload-status gets the
     * legacy whole-file upload unchanged. Blocking; call from IO.
     */
    fun uploadFile(
        host: String, token: String, name: String, mimeType: String,
        size: Long, overwrite: Boolean,
        openStream: () -> java.io.InputStream,
        onProgress: (Long) -> Unit
    ): String {
        if (size <= 0) {
            return legacyUploadFile(
                host, token, name, mimeType, size, overwrite,
                openStream, onProgress
            )
        }
        val sha256 = openStream().use { TransferLogic.sha256Hex(it) }
        var lastError: Exception? = null
        var delayMs = 600L
        repeat(4) { attempt ->
            try {
                val status = uploadStatus(host, token, name, size, sha256)
                    ?: return legacyUploadFile(
                        host, token, name, mimeType, size, overwrite,
                        openStream, onProgress
                    )
                if (!isOk(status)) return status
                val offset = TransferLogic.resumeOffset(
                    longField(status, "offset") ?: 0L, size
                )
                onProgress(offset)
                val response = uploadChunk(
                    host, token, name, mimeType, size, sha256,
                    offset, overwrite, openStream, onProgress
                )
                if (isOk(response)) {
                    val echoedSha = stringField(response, "sha256")
                    val echoedBytes = longField(response, "bytes")
                    if ((echoedSha == null || echoedSha == sha256) &&
                        (echoedBytes == null || echoedBytes == size)
                    ) return response
                    lastError = IllegalStateException(
                        "لم تتطابق بصمة الملف على الشاشة"
                    )
                } else {
                    // Definitive refusal (exists / too large / no
                    // space) is final; an incomplete/hash answer
                    // means the partial was kept or reset, so a
                    // resume retry can still finish the file.
                    val error = errorOf(response).orEmpty()
                    val retryable = error.contains("انقطع") ||
                        error.contains("بصمة") || error.contains("اكتمال")
                    if (!retryable) return response
                    lastError = IllegalStateException(error)
                }
            } catch (error: Exception) {
                lastError = error
            }
            if (attempt < 3) {
                Thread.sleep(delayMs)
                delayMs *= 2
            }
        }
        throw lastError
            ?: IllegalStateException("تعذر نقل الملف إلى الشاشة")
    }

    /**
     * Bytes of this exact file already on the TV, or null when the
     * companion predates resumable upload (unknown path / legacy
     * signature only) and the caller must fall back.
     */
    private fun uploadStatus(
        host: String, token: String, name: String,
        size: Long, sha256: String
    ): String? {
        val nonce = HmacAuth.newNonce()
        val sig = HmacAuth.requestSignature(
            token, nonce, "/upload-status",
            TransferLogic.uploadStatusMaterial(name, size, sha256)
        )
        val response = SecureChannel.connect(host, PORT, 5000, pairing = false)
            .use { socket ->
                socket.soTimeout = 15_000
                val head = "POST /upload-status HTTP/1.1\r\n" +
                    "Host: $host:$PORT\r\n" +
                    "X-Nonce: $nonce\r\n" +
                    "X-Sig: $sig\r\n" +
                    "X-File-Name: " +
                    java.net.URLEncoder.encode(name, "UTF-8") + "\r\n" +
                    "X-File-Size: $size\r\n" +
                    "X-File-Sha256: $sha256\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(head.toByteArray(Charsets.UTF_8)); flush()
                }
                socket.getInputStream().readBytes()
                    .toString(Charsets.UTF_8)
            }
        val body = response.substringAfter("\r\n\r\n", response)
        val error = errorOf(body).orEmpty()
        // Old companion: 404 unknown path, or 401 because it only
        // knows the legacy bare-name signature material.
        if (!isOk(body) && (error.contains("غير معروف") ||
                error.contains("توقيع"))
        ) return null
        return body
    }

    /** Stream only the remainder [offset]..[size] of the file. */
    private fun uploadChunk(
        host: String, token: String, name: String, mimeType: String,
        size: Long, sha256: String, offset: Long, overwrite: Boolean,
        openStream: () -> java.io.InputStream,
        onProgress: (Long) -> Unit
    ): String {
        SecureChannel.connect(host, PORT, 5000, pairing = false)
            .use { socket ->
                socket.soTimeout = 120_000
                val nonce = HmacAuth.newNonce()
                val sig = HmacAuth.requestSignature(
                    token, nonce, "/upload",
                    TransferLogic.uploadMaterial(name, offset, size, sha256)
                )
                val head = "POST /upload HTTP/1.1\r\n" +
                    "Host: $host:$PORT\r\n" +
                    "X-Nonce: $nonce\r\n" +
                    "X-Sig: $sig\r\n" +
                    "X-File-Name: " +
                    java.net.URLEncoder.encode(name, "UTF-8") + "\r\n" +
                    "X-Overwrite: ${if (overwrite) 1 else 0}\r\n" +
                    "X-Offset: $offset\r\n" +
                    "X-File-Size: $size\r\n" +
                    "X-File-Sha256: $sha256\r\n" +
                    "Content-Type: $mimeType\r\n" +
                    "Content-Length: ${size - offset}\r\n" +
                    "Connection: close\r\n\r\n"
                val out = socket.getOutputStream()
                out.write(head.toByteArray(Charsets.UTF_8))
                var sent = offset
                openStream().use { input ->
                    if (!TransferLogic.skipFully(input, offset)) {
                        throw IllegalStateException(
                            "تغيّر الملف على الجوال أثناء النقل"
                        )
                    }
                    val buffer = ByteArray(64 * 1024)
                    while (sent < size) {
                        val want = minOf(
                            buffer.size.toLong(), size - sent
                        ).toInt()
                        val n = input.read(buffer, 0, want)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        sent += n
                        onProgress(sent)
                    }
                }
                out.flush()
                if (sent != size) {
                    throw IllegalStateException(
                        "تغيّر حجم الملف على الجوال أثناء النقل"
                    )
                }
                val response = socket.getInputStream().readBytes()
                    .toString(Charsets.UTF_8)
                return response.substringAfter("\r\n\r\n", response)
            }
    }

    /** Legacy whole-file upload (older companion fallback). */
    private fun legacyUploadFile(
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
     * Resumable TV -> phone download into a private [partial] file
     * the caller keeps between attempts (and app restarts). Each
     * attempt declares the bytes already held; the companion streams
     * only the remainder and reports the total size + SHA-256, and
     * success requires both to match the assembled partial. The
     * caller publishes the partial only on success, so an existing
     * phone file is never touched by an interrupted download. An
     * older companion (legacy signature only) is served by the
     * legacy whole-file path into the same partial. Returns null on
     * success, or an Arabic error; on failure the partial is kept
     * for the next attempt unless its bytes proved corrupt.
     * Blocking; call from IO.
     */
    fun downloadFileResumable(
        host: String, token: String, name: String,
        expectedSize: Long, partial: java.io.File,
        onProgress: (Long) -> Unit
    ): String? {
        partial.parentFile?.mkdirs()
        var expected = expectedSize
        var lastError: String? = null
        var delayMs = 600L
        repeat(4) { attempt ->
            try {
                val held = if (partial.isFile) partial.length() else 0L
                val offset = if (expected > 0) {
                    TransferLogic.resumeOffset(held, expected)
                } else held
                if (offset == 0L && held > 0) {
                    // Partial no longer fits the declared file.
                    java.io.FileOutputStream(partial).close()
                }
                onProgress(offset)
                when (val result = downloadChunk(
                    host, token, name, offset, partial, onProgress
                )) {
                    is DownloadChunk.Done -> {
                        if (expected > 0 && result.total != expected &&
                            offset > 0
                        ) {
                            // The TV file changed under our partial:
                            // restart cleanly against its real size.
                            expected = result.total
                            java.io.FileOutputStream(partial).close()
                            lastError = "تغيّر الملف على الشاشة"
                        } else if (verifyPartial(
                                partial, result.total, result.sha256
                            )
                        ) {
                            return null
                        } else {
                            // Assembled bytes are corrupt: never
                            // resume onto them again.
                            runCatching { partial.delete() }
                            expected = result.total
                            lastError = "لم تتطابق بصمة الملف المستلم"
                        }
                    }
                    is DownloadChunk.Reset -> {
                        expected = result.total
                        java.io.FileOutputStream(partial).close()
                        lastError = result.message
                    }
                    is DownloadChunk.Legacy -> {
                        // Older companion: whole file, size-checked
                        // by the legacy path itself.
                        java.io.FileOutputStream(partial).close()
                        val error = downloadFile(
                            host, token, name,
                            openOutput = {
                                java.io.FileOutputStream(partial)
                            },
                            onProgress = onProgress
                        )
                        if (error == null &&
                            (expected <= 0 || partial.length() == expected)
                        ) return null
                        lastError = error
                            ?: "لم يكتمل حجم الملف المستلم"
                    }
                    is DownloadChunk.Fatal -> return result.message
                    is DownloadChunk.Retry -> lastError = result.message
                }
            } catch (error: Exception) {
                // Transport drop: the partial keeps every byte that
                // arrived; the next attempt resumes from its length.
                lastError = "انقطع النقل؛ سيُستأنف من حيث توقف"
            }
            if (attempt < 3) {
                Thread.sleep(delayMs)
                delayMs *= 2
            }
        }
        return (lastError ?: "تعذر استقبال الملف من الشاشة") +
            " — أعد المحاولة وسيُستأنف النقل من حيث توقف"
    }

    private sealed interface DownloadChunk {
        data class Done(val total: Long, val sha256: String?) :
            DownloadChunk
        data class Reset(val total: Long, val message: String) :
            DownloadChunk
        data class Retry(val message: String) : DownloadChunk
        data class Fatal(val message: String) : DownloadChunk
        data object Legacy : DownloadChunk
    }

    private fun verifyPartial(
        partial: java.io.File, total: Long, sha256: String?
    ): Boolean {
        if (total == 0L) {
            return (!partial.isFile || partial.length() == 0L) &&
                (sha256 == null || sha256 == TransferLogic.sha256Hex(
                    ByteArray(0)
                ))
        }
        if (!partial.isFile || partial.length() != total) return false
        if (sha256 == null) return true
        val actual = java.io.FileInputStream(partial).use {
            TransferLogic.sha256Hex(it)
        }
        return TransferLogic.isComplete(total, total, actual, sha256)
    }

    /** One resume attempt: append the remainder to [partial]. */
    private fun downloadChunk(
        host: String, token: String, name: String, offset: Long,
        partial: java.io.File, onProgress: (Long) -> Unit
    ): DownloadChunk {
        SecureChannel.connect(host, PORT, 5000, pairing = false)
            .use { socket ->
                socket.soTimeout = 120_000
                val nonce = HmacAuth.newNonce()
                val sig = HmacAuth.requestSignature(
                    token, nonce, "/download",
                    TransferLogic.downloadMaterial(name, offset)
                )
                val head = "POST /download HTTP/1.1\r\n" +
                    "Host: $host:$PORT\r\n" +
                    "X-Nonce: $nonce\r\n" +
                    "X-Sig: $sig\r\n" +
                    "X-File-Name: " +
                    java.net.URLEncoder.encode(name, "UTF-8") + "\r\n" +
                    "X-Offset: $offset\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(head.toByteArray(Charsets.UTF_8)); flush()
                }
                val input = java.io.BufferedInputStream(
                    socket.getInputStream()
                )
                val (status, headers) = readHttpHead(input)
                    ?: return DownloadChunk.Retry(
                        "انقطع الاتصال بالشاشة"
                    )
                val total = headers["x-total-size"]?.toLongOrNull()
                val sha256 = headers["x-file-sha256"]
                    ?.takeIf { TransferLogic.isSha256Hex(it) }
                if (status == 416 && total != null) {
                    return DownloadChunk.Reset(
                        total, "تغيّر الملف على الشاشة"
                    )
                }
                if (status != 200) {
                    val body = input.readBytes()
                        .toString(Charsets.UTF_8)
                    val error = errorOf(body).orEmpty()
                    // Older companion knows only the legacy
                    // bare-name signature material.
                    if (error.contains("توقيع")) {
                        return DownloadChunk.Legacy
                    }
                    return DownloadChunk.Fatal(
                        error.ifEmpty { "رفضت الشاشة إرسال الملف" }
                    )
                }
                val length = headers["content-length"]
                    ?.toLongOrNull() ?: -1L
                val echoedOffset = headers["x-offset"]?.toLongOrNull()
                if (total == null || echoedOffset == null) {
                    return DownloadChunk.Legacy
                }
                if (echoedOffset != offset ||
                    length != total - offset
                ) {
                    return DownloadChunk.Reset(
                        total, "رد غير متسق من الشاشة"
                    )
                }
                var received = offset
                java.io.FileOutputStream(partial, offset > 0).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (received < total) {
                        val want = minOf(
                            buffer.size.toLong(), total - received
                        ).toInt()
                        val n = input.read(buffer, 0, want)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        received += n
                        onProgress(received)
                    }
                    out.flush()
                    runCatching { out.channel.force(false) }
                }
                if (received != total) {
                    return DownloadChunk.Retry(
                        "انقطع النقل قبل اكتمال الملف"
                    )
                }
                return DownloadChunk.Done(total, sha256)
            }
    }

    /** Status + headers of one HTTP response head, or null. */
    private fun readHttpHead(
        input: java.io.InputStream
    ): Pair<Int, Map<String, String>>? {
        val headerBytes = java.io.ByteArrayOutputStream()
        var matched = 0
        while (matched < 4) {
            val b = input.read()
            if (b < 0) return null
            headerBytes.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (headerBytes.size() > 16_384) return null
        }
        val lines = headerBytes.toString("UTF-8").split("\r\n")
        val status = lines.firstOrNull()?.split(' ')
            ?.getOrNull(1)?.toIntOrNull() ?: return null
        val headers = lines.drop(1).mapNotNull { line ->
            val i = line.indexOf(':')
            if (i <= 0) null
            else line.substring(0, i).trim().lowercase() to
                line.substring(i + 1).trim()
        }.toMap()
        return status to headers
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
        boolField(response, "accessibility")
}
