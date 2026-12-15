package com.xiaomi.airremote

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Client for the TV companion app (local network, pairing token). */
object CompanionClient {
    const val PORT = 8765

    fun buildCommand(cmd: String, text: String? = null,
                     percent: Int? = null, pkg: String? = null): String {
        val parts = mutableListOf("\"cmd\":\"${escape(cmd)}\"")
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
}
