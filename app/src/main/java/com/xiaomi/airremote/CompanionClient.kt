package com.xiaomi.airremote

import java.net.InetSocketAddress
import java.net.Socket

/** Client for the TV companion app (local network, pairing token). */
object CompanionClient {
    const val PORT = 8765

    /** Monotonic sequence id: every command expects an ACK echoing it. */
    private val sequence = java.util.concurrent.atomic.AtomicLong(0)
    fun nextSeq(): Long = sequence.incrementAndGet()
    fun seqOf(body: String): Long? =
        Regex("\"seq\"\\s*:\\s*(\\d+)").find(body)
            ?.groupValues?.get(1)?.toLongOrNull()
    fun ackOf(response: String): Long? =
        Regex("\"ack\"\\s*:\\s*(\\d+)").find(response)
            ?.groupValues?.get(1)?.toLongOrNull()

    fun buildCommand(cmd: String, text: String? = null,
                     percent: Int? = null, pkg: String? = null): String {
        val parts = mutableListOf("\"cmd\":\"${escape(cmd)}\"", "\"seq\":${nextSeq()}")
        text?.let { parts += "\"text\":\"${escape(it)}\"" }
        percent?.let { parts += "\"percent\":$it" }
        pkg?.let { parts += "\"package\":\"${escape(it)}\"" }
        return "{" + parts.joinToString(",") + "}"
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

    /**
     * Blocking; call from IO dispatcher. Throws on transport failure.
     * Raw socket HTTP to the companion hub on the home network: the
     * Socket API is not subject to the cleartext policy that blocked
     * HttpURLConnection ("Cleartext HTTP traffic to ... not permitted"),
     * so no manifest cleartext opt-in is needed.
     */
    /**
     * Automatic pairing after manual install: while the companion
     * app is open on the TV its pairing window returns the strong
     * token to the phone app. No code entry, no ADB involved.
     * Blocking; call from IO.
     */
    fun autoPair(host: String): String? {
        val response = runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, PORT), 3000)
                socket.soTimeout = 5000
                val head = "GET /pair HTTP/1.1\r\n" +
                    "Host: $host:$PORT\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(head.toByteArray(Charsets.UTF_8)); flush()
                }
                socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
        }.getOrNull() ?: return null
        val body = response.substringAfter("\r\n\r\n", response)
        return stringField(body, "token")?.takeIf { it.length >= 32 }
    }

    fun command(host: String, token: String, body: String): String =
        post(host, "/command", token, body, "application/json")

    private fun post(
        host: String, path: String, token: String,
        body: String, contentType: String
    ): String {
        val bytes = body.toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, PORT), 3000)
            socket.soTimeout = 5000
            val head = "POST $path HTTP/1.1\r\n" +
                "Host: $host:$PORT\r\n" +
                "X-Token: $token\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8))
                write(bytes)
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
     * backoff. A definitive companion error (ok:false) is returned as-is
     * without retrying, so the real reason reaches the user.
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

    const val EXPECTED_COMPANION_VERSION = "1.0.8"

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
     * Download/Mi Remote on the TV internal storage. Reports progress
     * bytes; throws on transport failure. Blocking; call from IO.
     */
    fun uploadFile(
        host: String, token: String, name: String, mimeType: String,
        size: Long, overwrite: Boolean,
        openStream: () -> java.io.InputStream,
        onProgress: (Long) -> Unit
    ): String {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, PORT), 5000)
            socket.soTimeout = 120_000
            val encodedName = java.net.URLEncoder.encode(name, "UTF-8")
            val head = "POST /upload HTTP/1.1\r\n" +
                "Host: $host:$PORT\r\n" +
                "X-Token: $token\r\n" +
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
     * TV -> phone: stream one file stored on the TV back to the phone.
     * Returns null on success, or the companion error text. Blocking;
     * call from IO dispatcher.
     */
    fun downloadFile(
        host: String, token: String, name: String,
        openOutput: (Long) -> java.io.OutputStream,
        onProgress: (Long) -> Unit
    ): String? {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, PORT), 5000)
            socket.soTimeout = 120_000
            val encodedName = java.net.URLEncoder.encode(name, "UTF-8")
            val head = "POST /download HTTP/1.1\r\n" +
                "Host: $host:$PORT\r\n" +
                "X-Token: $token\r\n" +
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
