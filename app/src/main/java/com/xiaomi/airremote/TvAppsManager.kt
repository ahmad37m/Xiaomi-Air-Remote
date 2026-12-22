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

    enum class CompanionState { NOT_INSTALLED, INSTALLED_DISABLED, ENABLED, UNKNOWN }

    /**
     * Companion state on the TV: installed? accessibility service on?
     * Read over ADB so the phone can show the real state instead of
     * failing vaguely when Arabic/scroll/click need the companion.
     */
    suspend fun companionState(host: String): CompanionState =
        withContext(Dispatchers.IO) {
            connect(host).use { client ->
                val path = runCatching {
                    client.shell("pm path $COMPANION_PACKAGE")
                }.getOrNull()
                val installed = path?.stdoutText?.lineSequence()
                    ?.any { it.trim().startsWith("package:") } == true
                if (!installed) return@use CompanionState.NOT_INSTALLED
                val services = runCatching {
                    client.shell(
                        "settings get secure enabled_accessibility_services"
                    ).stdoutText
                }.getOrDefault("")
                if (AccessibilityServices.isPackageEnabled(
                        services, COMPANION_PACKAGE
                    )
                ) {
                    CompanionState.ENABLED
                } else {
                    CompanionState.INSTALLED_DISABLED
                }
            }
        }

    /**
     * Installs the companion APK embedded in this app onto the TV over
     * the existing Wireless ADB connection (push + pm install). ADB
     * installs bypass the Play Protect sideload block the user hit when
     * installing manually on the TV. Returns the pm output.
     */
    suspend fun installCompanion(
        host: String,
        apk: java.io.InputStream
    ): String = withContext(Dispatchers.IO) {
        connect(host).use { client ->
            // Snapshot the enabled accessibility services BEFORE the
            // install: updating a package can prune its entry, and
            // toggling ours from the TV settings screen rewrites the
            // list with a single entry on this firmware, switching
            // off other apps' services (MONET, TVSERVICE). After the
            // install we write back the FULL list -- every service
            // that was on, plus the companion appended -- never just
            // our own component.
            val servicesBefore = runCatching {
                client.shell(
                    "settings get secure enabled_accessibility_services"
                ).stdoutText
            }.getOrDefault("")
            val remote = "/data/local/tmp/mi-remote-companion.apk"
            apk.use { input -> client.sync.push(input, remote) }
            val result = client.shell(
                "pm install -r -g $remote; echo EXIT:\$?; rm -f $remote"
            )
            val out = (result.stdoutText + "\n" + result.stderrText).trim()
            if (!out.contains("Success")) {
                throw IllegalStateException(
                    "رفضت الشاشة تثبيت المرافق: " +
                        out.lineSequence().lastOrNull { it.isNotBlank() }
                            .orEmpty()
                )
            }
            // Re-read (the install may have changed the list), merge
            // both snapshots so nothing that was on is lost, append
            // the companion, and write the complete list back.
            val servicesAfter = runCatching {
                client.shell(
                    "settings get secure enabled_accessibility_services"
                ).stdoutText
            }.getOrDefault("")
            val preserved = (
                AccessibilityServices.parse(servicesBefore) +
                    AccessibilityServices.parse(servicesAfter)
                ).distinct().joinToString(":")
            val merged = AccessibilityServices.mergedWith(
                preserved, AccessibilityServices.COMPANION_COMPONENT
            )
            runCatching {
                client.shell(
                    "settings put secure " +
                        "enabled_accessibility_services '$merged'" +
                        " && settings put secure accessibility_enabled 1"
                )
            }
            // Open it once so the user sees the address/token and the
            // accessibility activation button on the TV.
            runCatching {
                client.shell(
                    "am start -n $COMPANION_PACKAGE/.MainActivity"
                )
            }
            out
        }
    }

    /**
     * Reads the companion pairing token over ADB (debug build, so
     * run-as works) so the phone can configure itself after install
     * instead of the user copying address + code by hand.
     */
    suspend fun companionToken(host: String): String? =
        withContext(Dispatchers.IO) {
            connect(host).use { client ->
                val out = runCatching {
                    client.shell(
                        "run-as $COMPANION_PACKAGE " +
                            "cat shared_prefs/companion.xml"
                    ).stdoutText
                }.getOrDefault("")
                Regex("name=\"token\">([^<]+)<").find(out)
                    ?.groupValues?.get(1)?.trim()?.ifBlank { null }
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

    companion object {
        const val COMPANION_PACKAGE = "com.xiaomi.airremote.companion"
    }
}
