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
 * ADB ports are discovered from mDNS because Android may change them.
 */
class WirelessAdbManager(context: Context) {
    private val appContext = context.applicationContext
    private val keyProvider = FileKeyProvider(
        File(File(appContext.filesDir, "wireless_adb").apply { mkdirs() }, "adbkey"),
        identityComment = "Mi Remote"
    )
    private val discovery = AdbMdnsDiscovery(appContext)

    suspend fun pairAndVerify(
        host: String,
        pairingCode: String,
        manualPairingPort: Int? = null
    ): String = withContext(Dispatchers.IO) {
        require(host.isNotBlank()) { "عنوان IP غير صالح" }
        require(pairingCode.matches(Regex("\\d{6}"))) {
            "رمز الاقتران يجب أن يتكون من 6 أرقام"
        }

        // The TLS-connect advertisement may not exist until pairing succeeds.
        // Discover only the pairing service first, complete pairing, then wait
        // for Android to publish the connect service for the newly paired host.
        // A manually entered port (shown on the TV pairing screen) skips
        // mDNS entirely, which is the reliable fallback when discovery
        // times out on some networks.
        if (manualPairingPort != null) {
            require(manualPairingPort in 1..65535) { "منفذ الإقران غير صالح" }
        }
        val pairingPort = manualPairingPort
            ?: discovery.discoverPairingPort(host)
        val identity = buildPairingIdentity(keyProvider)

        AdbClient.pairTls(
            host = host,
            port = pairingPort,
            pairingCode = pairingCode,
            keyProvider = keyProvider,
            identity = identity
        ).getOrThrow()

        val connectPort = try {
            discovery.discoverConnectPort(host)
        } catch (e: Exception) {
            throw IllegalStateException(
                "نجح الإقران لكن تعذر العثور على منفذ الاتصال. " +
                    "أبقِ «تصحيح الأخطاء اللاسلكي» مفعّلاً واضغط «اتصال» " +
                    "لإعادة المحاولة دون رمز جديد.",
                e,
            )
        }
        verifyAtPort(host, connectPort)
    }

    suspend fun connectAndVerify(host: String): String =
        withContext(Dispatchers.IO) {
            require(host.isNotBlank()) { "عنوان IP غير صالح" }
            val connectPort = discovery.discoverConnectPort(host)
            verifyAtPort(host, connectPort)
        }

    private suspend fun verifyAtPort(host: String, connectPort: Int): String {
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
            return result.stdoutText.trim().ifBlank { "تم الاتصال بالتلفزيون" }
        }
    }
}
