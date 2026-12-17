package com.xiaomi.airremote.companion

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.IBinder
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Foreground service hosting the local-network HTTP command server. */
class CompanionService : Service() {

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var nsdManager: android.net.nsd.NsdManager? = null
    private var nsdListener: android.net.nsd.NsdManager.RegistrationListener? =
        null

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
        advertiseOnLocalNetwork()
        thread(name = "companion-http", isDaemon = true) { serve() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        START_STICKY

    override fun onDestroy() {
        running = false
        runCatching { serverSocket?.close() }
        runCatching {
            nsdListener?.let { nsdManager?.unregisterService(it) }
        }
        super.onDestroy()
    }

    /**
     * Always-receiving like Send Files To TV: advertise this receiver
     * on the local network (_mi-remote._tcp) so the phone discovers
     * the TV automatically, even if its IP changed. No ADB is needed
     * per transfer; ADB is only the one-time setup.
     */
    private fun advertiseOnLocalNetwork() {
        runCatching {
            val manager = getSystemService(
                android.net.nsd.NsdManager::class.java
            ) ?: return
            nsdManager = manager
            val info = android.net.nsd.NsdServiceInfo().apply {
                serviceName = "Mi Remote Companion"
                serviceType = "_mi-remote._tcp"
                port = Protocol.PORT
            }
            val listener = object :
                android.net.nsd.NsdManager.RegistrationListener {
                override fun onServiceRegistered(
                    info: android.net.nsd.NsdServiceInfo
                ) = Unit
                override fun onRegistrationFailed(
                    info: android.net.nsd.NsdServiceInfo, error: Int
                ) = Unit
                override fun onServiceUnregistered(
                    info: android.net.nsd.NsdServiceInfo
                ) = Unit
                override fun onUnregistrationFailed(
                    info: android.net.nsd.NsdServiceInfo, error: Int
                ) = Unit
            }
            nsdListener = listener
            manager.registerService(
                info, android.net.nsd.NsdManager.PROTOCOL_DNS_SD, listener
            )
        }
    }

    /** Success notice on the TV itself when a file arrives. */
    private fun notifyFileReceived(name: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                android.widget.Toast.makeText(
                    this,
                    "استُلم ملف من الجوال: $name في Download/Mi Remote ✅",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
            runCatching {
                val manager = getSystemService(
                    android.app.NotificationManager::class.java
                ) ?: return@post
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    manager.createNotificationChannel(
                        android.app.NotificationChannel(
                            "mi_remote_files", "ملفات Mi Remote",
                            android.app.NotificationManager.IMPORTANCE_DEFAULT
                        )
                    )
                }
                val builder = if (
                    android.os.Build.VERSION.SDK_INT >= 26
                ) {
                    android.app.Notification.Builder(
                        this, "mi_remote_files"
                    )
                } else {
                    @Suppress("DEPRECATION")
                    android.app.Notification.Builder(this)
                }
                manager.notify(
                    (System.currentTimeMillis() % 100000).toInt(),
                    builder
                        .setContentTitle("استُلم ملف من الجوال ✅")
                        .setContentText("$name — Download/Mi Remote")
                        .setSmallIcon(
                            android.R.drawable.stat_sys_download_done
                        )
                        .setAutoCancel(true)
                        .build()
                )
            }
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
            s.soTimeout = 60_000
            val input = java.io.BufferedInputStream(s.getInputStream())
            // Read headers byte-wise so a binary upload body stays intact.
            val headerBytes = java.io.ByteArrayOutputStream()
            var matched = 0
            while (matched < 4) {
                val b = input.read()
                if (b < 0) return
                headerBytes.write(b)
                matched = when {
                    matched == 0 && b == '\r'.code -> 1
                    matched == 1 && b == '\n'.code -> 2
                    matched == 2 && b == '\r'.code -> 3
                    matched == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (headerBytes.size() > 16_384) return
            }
            val headerLines = headerBytes.toString("UTF-8").split("\r\n")
            val requestLine = headerLines.firstOrNull() ?: return
            val headers = headerLines.drop(1).mapNotNull { line ->
                val i = line.indexOf(':')
                if (i <= 0) null
                else line.substring(0, i).trim().lowercase() to
                    line.substring(i + 1).trim()
            }.toMap()
            val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
            val path = requestLine.split(' ').getOrNull(1).orEmpty()
            val queryToken = path.substringAfter("token=", "")
                .substringBefore('&').ifEmpty { null }
            val authorized = (headers["x-token"] ?: queryToken) ==
                CompanionPrefs.token(this)
            val (status, payload) = when {
                !authorized -> 401 to Protocol.errorJson("رمز إقران غير صحيح")
                path.startsWith("/status") -> 200 to statusJson()
                path.startsWith("/upload") -> receiveUpload(
                    input, contentLength,
                    java.net.URLDecoder.decode(
                        headers["x-file-name"].orEmpty(), "UTF-8"
                    ),
                    headers["x-overwrite"] == "1",
                    headers["content-type"] ?: "application/octet-stream"
                )
                path.startsWith("/frame") -> {
                    val body = readBody(input, contentLength)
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
                    val body = readBody(input, contentLength)
                    val (code, result) = execute(body)
                    code to Protocol.withAck(
                        result, Protocol.parseCommand(body)?.seq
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

    private fun readBody(input: java.io.InputStream, length: Long): String {
        if (length <= 0) return ""
        val bytes = ByteArray(length.toInt())
        var read = 0
        while (read < bytes.size) {
            val n = input.read(bytes, read, bytes.size - read)
            if (n < 0) break
            read += n
        }
        return String(bytes, 0, read, Charsets.UTF_8)
    }

    /** Existing received file with this name, if any (Downloads/Mi Remote). */
    private fun existingDownload(name: String): android.net.Uri? {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            val file = java.io.File(downloadDir(), name)
            return if (file.exists()) android.net.Uri.fromFile(file) else null
        }
        val collection = android.provider.MediaStore.Downloads
            .getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        contentResolver.query(
            collection,
            arrayOf(android.provider.MediaStore.MediaColumns._ID),
            "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
                "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf(name, "%Mi Remote%"), null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return android.content.ContentUris.withAppendedId(
                    collection, cursor.getLong(0)
                )
            }
        }
        return null
    }

    private fun downloadDir(): java.io.File =
        java.io.File(
            android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS
            ), "Mi Remote"
        ).apply { mkdirs() }

    /**
     * Stream an uploaded file into Downloads/Mi Remote on the TV internal
     * storage. Never overwrites an existing file unless the phone sent
     * X-Overwrite after the user confirmed.
     */
    private fun receiveUpload(
        input: java.io.InputStream, length: Long, rawName: String,
        overwrite: Boolean, mimeType: String
    ): Pair<Int, String> {
        val name = Protocol.sanitizeFileName(rawName)
        if (length <= 0) return 400 to Protocol.errorJson("الملف فارغ")
        val existing = existingDownload(name)
        if (existing != null && !overwrite) {
            return 409 to Protocol.errorJson(
                "يوجد ملف بنفس الاسم على الشاشة: $name"
            )
        }
        return try {
            val output: java.io.OutputStream
            var pendingUri: android.net.Uri? = null
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                if (existing != null) {
                    runCatching { contentResolver.delete(existing, null, null) }
                }
                val values = android.content.ContentValues().apply {
                    put(
                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                        name
                    )
                    put(
                        android.provider.MediaStore.MediaColumns.MIME_TYPE,
                        mimeType
                    )
                    put(
                        android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                        android.os.Environment.DIRECTORY_DOWNLOADS +
                            "/Mi Remote"
                    )
                    put(
                        android.provider.MediaStore.MediaColumns.IS_PENDING, 1
                    )
                }
                val uri = contentResolver.insert(
                    android.provider.MediaStore.Downloads.getContentUri(
                        android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
                    ), values
                ) ?: return 500 to Protocol.errorJson(
                    "تعذر إنشاء الملف على الشاشة"
                )
                pendingUri = uri
                output = contentResolver.openOutputStream(uri)
                    ?: return 500 to Protocol.errorJson(
                        "تعذر فتح الملف على الشاشة للكتابة"
                    )
            } else {
                output = java.io.FileOutputStream(
                    java.io.File(downloadDir(), name)
                )
            }
            var received = 0L
            output.use { out ->
                val buffer = ByteArray(64 * 1024)
                while (received < length) {
                    val n = input.read(
                        buffer, 0,
                        minOf(buffer.size.toLong(), length - received).toInt()
                    )
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    received += n
                }
            }
            if (received != length) {
                pendingUri?.let {
                    runCatching { contentResolver.delete(it, null, null) }
                }
                return 500 to Protocol.errorJson(
                    "انقطع النقل قبل اكتمال الملف؛ أعد المحاولة"
                )
            }
            pendingUri?.let { uri ->
                val done = android.content.ContentValues().apply {
                    put(
                        android.provider.MediaStore.MediaColumns.IS_PENDING, 0
                    )
                }
                runCatching { contentResolver.update(uri, done, null, null) }
            }
            notifyFileReceived(name)
            200 to Protocol.okJson(
                "\"name\":\"${Protocol.escape(name)}\",\"bytes\":$received," +
                    "\"path\":\"Download/Mi Remote/${
                        Protocol.escape(name)
                    }\""
            )
        } catch (e: Exception) {
            CompanionPrefs.recordError(this, "استقبال ملف من الجوال", e)
            500 to Protocol.errorJson(
                "تعذر حفظ الملف على الشاشة: ${e.message ?: "خطأ"}"
            )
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
                    // Precise payload "x,y" in thousandths of the
                    // screen; fall back to the old percent form.
                    val parts = command.text.orEmpty().split(",")
                    val x = parts.getOrNull(0)?.toFloatOrNull()
                        ?.div(1000f)
                        ?: (command.percent ?: 50) / 100f
                    val y = parts.getOrNull(1)?.toFloatOrNull()
                        ?.div(1000f)
                        ?: (command.text?.toFloatOrNull() ?: 50f) / 100f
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
                "click_focused" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    if (service.clickFocused()) 200 to Protocol.okJson()
                    else 500 to Protocol.errorJson(
                        "لا يوجد عنصر مركّز قابل للاختيار"
                    )
                }
                "foreground" -> 200 to Protocol.okJson(
                    "\"foreground\":\"${Protocol.escape(
                        TypingAccessibilityService.foregroundPackage.orEmpty()
                    )}\""
                )
                "file_exists" -> {
                    val name = Protocol.sanitizeFileName(
                        command.text.orEmpty()
                    )
                    200 to Protocol.okJson(
                        "\"exists\":${existingDownload(name) != null}," +
                            "\"name\":\"${Protocol.escape(name)}\""
                    )
                }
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
