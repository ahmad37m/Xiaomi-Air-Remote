package com.xiaomi.airremote.companion

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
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
        // Do NOT call startForeground() here. This service is also started
        // from the accessibility service and from BOOT_COMPLETED, where a
        // dataSync foreground service is forbidden on recent Android TV:
        // startForeground() then throws, and because startForegroundService()
        // was used the system kills the whole process -- which also unbinds
        // the accessibility service, so its toggle flips straight back off.
        // The bound accessibility service keeps this process alive anyway.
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
                path.startsWith("/frame") -> {
                    FrameStore.base64 = body.trim()
                    FrameStore.version++
                    val wasStopped = FrameStore.stopped
                    FrameStore.stopped = false
                    if (wasStopped) {
                        runCatching {
                            startActivity(
                                Intent(this, FrameActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                    200 to Protocol.okJson()
                }
                path.startsWith("/command") -> {
                    val (code, payload) = execute(body)
                    code to Protocol.withAck(
                        payload, Protocol.parseCommand(body)?.seq
                    )
                }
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

    private fun statusJson(): String {
        val storage = runCatching {
            val stat = android.os.StatFs(
                android.os.Environment.getDataDirectory().path
            )
            stat.availableBytes / (1024 * 1024)
        }.getOrDefault(-1L)
        val memory = runCatching {
            val info = android.app.ActivityManager.MemoryInfo()
            (getSystemService(Context.ACTIVITY_SERVICE)
                as android.app.ActivityManager).getMemoryInfo(info)
            info.availMem / (1024 * 1024)
        }.getOrDefault(-1L)
        val ip = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is java.net.Inet4Address }
                ?.hostAddress.orEmpty()
        }.getOrDefault("")
        val wirelessDebugging = runCatching {
            android.provider.Settings.Global.getInt(
                contentResolver, "adb_wifi_enabled", 0
            ) == 1
        }.getOrDefault(false)
        return Protocol.okJson(
            "\"app\":\"mi-remote-companion\",\"version\":\"1.0.4\"," +
                "\"model\":\"${Protocol.escape(
                    android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                )}\"," +
                "\"android\":\"${Protocol.escape(android.os.Build.VERSION.RELEASE)}\"," +
                "\"width\":${resources.displayMetrics.widthPixels}," +
                "\"height\":${resources.displayMetrics.heightPixels}," +
                "\"accessibility\":${TypingAccessibilityService.instance != null}," +
                "\"wirelessDebugging\":$wirelessDebugging," +
                "\"ip\":\"${Protocol.escape(ip)}\"," +
                "\"storageFreeMb\":$storage,\"memoryFreeMb\":$memory," +
                "\"lastError\":\"${Protocol.escape(
                    CompanionPrefs.lastError(this).orEmpty()
                )}\"," +
                "\"foreground\":\"${Protocol.escape(
                    TypingAccessibilityService.foregroundPackage.orEmpty()
                )}\"," + volumeExtra()
        )
    }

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
                "tap" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    val x = (command.percent ?: 50) / 100f
                    val y = (command.text?.toFloatOrNull() ?: 50f) / 100f
                    if (service.tapAt(x, y)) 200 to Protocol.okJson()
                    else 500 to Protocol.errorJson("تعذر تنفيذ النقر")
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
                    val keyName = command.text.orEmpty()
                    val done = if (keyName == "backspace") {
                        // percent carries the coalesced backspace count.
                        service.deleteLastChars(command.percent ?: 1)
                    } else {
                        service.pressKey(keyName)
                    }
                    if (done) 200 to Protocol.okJson()
                    else 400 to Protocol.errorJson("مفتاح غير معروف")
                }
                "swipe" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    val amount = (command.percent ?: 0) / 100f
                    val done = if (command.text == "v") {
                        service.swipe(0f, amount)
                    } else {
                        service.swipe(amount, 0f)
                    }
                    if (done) 200 to Protocol.okJson()
                    else 500 to Protocol.errorJson("تعذر تنفيذ المسح")
                }
                "screenshot" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً لعرض TV Mirror"
                        )
                    val latch = java.util.concurrent.CountDownLatch(1)
                    var image: String? = null
                    service.screenshotJpegBase64 {
                        image = it
                        latch.countDown()
                    }
                    latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
                    val frame = image
                    if (frame == null) {
                        500 to Protocol.errorJson(
                            "تعذر التقاط شاشة التلفزيون؛ قد يحجب التطبيق الحالي الالتقاط"
                        )
                    } else {
                        200 to Protocol.okJson("\"image\":\"$frame\"")
                    }
                }
                "frame_stop" -> {
                    FrameStore.stopped = true
                    200 to Protocol.okJson()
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
        /** Human-readable service state for the TV screen. */
        @Volatile var state: String = "الخدمة لم تبدأ بعد"

        /**
         * Plain started service only -- never startForegroundService(), so
         * starting it from the accessibility service or at boot can never
         * get the process (and the accessibility binding) killed.
         * Returns false (and records why) instead of crashing the caller.
         */
        fun start(context: Context): Boolean {
            val intent = Intent(context, CompanionService::class.java)
            return runCatching {
                context.startService(intent)
            }.onFailure {
                state = "تعذر بدء خدمة المرافق"
                CompanionPrefs.recordError(context, "طلب بدء خدمة المرافق", it)
            }.isSuccess
        }
    }
}
