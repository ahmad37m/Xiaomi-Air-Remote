package com.xiaomi.airremote

import android.content.Context
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Performs Android Wireless Debugging pairing and verifies a real TLS ADB shell.
 * The long-term ADB key is stored only in the app's private internal directory.
 */
class WirelessAdbManager(context: Context) {
    private val keyProvider = FileKeyProvider(
        File(File(context.filesDir, "wireless_adb").apply { mkdirs() }, "adbkey"),
        identityComment = "Xiaomi Air Remote"
    )

    suspend fun pairAndVerify(
        host: String,
        pairingPort: Int,
        connectPort: Int,
        pairingCode: String
    ): String = withContext(Dispatchers.IO) {
        require(host.isNotBlank()) { "عنوان IP غير صالح" }
        require(pairingPort in 1..65535) { "منفذ الإقران غير صالح" }
        require(connectPort in 1..65535) { "منفذ الاتصال غير صالح" }
        require(pairingCode.matches(Regex("\\d{6}"))) { "رمز الاقتران يجب أن يتكون من 6 أرقام" }

        val identity = buildPairingIdentity(keyProvider)
        AdbClient.pairTls(
            host = host,
            port = pairingPort,
            pairingCode = pairingCode,
            keyProvider = keyProvider,
            identity = identity
        ).getOrThrow()

        connectAndVerify(host, connectPort)
    }

    /**
     * Reconnects with the saved TLS ADB identity. Pairing is only required once;
     * Android may assign a new connect port whenever Wireless Debugging restarts.
     */
    suspend fun connectAndVerify(host: String, connectPort: Int): String =
        withContext(Dispatchers.IO) {
            require(host.isNotBlank()) { "عنوان IP غير صالح" }
            require(connectPort in 1..65535) { "منفذ الاتصال غير صالح" }

            AdbClient.connectTls(
                host = host,
                port = connectPort,
                keyProvider = keyProvider,
                identity = buildPairingIdentity(keyProvider)
            ).use { client ->
                val result = client.shell("getprop ro.product.model")
                if (!result.isSuccess) {
                    throw IllegalStateException(
                        result.stderrText.ifBlank { "تعذر اختبار اتصال ADB" }
                    )
                }
                result.stdoutText.trim().ifBlank { "تم الاتصال بالتلفزيون" }
            }
        }
}
