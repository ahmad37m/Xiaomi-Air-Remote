package com.xiaomi.airremote.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Foreground service hosting the local-network HTTP command server. */
class CompanionService : Service() {

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // If startForeground fails after startForegroundService(), Android
        // kills the whole app. Catch it, record it for the TV screen, and
        // stop cleanly so the UI stays open and can retry.
        val foregroundOk = runCatching { startForegroundWithNotification() }
            .onFailure {
                state = "تعذر بدء خدمة المرافق"
                CompanionPrefs.recordError(this, "بدء خدمة المرافق", it)
            }
            .isSuccess
        if (!foregroundOk) {
            stopSelf()
            return
        }
        running = true
        state = "جارٍ بدء خادم المرافق…"
        thread(name = "companion-http", isDaemon = true) { serve() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        START_STICKY

    override fun onDestroy() {
        running = false
        runCatching { serverSocket?.close() }
        super.onDestroy()
    }

    private fun startForegroundWithNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "Mi Remote Companion",
                NotificationManager.IMPORTANCE_LOW,
            )
        )
        val notification: Notification =
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Mi Remote Companion")
                .setContentText("جاهز لاستقبال أوامر الريموت عبر الشبكة")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun serve() {
        // Retry binding (e.g. port still held by a previous instance) with
        // backoff instead of dying silently; state is shown on the TV UI.
        var delayMs = 1_000L
        while (running) {
            try {
                ServerSocket(Protocol.PORT).use { server ->
                    serverSocket = server
                    state = "الخدمة تعمل وتستقبل أوامر الريموت"
                    CompanionPrefs.clearError(this)
                    delayMs = 1_000L
                    while (running) {
                        val client = runCatching { server.accept() }.getOrNull()
                            ?: break
                        thread(isDaemon = true) {
                            runCatching { handle(client) }
                                .onFailure {
                                    CompanionPrefs.recordError(
                                        this, "معالجة أمر من الريموت", it,
                                    )
                                }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!running) return
                state = "المنفذ ${Protocol.PORT} مشغول أو تعذر فتحه، إعادة محاولة…"
                CompanionPrefs.recordError(this, "فتح منفذ المرافق", e)
            }
            if (running) {
                runCatching { Thread.sleep(delayMs) }
                delayMs = minOf(delayMs * 2, 15_000L)
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), "UTF-8"))
            val requestLine = reader.readLine() ?: return
            var contentLength = 0
            var token: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                }
                if (lower.startsWith("x-token:")) {
                    token = line.substringAfter(':').trim()
                }
            }
            val body = if (contentLength > 0) {
                val chars = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(chars, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                String(chars, 0, read)
            } else ""
            val path = requestLine.split(' ').getOrNull(1).orEmpty()
            val queryToken = path.substringAfter("token=", "")
                .substringBefore('&').ifEmpty { null }
            val authorized = (token ?: queryToken) == CompanionPrefs.token(this)
            val (status, payload) = when {
                !authorized -> 401 to Protocol.errorJson("رمز إقران غير صحيح")
                path.startsWith("/status") -> 200 to statusJson()
                path.startsWith("/command") -> execute(body)
                else -> 404 to Protocol.errorJson("غير معروف")
            }
            val bytes = payload.toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 $status OK\r\nContent-Type: application/json; " +
                "charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            s.getOutputStream().apply {
                write(head.toByteArray(Charsets.UTF_8)); write(bytes); flush()
            }
        }
    }

    private fun audio(): AudioManager =
        getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun volumeExtra(): String {
        val am = audio()
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val index = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
        return Protocol.volumeJson(index, max, muted)
    }

    private fun statusJson(): String = Protocol.okJson(
        "\"app\":\"mi-remote-companion\",\"version\":\"1.0.0\"," +
            "\"accessibility\":${TypingAccessibilityService.instance != null}," +
            "\"foreground\":\"${Protocol.escape(
                TypingAccessibilityService.foregroundPackage.orEmpty()
            )}\"," + volumeExtra()
    )

    private fun execute(body: String): Pair<Int, String> {
        val command = Protocol.parseCommand(body)
            ?: return 400 to Protocol.errorJson("أمر غير صالح")
        return try {
            when (command.cmd) {
                "ping" -> 200 to statusJson()
                "type" -> {
                    val text = command.text.orEmpty()
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول «Mi Remote Companion» " +
                                "من إعدادات الشاشة أولاً"
                        )
                    if (service.typeText(text)) 200 to Protocol.okJson()
                    else 500 to Protocol.errorJson("لا يوجد حقل كتابة مركّز")
                }
                "volume_get" -> 200 to Protocol.okJson(volumeExtra())
                "volume_set" -> {
                    val am = audio()
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val index = Protocol.percentToIndex(command.percent ?: 0, max)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
                    200 to Protocol.okJson(volumeExtra())
                }
                "volume_up", "volume_down" -> {
                    val am = audio()
                    am.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        if (command.cmd == "volume_up")
                            AudioManager.ADJUST_RAISE
                        else AudioManager.ADJUST_LOWER,
                        0,
                    )
                    200 to Protocol.okJson(volumeExtra())
                }
                "mute" -> {
                    val am = audio()
                    val mute = !am.isStreamMute(AudioManager.STREAM_MUSIC)
                    am.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        if (mute) AudioManager.ADJUST_MUTE
                        else AudioManager.ADJUST_UNMUTE,
                        0,
                    )
                    200 to Protocol.okJson(volumeExtra())
                }
                "launch" -> {
                    val pkg = command.pkg.orEmpty()
                    val intent = packageManager.getLaunchIntentForPackage(pkg)
                        ?: packageManager.getLeanbackLaunchIntentForPackage(pkg)
                        ?: return 404 to Protocol.errorJson("التطبيق غير موجود")
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    200 to Protocol.okJson()
                }
                "key" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    if (service.pressKey(command.text.orEmpty()))
                        200 to Protocol.okJson()
                    else 400 to Protocol.errorJson("مفتاح غير معروف")
                }
                "swipe" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    val dx = (command.percent ?: 0) / 100f
                    if (service.swipe(dx, 0f)) 200 to Protocol.okJson()
                    else 500 to Protocol.errorJson("تعذر تنفيذ المسح")
                }
                "foreground" -> 200 to Protocol.okJson(
                    "\"foreground\":\"${Protocol.escape(
                        TypingAccessibilityService.foregroundPackage.orEmpty()
                    )}\""
                )
                else -> 400 to Protocol.errorJson("أمر غير معروف")
            }
        } catch (e: Exception) {
            500 to Protocol.errorJson(e.message ?: "خطأ")
        }
    }

    companion object {
        private const val CHANNEL_ID = "companion"
        private const val NOTIFICATION_ID = 42

        /** Human-readable service state for the TV screen. */
        @Volatile var state: String = "الخدمة لم تبدأ بعد"

        /** Returns false (and records why) instead of crashing the caller. */
        fun start(context: Context): Boolean {
            val intent = Intent(context, CompanionService::class.java)
            return runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure {
                state = "تعذر بدء خدمة المرافق"
                CompanionPrefs.recordError(context, "طلب بدء خدمة المرافق", it)
            }.isSuccess
        }
    }
}
