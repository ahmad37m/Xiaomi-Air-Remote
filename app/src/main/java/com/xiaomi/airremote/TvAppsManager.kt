package com.xiaomi.airremote

import android.content.Context
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

data class TvRemoteApp(
    val packageName: String,
    val component: String,
    val apkFile: File
)

/**
 * Wireless ADB operations for the paired Xiaomi / Google TV.
 * The persistent ADB key remains inside the app's private files directory.
 */
class WirelessAdbManager(context: Context) {
    private val appContext = context.applicationContext
    private val keyProvider = FileKeyProvider(
        File(File(appContext.filesDir, "wireless_adb").apply { mkdirs() }, "adbkey"),
        identityComment = "Xiaomi Air Remote"
    )

    private fun connect(host: String, port: Int) =
        AdbClient.connectTls(
            host = host,
            port = port,
            keyProvider = keyProvider,
            identity = buildPairingIdentity(keyProvider)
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

        AdbClient.connectTls(
            host = host,
            port = connectPort,
            keyProvider = keyProvider,
            identity = identity
        ).use { client ->
            val result = client.shell("getprop ro.product.model")
            if (!result.isSuccess) {
                throw IllegalStateException(
                    result.stderrText.ifBlank { "نجح الإقران لكن فشل اختبار اتصال ADB" }
                )
            }
            result.stdoutText.trim().ifBlank { "تم الاتصال بالتلفزيون" }
        }
    }

    /**
     * Queries Android TV launcher activities and pulls each base APK temporarily
     * so the phone can read the app's real label and launcher icon.
     */
    suspend fun downloadLaunchableApps(
        host: String,
        port: Int,
        destination: File
    ): List<TvRemoteApp> = withContext(Dispatchers.IO) {
        destination.mkdirs()
        connect(host, port).use { client ->
            val leanback = client.shell(
                "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER"
            )
            val standard = client.shell(
                "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
            )
            val componentRegex = Regex("^([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*)/([^\\s]+)$")
            val components = linkedMapOf<String, String>()
            (leanback.stdoutText + "\\n" + standard.stdoutText).lineSequence().forEach { raw ->
                val line = raw.trim().removePrefix("ComponentInfo{").removeSuffix("}")
                val match = componentRegex.matchEntire(line) ?: return@forEach
                val packageName = match.groupValues[1]
                components.putIfAbsent(packageName, line.substringAfter('/'))
            }
            if (components.isEmpty()) {
                throw IllegalStateException(
                    (leanback.stderrText + " " + standard.stderrText).trim()
                        .ifBlank { "لم يتم العثور على تطبيقات قابلة للتشغيل على التلفزيون" }
                )
            }

            val apps = mutableListOf<TvRemoteApp>()
            components.entries.take(80).forEach { (packageName, activity) ->
                try {
                    val pathResult = client.shell("pm path $packageName")
                    val remoteApk = pathResult.stdoutText.lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.startsWith("package:") }
                        ?.removePrefix("package:")
                        ?: return@forEach
                    val safeName = packageName.replace(Regex("[^A-Za-z0-9_.]"), "_")
                    val localApk = File(destination, "$safeName.apk")
                    FileOutputStream(localApk).use { output ->
                        client.sync.pull(remoteApk, output)
                    }
                    if (localApk.length() > 0L) {
                        apps.add(TvRemoteApp(packageName, activity, localApk))
                    } else {
                        localApk.delete()
                    }
                } catch (_: Exception) {
                    // Some system packages do not allow the shell user to read their APK.
                }
            }
            apps
        }
    }

    suspend fun launchApp(host: String, port: Int, packageName: String): String =
        withContext(Dispatchers.IO) {
            require(packageName.matches(Regex("[A-Za-z0-9_.]+"))) {
                "معرّف التطبيق غير صالح"
            }
            connect(host, port).use { client ->
                val result = client.shell("monkey -p $packageName 1")
                if (!result.isSuccess) {
                    throw IllegalStateException(
                        result.stderrText.ifBlank { "تعذر تشغيل التطبيق" }
                    )
                }
                result.stdoutText.trim()
            }
        }
}
