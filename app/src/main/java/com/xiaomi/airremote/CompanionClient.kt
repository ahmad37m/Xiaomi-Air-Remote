package com.xiaomi.airremote

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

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

    /** Blocking; call from IO dispatcher. Throws on transport failure. */
    fun command(host: String, token: String, body: String): String {
        val url = URL("http://$host:$PORT/command")
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 5000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("X-Token", token)
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val stream = if (connection.responseCode in 200..299)
            connection.inputStream else connection.errorStream
        return BufferedReader(InputStreamReader(stream, "UTF-8")).readText()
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

    const val EXPECTED_COMPANION_VERSION = "1.0.4"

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
    fun postFrame(host: String, token: String, base64Jpeg: String): String {
        val url = URL("http://$host:$PORT/frame")
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 5000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("X-Token", token)
        connection.setRequestProperty("Content-Type", "text/plain")
        connection.outputStream.use {
            it.write(base64Jpeg.toByteArray(Charsets.UTF_8))
        }
        val stream = if (connection.responseCode in 200..299)
            connection.inputStream else connection.errorStream
        return BufferedReader(InputStreamReader(stream, "UTF-8")).readText()
    }

    /** Companion state from a ping/status response, for the link bar. */
    fun accessibilityOf(response: String): Boolean =
        Regex("\"accessibility\"\\s*:\\s*true").containsMatchIn(response)
}
