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
        identityComment = "Mi Remote"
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

    /**
     * Launches [packageName] (trying known alias packages when the primary
     * one is not installed) and verifies the app actually reached the
     * foreground before reporting success. Attempts, in order: saved
     * component, resolved Leanback component, Leanback monkey, plain
     * monkey. When [disableWirelessDebuggingAfter] is true (Shahid
     * workaround, long-press only), wireless debugging and ADB are turned
     * off after a verified launch; developer options stay enabled and
     * wireless debugging must be turned back on manually on the TV before
     * shortcuts work again.
     */
    suspend fun launchApp(
        host: String,
        packageName: String,
        component: String? = null,
        disableWirelessDebuggingAfter: Boolean = false
    ): String =
        withContext(Dispatchers.IO) {
            val candidates = KnownTvApps.candidatesFor(packageName)
            connect(host).use { client ->
                var lastError = ""
                var anyInstalled = false
                for (candidate in candidates) {
                    val path = runCatching {
                        client.shell("pm path $candidate")
                    }.getOrNull()
                    val installed = path?.stdoutText
                        ?.lineSequence()
                        ?.any { it.trim().startsWith("package:") } == true
                    if (!installed) continue
                    anyInstalled = true

                    val resolved = if (candidate == packageName) {
                        component
                    } else {
                        null
                    } ?: runCatching {
                        val out = client.shell(
                            TvLaunchCommands.resolveLeanbackCommand(candidate)
                        )
                        TvLaunchCommands.parseResolvedComponent(
                            out.stdoutText, candidate
                        )
                    }.getOrNull()

                    for (command in TvLaunchCommands.attempts(candidate, resolved)) {
                        val result = try {
                            client.shell(command)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            lastError = error.message ?: command
                            continue
                        }
                        if (!result.isSuccess &&
                            result.stdoutText.contains("Error", ignoreCase = true)
                        ) {
                            lastError = result.stdoutText.trim()
                            continue
                        }
                        if (waitForForeground(client, candidate)) {
                            if (disableWirelessDebuggingAfter) {
                                runCatching {
                                    client.shell(
                                        "settings put global adb_wifi_enabled 0" +
                                            " && settings put global adb_enabled 0"
                                    )
                                }
                            }
                            return@withContext candidate
                        }
                        lastError = "لم يصل التطبيق إلى المقدمة على الشاشة"
                    }
                }
                if (!anyInstalled) {
                    throw IllegalStateException(
                        "التطبيق غير مثبّت على الشاشة ($packageName)"
                    )
                }
                throw IllegalStateException(
                    lastError.ifBlank { "تعذر تشغيل التطبيق على الشاشة" }
                )
            }
        }

    /** Runs one shell command over the paired Wireless ADB connection. */
    suspend fun shellCommand(host: String, command: String): String =
        withContext(Dispatchers.IO) {
            connect(host).use { client ->
                val result = client.shell(command)
                if (!result.isSuccess) {
                    throw IllegalStateException(
                        result.stderrText.ifBlank { "فشل تنفيذ الأمر على الشاشة" }
                    )
                }
                result.stdoutText.trim()
            }
        }

    private suspend fun waitForForeground(
        client: io.github.rhythmcache.adb.AdbClient,
        packageName: String
    ): Boolean {
        repeat(4) {
            kotlinx.coroutines.delay(700)
            val out = runCatching {
                client.shell(
                    "dumpsys window windows | grep -E " +
                        "'mCurrentFocus|mFocusedApp'; " +
                        "dumpsys activity activities | grep -E " +
                        "'topResumedActivity|ResumedActivity' | head -5"
                )
            }.getOrNull() ?: return false
            if (TvLaunchCommands.isPackageForeground(
                    out.stdoutText, packageName
                )
            ) {
                return true
            }
        }
        return false
    }
}
