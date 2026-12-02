package com.xiaomi.airremote

import android.content.Context
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.FileKeyProvider
import io.github.rhythmcache.adb.pairing.buildPairingIdentity
import kotlinx.coroutines.CancellationException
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
 * APKs are pulled, processed by the caller, and deleted one at a time.
 */
class TvAppsManager(context: Context) {
    private val appContext = context.applicationContext
    private val discovery = AdbMdnsDiscovery(appContext)
    private val keyProvider = FileKeyProvider(
        File(File(appContext.filesDir, "wireless_adb").apply { mkdirs() }, "adbkey"),
        identityComment = "Xiaomi Air Remote"
    )

    private suspend fun connect(host: String) =
        AdbClient.connectTls(
            host = host,
            port = discovery.discoverConnectPort(host),
            keyProvider = keyProvider,
            identity = buildPairingIdentity(keyProvider)
        )

    /**
     * Streams launchable apps to the caller. Only one temporary APK exists at a
     * time, and it is deleted even if processing fails or the operation is cancelled.
     */
    suspend fun downloadLaunchableApps(
        host: String,
        destination: File,
        onApp: suspend (TvRemoteApp) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        destination.mkdirs()
        connect(host).use { client ->
            val leanback = client.shell(
                "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER"
            )
            val standard = client.shell(
                "cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
            )
            val componentRegex = Regex("^([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*)/([^\\s]+)$")
            val components = linkedMapOf<String, String>()
            (leanback.stdoutText + "\n" + standard.stdoutText).lineSequence().forEach { raw ->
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

            var processed = 0
            components.entries.take(80).forEach { (packageName, activity) ->
                val safeName = packageName.replace(Regex("[^A-Za-z0-9_.]"), "_")
                val localApk = File(destination, "$safeName.apk")
                try {
                    val pathResult = client.shell("pm path $packageName")
                    val remoteApk = pathResult.stdoutText.lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.startsWith("package:") }
                        ?.removePrefix("package:")
                        ?: return@forEach

                    FileOutputStream(localApk).use { output ->
                        client.sync.pull(remoteApk, output)
                    }
                    if (localApk.length() <= 0L) return@forEach

                    onApp(TvRemoteApp(packageName, activity, localApk))
                    processed++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Some system packages do not allow the shell user to read their APK.
                } finally {
                    localApk.delete()
                }
            }
            processed
        }
    }

    suspend fun launchApp(host: String, packageName: String, component: String? = null): String =
        withContext(Dispatchers.IO) {
            require(packageName.matches(Regex("[A-Za-z0-9_.]+"))) {
                "معرّف التطبيق غير صالح"
            }
            connect(host).use { client ->
                val safeComponent = component?.takeIf {
                    it.matches(Regex("[A-Za-z0-9_.$]+"))
                }
                if (safeComponent != null) {
                    val explicit = client.shell("am start -n $packageName/$safeComponent")
                    if (explicit.isSuccess) return@withContext explicit.stdoutText.trim()
                }
                val fallback = client.shell("monkey -p $packageName 1")
                if (!fallback.isSuccess) {
                    throw IllegalStateException(
                        fallback.stderrText.ifBlank { "تعذر تشغيل التطبيق" }
                    )
                }
                fallback.stdoutText.trim()
            }
        }
}
