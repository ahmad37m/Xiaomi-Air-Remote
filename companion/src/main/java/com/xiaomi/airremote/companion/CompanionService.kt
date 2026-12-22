package com.xiaomi.airremote.companion

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * Local-network HTTP command server, hosted in-process -- NOT an Android
 * started Service. A plain started service is stopped by Android's
 * background limits minutes after the companion UI closes, which looked
 * like the companion "closing automatically" and killed every advanced
 * feature; a foreground service started from accessibility/boot is
 * forbidden and gets the process killed. Hosting the server in the
 * process itself means the bound accessibility service (and the open
 * companion UI) keep it alive with no service-start restrictions.
 */
class CompanionService private constructor(private val appContext: Context) {

    private val contentResolver get() = appContext.contentResolver
    private val packageManager get() = appContext.packageManager
    private val resources get() = appContext.resources
    private fun <T> getSystemService(cls: Class<T>): T? =
        appContext.getSystemService(cls)
    private fun getSystemService(name: String): Any? =
        appContext.getSystemService(name)
    private fun startActivity(intent: Intent) =
        appContext.startActivity(intent)

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    // Bounded pool for accepted connections: no thread per socket,
    // and a flood queues/rejects instead of exhausting the TV.
    @Volatile private var connectionExecutor:
        java.util.concurrent.ThreadPoolExecutor? = null
    private var nsdManager: android.net.nsd.NsdManager? = null
    private var nsdListener: android.net.nsd.NsdManager.RegistrationListener? =
        null

    /** Idempotent: safe from app, activity and accessibility alike. */
    fun startServer() {
        synchronized(this) {
            if (running) return
            running = true
        }
        state = "جارٍ بدء خادم المرافق…"
        if (connectionExecutor == null ||
            connectionExecutor?.isShutdown == true
        ) {
            connectionExecutor =
                java.util.concurrent.ThreadPoolExecutor(
                    4, 8, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    java.util.concurrent.ArrayBlockingQueue(32),
                    { runnable ->
                        Thread(runnable, "companion-conn").apply {
                            isDaemon = true
                        }
                    },
                    java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
                )
        }
        runCatching { advertiseOnLocalNetwork() }
            .onFailure {
                CompanionPrefs.recordError(appContext, "إعلان المرافق على الشبكة", it)
            }
        thread(name = "companion-http", isDaemon = true) { serve() }
        // Bluetooth data channel alongside Wi-Fi, both together --
        // but staggered several seconds behind the Wi-Fi server.
        // Starting TLS + NSD + BLE advertising in the same moment
        // on this box gets the process killed, which unbinds the
        // accessibility service and flips its toggle off.
        thread(name = "companion-ble-start", isDaemon = true) {
            runCatching { Thread.sleep(6_000) }
            if (running) {
                runCatching { BleCompanionServer.start(appContext) }
            }
        }
    }

    fun stopServer() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching {
            nsdListener?.let { nsdManager?.unregisterService(it) }
        }
        nsdListener = null
        // BLE channel too: close the GATT server, stop advertising
        // and drop authenticated mic sessions, not just Wi-Fi.
        runCatching { BleCompanionServer.stop() }
        connectionExecutor?.shutdownNow()
        connectionExecutor = null
        state = "خدمة المرافق متوقفة"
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
                    appContext,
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
                        appContext, "mi_remote_files"
                    )
                } else {
                    @Suppress("DEPRECATION")
                    android.app.Notification.Builder(appContext)
                }
                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    appContext.checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) return@runCatching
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

    /** Notice on the TV when the phone pulls a file from it. */
    private fun notifyFileSent(name: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                android.widget.Toast.makeText(
                    appContext,
                    "أُرسل ملف إلى الجوال: $name ✅",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun serve() {
        // Retry binding (e.g. port still held by a previous instance) with
        // backoff instead of dying silently; state is shown on the TV UI.
        var delayMs = 1_000L
        while (running) {
            try {
                SecureChannel.serverSocket(appContext, Protocol.PORT)
                    .use { server ->
                    serverSocket = server
                    state = "الخدمة تعمل وتستقبل أوامر الريموت"
                    CompanionPrefs.clearError(appContext)
                    delayMs = 1_000L
                    while (running) {
                        val client = runCatching { server.accept() }.getOrNull()
                            ?: break
                        val executor = connectionExecutor
                        try {
                            if (executor == null) {
                                runCatching { client.close() }
                            } else {
                                executor.execute {
                                    runCatching { handle(client) }
                                        .onFailure {
                                            CompanionPrefs.recordError(
                                                appContext,
                                                "معالجة أمر من الريموت", it,
                                            )
                                        }
                                }
                            }
                        } catch (
                            _: java.util.concurrent.RejectedExecutionException
                        ) {
                            // Pool + queue full: refuse the extra
                            // connection instead of spawning a thread.
                            runCatching { client.close() }
                        }
                    }
                }
            } catch (e: Throwable) {
                // Throwable, not just Exception: a linkage or keystore
                // Error on this thread used to kill the whole process
                // (accessibility binding included) with no record.
                if (!running) return
                state = "المنفذ ${Protocol.PORT} مشغول أو تعذر فتحه، إعادة محاولة…"
                CompanionPrefs.recordError(appContext, "فتح منفذ المرافق", e)
            }
            if (running) {
                runCatching { Thread.sleep(delayMs) }
                delayMs = minOf(delayMs * 2, 15_000L)
            }
        }
    }

    private fun respond(socket: Socket, status: Int, payload: String) {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status OK\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(head.toByteArray(Charsets.UTF_8))
            write(bytes); flush()
        }
    }

    private fun handle(socket: Socket) {
        socket.use { raw ->
            // Mutual TLS only: a plain-HTTP probe (discovery scan,
            // old app version) fails the handshake and is dropped
            // silently, without an auth-failure record.
            val s = raw as? SSLSocket ?: return
            s.soTimeout = 15_000
            try {
                s.startHandshake()
            } catch (error: Exception) {
                return
            }
            val peerFingerprint = SecureChannel.peerFingerprint(s)
            val address = s.inetAddress?.hostAddress ?: "?"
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
            val target = requestLine.split(' ').getOrNull(1).orEmpty()
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")
                .split('&').mapNotNull { pair ->
                    val i = pair.indexOf('=')
                    if (i <= 0) null
                    else pair.substring(0, i) to runCatching {
                        java.net.URLDecoder.decode(
                            pair.substring(i + 1), "UTF-8"
                        )
                    }.getOrDefault("")
                }.toMap()
            val now = System.currentTimeMillis()
            if (!rateLimiter.allow(address, now)) {
                respond(s, 429, Protocol.errorJson("طلبات كثيرة؛ انتظر قليلاً"))
                return
            }
            if (path == "/pair") {
                // The only place the token is ever sent: inside TLS,
                // only while the pairing window is open AND the
                // caller presents the short confirmation code shown
                // on the TV screen (typed on the phone), so the
                // first LAN device to reach /pair cannot take over
                // pairing. Code via ?code=XXXXXX or X-Pair-Code
                // header. The phone certificate fingerprint is
                // pinned at this moment.
                if (peerFingerprint == null ||
                    !CompanionPrefs.pairingWindowOpen(appContext) ||
                    !pairRateLimiter.allow(address, now) ||
                    authLockedOut(address)
                ) {
                    recordAuthFailure(address)
                    respond(
                        s, 403, Protocol.errorJson(
                            "افتح تطبيق المرافق على الشاشة أولاً للإقران"
                        )
                    )
                    return
                }
                val presentedCode = query["code"]
                    ?: headers["x-pair-code"]
                when (CompanionPrefs.verifyPairCode(
                    appContext, presentedCode
                )) {
                    CompanionPrefs.PairCodeResult.OK -> {
                        SecureChannel.pinClient(
                            appContext, peerFingerprint
                        )
                        CompanionPrefs.markPaired(appContext)
                        SecureChannel.audit(
                            appContext, address, "pair", ""
                        )
                        respond(
                            s, 200,
                            "{\"ok\":true,\"token\":\"" +
                                CompanionPrefs.token(appContext) + "\"}"
                        )
                    }
                    CompanionPrefs.PairCodeResult.REQUIRED ->
                        // No code yet: tell the phone to ask the user
                        // for the code on the TV. Not an auth failure
                        // and burns no attempt.
                        respond(
                            s, 403,
                            "{\"ok\":false,\"error\":\"code_required\"," +
                                "\"code_required\":true,\"message\":\"" +
                                Protocol.escape(
                                    "أدخل رمز الاقتران الظاهر على الشاشة"
                                ) + "\"}"
                        )
                    CompanionPrefs.PairCodeResult.WRONG -> {
                        recordAuthFailure(address)
                        SecureChannel.audit(
                            appContext, address, "pair_wrong_code", ""
                        )
                        respond(
                            s, 403,
                            "{\"ok\":false,\"error\":\"wrong_code\"," +
                                "\"code_required\":true," +
                                "\"attemptsRemaining\":" +
                                CompanionPrefs.pairAttemptsRemaining(
                                    appContext
                                ) + ",\"message\":\"" +
                                Protocol.escape(
                                    "رمز الاقتران غير صحيح؛ " +
                                        "تحقق من الرمز على الشاشة"
                                ) + "\"}"
                        )
                    }
                    CompanionPrefs.PairCodeResult.LOCKED,
                    CompanionPrefs.PairCodeResult.CLOSED -> {
                        recordAuthFailure(address)
                        SecureChannel.audit(
                            appContext, address, "pair_locked", ""
                        )
                        respond(
                            s, 403,
                            "{\"ok\":false,\"error\":\"pairing_locked\"," +
                                "\"message\":\"" +
                                Protocol.escape(
                                    "أُغلق الاقتران لكثرة المحاولات؛ " +
                                        "افتح تطبيق المرافق على الشاشة " +
                                        "لرمز جديد"
                                ) + "\"}"
                        )
                    }
                }
                return
            }
            if (authLockedOut(address)) {
                respond(
                    s, 429,
                    Protocol.errorJson("محاولات فاشلة كثيرة؛ انتظر قليلاً")
                )
                return
            }
            // Mutual authentication, step 1: pinned phone certificate.
            val pinned = SecureChannel.pinnedClientFingerprint(appContext)
            if (peerFingerprint == null ||
                (pinned != null && pinned != peerFingerprint)
            ) {
                recordAuthFailure(address)
                respond(
                    s, 403,
                    Protocol.errorJson("شهادة الجوال غير مقترنة بهذه الشاشة")
                )
                return
            }
            // Command/frame bodies are read (bounded) before auth
            // because the signature covers their hash. Upload and
            // mic bodies are only consumed after auth succeeds.
            var bodyBytes = ByteArray(0)
            if (path == "/command" || path == "/frame") {
                bodyBytes = readBodyBytes(input, contentLength) ?: run {
                    respond(s, 413, Protocol.errorJson("الطلب كبير جداً"))
                    return
                }
            }
            val fileName = java.net.URLDecoder.decode(
                headers["x-file-name"].orEmpty(), "UTF-8"
            )
            // Mutual authentication, step 2: nonce + HMAC signature.
            // The token itself is never accepted on the wire.
            // Resume parameters, when present, are bound into the
            // signature (v2 material); a legacy request without
            // them keeps signing the bare file name exactly as
            // before, so older phone builds keep working.
            val offsetHeader = headers["x-offset"]?.toLongOrNull()
            val totalHeader = headers["x-file-size"]?.toLongOrNull()
            val shaHeader = headers["x-file-sha256"]?.lowercase()
            val material = when {
                path == "/command" || path == "/frame" ->
                    HmacAuth.bodyHash(bodyBytes)
                path == "/upload" && offsetHeader != null &&
                    totalHeader != null && shaHeader != null ->
                    TransferResume.uploadMaterial(
                        fileName, offsetHeader, totalHeader, shaHeader
                    )
                path == "/upload-status" && totalHeader != null &&
                    shaHeader != null ->
                    TransferResume.uploadStatusMaterial(
                        fileName, totalHeader, shaHeader
                    )
                path == "/download" && offsetHeader != null ->
                    TransferResume.downloadMaterial(
                        fileName, offsetHeader
                    )
                path == "/upload" || path == "/download" ||
                    path == "/update-apk" -> fileName
                // /status, /mic, /frame-stream, /mirror-stream:
                // body-less or streaming, signed over empty material.
                else -> HmacAuth.EMPTY_BODY_HASH
            }
            val nonce = headers["x-nonce"].orEmpty()
            val expectedSig = HmacAuth.requestSignature(
                CompanionPrefs.token(appContext), nonce, path, material
            )
            if (nonce.isBlank() ||
                !HmacAuth.verify(expectedSig, headers["x-sig"])
            ) {
                recordAuthFailure(address)
                respond(s, 401, Protocol.errorJson("توقيع طلب غير صحيح"))
                return
            }
            if (!replayGuard.checkAndRecord(nonce, now)) {
                respond(s, 401, Protocol.errorJson("طلب مكرر مرفوض"))
                return
            }
            if (pinned == null) {
                // One-time migration: a phone that already holds the
                // token from the pre-TLS version pins its certificate
                // on its first validly signed request. After unpair
                // pinRequired blocks this; pairing is the only way.
                if (SecureChannel.pinRequired(appContext)) {
                    respond(
                        s, 403, Protocol.errorJson(
                            "افتح تطبيق المرافق على الشاشة أولاً للإقران التلقائي"
                        )
                    )
                    return
                }
                SecureChannel.pinClient(appContext, peerFingerprint)
            }
            authFailures.remove(address)
            s.soTimeout = 60_000
            if (path == "/mic") {
                WifiLockGuard.withLock(appContext) {
                    playMicStream(input)
                }
                return
            }
            if (path == "/download") {
                SecureChannel.audit(
                    appContext, address, "download",
                    Protocol.sanitizeFileName(fileName)
                )
                WifiLockGuard.withLock(appContext) {
                    streamDownload(s, fileName, offsetHeader)
                }
                return
            }
            if (path == "/frame-stream") {
                receiveFrameStream(input)
                return
            }
            if (path == "/mirror-stream") {
                streamMirror(s)
                return
            }
            val (status, payload) = when (path) {
                "/status" -> 200 to statusJson()
                "/update-apk" -> receiveSelfUpdate(
                    input, contentLength
                ).also { result ->
                    SecureChannel.audit(
                        appContext, address, "self_update",
                        "bytes=$contentLength status=${result.first}"
                    )
                }
                "/upload-status" -> uploadStatus(
                    fileName, totalHeader, shaHeader
                )
                "/upload" -> WifiLockGuard.withLock(appContext) {
                    receiveUpload(
                        input, contentLength, fileName,
                        headers["x-overwrite"] == "1",
                        headers["content-type"]
                            ?: "application/octet-stream",
                        offsetHeader, totalHeader, shaHeader
                    )
                }.also { result ->
                    SecureChannel.audit(
                        appContext, address, "upload",
                        "${Protocol.sanitizeFileName(fileName)} " +
                            "bytes=$contentLength status=${result.first}"
                    )
                }
                "/frame" -> {
                    FrameStore.base64 =
                        bodyBytes.toString(Charsets.UTF_8).trim()
                    FrameStore.jpeg = null
                    FrameStore.version++
                    holdFrameWifiLock()
                    val wasStopped = FrameStore.stopped
                    FrameStore.stopped = false
                    if (wasStopped) {
                        runCatching {
                            startActivity(
                                Intent(appContext, FrameActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                    200 to Protocol.okJson()
                }
                "/command" -> {
                    val body = bodyBytes.toString(Charsets.UTF_8)
                    val command = Protocol.parseCommand(body)
                    when {
                        command == null ->
                            400 to Protocol.errorJson("أمر غير صالح")
                        command.id.isNullOrBlank() ->
                            400 to Protocol.errorJson("أمر بلا معرّف")
                        !HmacAuth.isTimestampFresh(command.ts, now) ->
                            400 to Protocol.errorJson(
                                "وقت الأمر خارج النافذة المسموحة"
                            )
                        else -> {
                            val result = commandDedupe.execute(
                                command.id, now
                            ) {
                                val executed = execute(body)
                                auditSensitive(
                                    appContext, address, command,
                                    executed.first
                                )
                                executed
                            }
                            result.first to Protocol.withAck(
                                result.second, command.seq
                            )
                        }
                    }
                }
                else -> 404 to Protocol.errorJson("غير معروف")
            }
            respond(s, status, payload)
        }
    }

    // Per-address failed-auth lockout: even a strong token gets no
    // unlimited guessing oracle on the LAN.
    private val authFailures = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    private fun authLockedOut(host: String?): Boolean {
        val (count, until) = authFailures[host ?: "?"] ?: return false
        return count >= 10 && System.currentTimeMillis() < until
    }
    private fun recordAuthFailure(host: String?) {
        val key = host ?: "?"
        val now = System.currentTimeMillis()
        val (count, _) = authFailures[key] ?: (0 to 0L)
        val next = count + 1
        authFailures[key] = next to
            if (next >= 10) now + 5 * 60_000L else 0L
    }

    /**
     * Raw command/frame body bytes (the HMAC covers exactly these),
     * or null when the declared length exceeds the cap: an unbounded
     * Content-Length must not OOM the companion (frames are the
     * largest legit body).
     */
    private fun readBodyBytes(
        input: java.io.InputStream, length: Long
    ): ByteArray? {
        if (length < 0 || length > 8L * 1024 * 1024) return null
        val bytes = ByteArray(length.toInt())
        var read = 0
        while (read < bytes.size) {
            val n = input.read(bytes, read, bytes.size - read)
            if (n < 0) break
            read += n
        }
        return bytes.copyOf(read)
    }

    /**
     * Self-update over Wi-Fi: the paired phone sends the new companion
     * APK on the authenticated channel; the companion verifies it is
     * its own package signed with its own certificate, then hands it
     * to the system installer on the TV. No wireless debugging, no
     * manual file transfer. The user confirms once on the TV screen.
     */
    private fun receiveSelfUpdate(
        input: java.io.InputStream, length: Long
    ): Pair<Int, String> {
        if (length <= 0 || length > 64L * 1024 * 1024) {
            return 413 to Protocol.errorJson("ملف التحديث غير صالح الحجم")
        }
        val dir = java.io.File(appContext.cacheDir, "update").apply { mkdirs() }
        val file = java.io.File(dir, "companion-update.apk")
        var received = 0L
        try {
            java.io.FileOutputStream(file).use { out ->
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
        } catch (e: Exception) {
            file.delete()
            return 500 to Protocol.errorJson("انقطع نقل التحديث؛ أعد المحاولة")
        }
        if (received != length) {
            file.delete()
            return 500 to Protocol.errorJson("انقطع نقل التحديث؛ أعد المحاولة")
        }
        val pm = packageManager
        val archive = runCatching {
            pm.getPackageArchiveInfo(
                file.absolutePath,
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            )
        }.getOrNull()
        if (archive == null || archive.packageName != appContext.packageName) {
            file.delete()
            return 400 to Protocol.errorJson("ملف التحديث ليس للمرافق")
        }
        fun fingerprints(info: android.content.pm.SigningInfo?): Set<String> {
            val signers = info?.apkContentsSigners?.toList().orEmpty()
                .ifEmpty { info?.signingCertificateHistory?.toList().orEmpty() }
            return signers.map { cert ->
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(cert.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            }.toSet()
        }
        val own = runCatching {
            pm.getPackageInfo(
                appContext.packageName,
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            ).signingInfo
        }.getOrNull()
        val ownPrints = fingerprints(own)
        if (ownPrints.isEmpty() ||
            fingerprints(archive.signingInfo).intersect(ownPrints).isEmpty()
        ) {
            file.delete()
            return 400 to Protocol.errorJson("توقيع التحديث لا يطابق المرافق")
        }
        return try {
            val installer = pm.packageInstaller
            val params = android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL
            ).apply { setAppPackageName(appContext.packageName) }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("companion-update", 0, file.length())
                    .use { out ->
                        java.io.FileInputStream(file).use { it.copyTo(out) }
                        session.fsync(out)
                    }
                val intent = Intent(
                    appContext, InstallResultReceiver::class.java
                ).setAction(InstallResultReceiver.ACTION)
                val pending = android.app.PendingIntent.getBroadcast(
                    appContext, sessionId, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                        android.app.PendingIntent.FLAG_MUTABLE
                )
                session.commit(pending.intentSender)
            }
            200 to Protocol.okJson()
        } catch (e: Exception) {
            CompanionPrefs.recordError(appContext, "تحديث المرافق", e)
            500 to Protocol.errorJson(
                "تعذر بدء تثبيت التحديث على الشاشة: " +
                    (e.message ?: "خطأ غير معروف")
            )
        }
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

    // One upload at a time: two retries of the same file must
    // never append to the same partial concurrently.
    private val uploadLock = Any()

    /** Private partials, never visible in Downloads until complete. */
    private fun partialDir(): java.io.File =
        java.io.File(appContext.filesDir, "partial-uploads")
            .apply { mkdirs() }

    private fun partialFile(
        name: String, total: Long, sha256: String
    ): java.io.File = java.io.File(
        partialDir(),
        TransferResume.partialKey(name, total, sha256) + ".part"
    )

    private fun cleanupStalePartials() {
        val now = System.currentTimeMillis()
        runCatching {
            partialDir().listFiles()?.forEach { file ->
                if (TransferResume.isStalePartial(
                        file.lastModified(), now
                    )
                ) runCatching { file.delete() }
            }
        }
    }

    /**
     * How many bytes of this exact file (name+size+SHA-256) are
     * already held in the private partial, so the phone streams
     * only the remainder. A partial longer than the declared total
     * cannot belong to this file and is discarded.
     */
    private fun uploadStatus(
        rawName: String, total: Long?, sha256: String?
    ): Pair<Int, String> {
        val name = Protocol.sanitizeFileName(rawName)
        if (total == null || total <= 0 ||
            total > Protocol.MAX_UPLOAD_BYTES ||
            !TransferResume.isSha256Hex(sha256)
        ) {
            return 400 to Protocol.errorJson("بيانات ملف غير صالحة")
        }
        cleanupStalePartials()
        val partial = partialFile(name, total, sha256!!)
        val held = if (partial.isFile) partial.length() else 0L
        val offset = TransferResume.resumeOffset(held, total)
        if (offset != held) runCatching { partial.delete() }
        return 200 to Protocol.okJson(
            "\"offset\":$offset,\"bytes\":$offset," +
                "\"exists\":${existingDownload(name) != null}," +
                "\"sha256\":\"$sha256\""
        )
    }

    /**
     * Receive one upload chunk into the private partial and, once
     * the assembled file matches the declared size and SHA-256,
     * publish it into Downloads/Mi Remote. An interrupted chunk
     * keeps its partial for resume; an existing file is replaced
     * only at publish time, never before, so it cannot be
     * corrupted by a dropped transfer. Legacy requests (no resume
     * headers) are a single chunk from offset 0, size-checked and
     * published the same safe way.
     */
    private fun receiveUpload(
        input: java.io.InputStream, length: Long, rawName: String,
        overwrite: Boolean, mimeType: String,
        offset: Long? = null, total: Long? = null,
        sha256: String? = null
    ): Pair<Int, String> = synchronized(uploadLock) {
        val name = Protocol.sanitizeFileName(rawName)
        val effectiveTotal = total ?: length
        val effectiveOffset = offset ?: 0L
        if (effectiveTotal <= 0) {
            return@synchronized 400 to Protocol.errorJson("الملف فارغ")
        }
        // Hard cap, rejected before writing anything: an unbounded
        // Content-Length must not fill the TV storage.
        if (effectiveTotal > Protocol.MAX_UPLOAD_BYTES) {
            return@synchronized 413 to Protocol.errorJson(
                "الملف أكبر من الحد الأقصى " +
                    "(${Protocol.MAX_UPLOAD_BYTES / (1024 * 1024)} ميغابايت)"
            )
        }
        if (sha256 != null && !TransferResume.isSha256Hex(sha256)) {
            return@synchronized 400 to
                Protocol.errorJson("بصمة ملف غير صالحة")
        }
        if (!TransferResume.isCoherentChunk(
                effectiveOffset, effectiveTotal, length
            )
        ) {
            return@synchronized 400 to
                Protocol.errorJson("طلب نقل غير متسق؛ أعد المحاولة")
        }
        val freeBytes = runCatching {
            android.os.StatFs(
                android.os.Environment.getDataDirectory().path
            ).availableBytes
        }.getOrDefault(Long.MAX_VALUE)
        // Keep a reserve so an upload cannot wedge the TV at 0
        // free. Only the remainder needs new space; the partial
        // already on disk is counted in used space.
        if (length > freeBytes - 256L * 1024 * 1024) {
            return@synchronized 507 to Protocol.errorJson(
                "مساحة الشاشة غير كافية لهذا الملف"
            )
        }
        cleanupStalePartials()
        // Legacy uploads have no declared hash: key the partial by
        // name+total and never resume onto it (offset is 0).
        val keySha = sha256 ?: HmacAuth.sha256Hex(
            "legacy\n$name\n$effectiveTotal".toByteArray(Charsets.UTF_8)
        )
        val partial = partialFile(name, effectiveTotal, keySha)
        val held = if (partial.isFile) partial.length() else 0L
        if (effectiveOffset > held) {
            // The phone believes we hold bytes we do not: make it
            // re-ask /upload-status and resume from the truth.
            return@synchronized 409 to Protocol.errorJson(
                "انقطع النقل؛ أعد المحاولة للاستئناف من حيث توقف"
            )
        }
        var received = 0L
        try {
            java.io.RandomAccessFile(partial, "rw").use { file ->
                file.setLength(effectiveOffset)
                file.seek(effectiveOffset)
                val buffer = ByteArray(64 * 1024)
                while (received < length) {
                    val n = input.read(
                        buffer, 0,
                        minOf(buffer.size.toLong(), length - received)
                            .toInt()
                    )
                    if (n < 0) break
                    file.write(buffer, 0, n)
                    received += n
                }
                file.channel.force(false)
            }
        } catch (e: Exception) {
            // Keep whatever arrived: the next attempt resumes.
            CompanionPrefs.recordError(
                appContext, "استقبال ملف من الجوال", e
            )
            return@synchronized 500 to Protocol.errorJson(
                "انقطع النقل قبل اكتمال الملف؛ أعد المحاولة " +
                    "وسيُستأنف من حيث توقف"
            )
        }
        if (received != length) {
            return@synchronized 500 to Protocol.errorJson(
                "انقطع النقل قبل اكتمال الملف؛ أعد المحاولة " +
                    "وسيُستأنف من حيث توقف"
            )
        }
        val assembledSha = runCatching {
            java.io.FileInputStream(partial).use {
                TransferResume.sha256Hex(it)
            }
        }.getOrNull()
        if (sha256 != null && !TransferResume.isComplete(
                partial.length(), effectiveTotal, assembledSha, sha256
            )
        ) {
            // Corrupt assembly: never resume onto these bytes.
            runCatching { partial.delete() }
            return@synchronized 422 to Protocol.errorJson(
                "لم تتطابق بصمة الملف؛ أعد النقل من البداية"
            )
        }
        if (partial.length() != effectiveTotal) {
            return@synchronized 500 to Protocol.errorJson(
                "انقطع النقل قبل اكتمال الملف؛ أعد المحاولة"
            )
        }
        val existing = existingDownload(name)
        if (existing != null && !overwrite) {
            // Complete partial is kept: confirming overwrite later
            // publishes instantly with a zero-byte resume chunk.
            return@synchronized 409 to Protocol.errorJson(
                "يوجد ملف بنفس الاسم على الشاشة: $name"
            )
        }
        val published = publishPartial(partial, name, mimeType, existing)
        if (!published) {
            return@synchronized 500 to Protocol.errorJson(
                "تعذر حفظ الملف على الشاشة؛ أعد المحاولة " +
                    "وسيُستأنف من حيث توقف"
            )
        }
        runCatching { partial.delete() }
        notifyFileReceived(name)
        200 to Protocol.okJson(
            "\"name\":\"${Protocol.escape(name)}\"," +
                "\"bytes\":$effectiveTotal," +
                "\"sha256\":\"${assembledSha.orEmpty()}\"," +
                "\"resumedFrom\":$effectiveOffset," +
                "\"path\":\"Download/Mi Remote/" +
                "${Protocol.escape(name)}\""
        )
    }

    /**
     * Move a verified partial into Downloads/Mi Remote. The new
     * content lands under a temporary name first and the existing
     * file is removed only once the copy is complete, so a failure
     * here leaves the previous file intact.
     */
    private fun publishPartial(
        partial: java.io.File, name: String, mimeType: String,
        existing: android.net.Uri?
    ): Boolean = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val tmpName = name + ".mi-remote-" +
                (System.currentTimeMillis() % 1_000_000) + ".tmp"
            val values = android.content.ContentValues().apply {
                put(
                    android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                    tmpName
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
            ) ?: return@runCatching false
            try {
                val output = contentResolver.openOutputStream(uri)
                    ?: return@runCatching false.also {
                        runCatching {
                            contentResolver.delete(uri, null, null)
                        }
                    }
                output.use { out ->
                    java.io.FileInputStream(partial).use { input ->
                        input.copyTo(out, 64 * 1024)
                    }
                    out.flush()
                }
                if (existing != null) {
                    runCatching {
                        contentResolver.delete(existing, null, null)
                    }
                }
                val done = android.content.ContentValues().apply {
                    put(
                        android.provider.MediaStore.MediaColumns
                            .DISPLAY_NAME, name
                    )
                    put(
                        android.provider.MediaStore.MediaColumns
                            .IS_PENDING, 0
                    )
                }
                contentResolver.update(uri, done, null, null) > 0
            } catch (e: Exception) {
                runCatching { contentResolver.delete(uri, null, null) }
                false
            }
        } else {
            val dir = downloadDir()
            val tmp = java.io.File(
                dir, name + ".mi-remote-" +
                    (System.currentTimeMillis() % 1_000_000) + ".tmp"
            )
            java.io.FileOutputStream(tmp).use { out ->
                java.io.FileInputStream(partial).use { it.copyTo(out) }
                out.flush()
                runCatching { out.channel.force(false) }
            }
            val target = java.io.File(dir, name)
            if (target.exists()) target.delete()
            if (tmp.renameTo(target)) {
                true
            } else {
                runCatching { tmp.delete() }
                false
            }
        }
    }.getOrDefault(false)

    private data class DownloadEntry(
        val name: String, val size: Long, val mime: String,
        val uri: android.net.Uri?
    )

    /** Files the phone can pull: Download and Download/Mi Remote. */
    private fun downloadEntries(): List<DownloadEntry> {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            val dirs = listOf(
                downloadDir(),
                android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                )
            )
            return dirs.flatMap { dir ->
                dir.listFiles()?.filter { it.isFile }?.map { file ->
                    DownloadEntry(
                        file.name, file.length(),
                        "application/octet-stream",
                        android.net.Uri.fromFile(file)
                    )
                }.orEmpty()
            }.distinctBy { it.name }.sortedBy { it.name.lowercase() }
        }
        val collection = android.provider.MediaStore.Downloads
            .getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val entries = mutableListOf<DownloadEntry>()
        contentResolver.query(
            collection,
            arrayOf(
                android.provider.MediaStore.MediaColumns._ID,
                android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                android.provider.MediaStore.MediaColumns.SIZE,
                android.provider.MediaStore.MediaColumns.MIME_TYPE,
                android.provider.MediaStore.MediaColumns.RELATIVE_PATH
            ),
            "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf("%Download%"), null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val rel = cursor.getString(4).orEmpty()
                if (rel != "Download/" && rel != "Download/Mi Remote/" &&
                    rel != "Download/Mi Remote"
                ) continue
                val name = cursor.getString(1) ?: continue
                entries += DownloadEntry(
                    name,
                    if (cursor.isNull(2)) 0L else cursor.getLong(2),
                    cursor.getString(3) ?: "application/octet-stream",
                    android.content.ContentUris.withAppendedId(
                        collection, cursor.getLong(0)
                    )
                )
            }
        }
        return entries.distinctBy { it.name }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * TV -> phone: stream one stored file back to the remote app.
     * With an offset (resumable client) only the remainder is sent
     * and the total size + SHA-256 ride in headers so the phone can
     * verify the assembled file before publishing it. Without an
     * offset the legacy whole-file response is unchanged.
     */
    private fun streamDownload(
        socket: Socket, rawName: String, offset: Long? = null
    ) {
        val name = Protocol.sanitizeFileName(rawName)
        val entry = downloadEntries().firstOrNull { it.name == name }
        val out = socket.getOutputStream()
        fun fail(status: Int, message: String, extra: String = "") {
            val body = Protocol.errorJson(message)
                .toByteArray(Charsets.UTF_8)
            out.write(
                ("HTTP/1.1 $status OK\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    extra +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n")
                    .toByteArray(Charsets.UTF_8)
            )
            out.write(body); out.flush()
        }
        if (entry?.uri == null) {
            fail(404, "الملف غير موجود على الشاشة: $name")
            return
        }
        // For a resumable client, hash first so the headers carry
        // the true total + fingerprint of what will be assembled.
        var total = entry.size
        var sha256: String? = null
        if (offset != null) {
            val counted = runCatching {
                contentResolver.openInputStream(entry.uri)?.use { input ->
                    val digest = java.security.MessageDigest
                        .getInstance("SHA-256")
                    var bytes = 0L
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        bytes += n
                    }
                    bytes to digest.digest()
                        .joinToString("") { "%02x".format(it) }
                }
            }.getOrNull()
            if (counted == null) {
                fail(500, "تعذر قراءة الملف من الشاشة: $name")
                return
            }
            total = counted.first
            sha256 = counted.second
            if (offset < 0 || offset > total) {
                fail(
                    416, "تغيّر الملف على الشاشة",
                    "X-Total-Size: $total\r\n" +
                        "X-File-Sha256: $sha256\r\n"
                )
                return
            }
        }
        val from = offset ?: 0L
        val input = contentResolver.openInputStream(entry.uri)
        if (input == null) {
            fail(500, "تعذر قراءة الملف من الشاشة: $name")
            return
        }
        val encoded = java.net.URLEncoder.encode(name, "UTF-8")
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: ${entry.mime}\r\n" +
                "X-File-Name: $encoded\r\n" +
                "X-Offset: $from\r\n" +
                "X-Total-Size: $total\r\n" +
                (sha256?.let { "X-File-Sha256: $it\r\n" } ?: "") +
                "Content-Length: ${total - from}\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
        )
        input.use { stream ->
            if (from > 0 && !TransferResume.skipFully(stream, from)) {
                return
            }
            val buffer = ByteArray(64 * 1024)
            var left = total - from
            while (left > 0) {
                val n = stream.read(
                    buffer, 0, minOf(buffer.size.toLong(), left).toInt()
                )
                if (n < 0) break
                out.write(buffer, 0, n)
                left -= n
            }
        }
        out.flush()
        notifyFileSent(name)
    }

    // Wi-Fi lock held while legacy /frame posts are arriving;
    // released by frame_stop or after inactivity, never leaked.
    @Volatile private var frameWifiLock: WifiLockGuard.Handle? = null
    @Volatile private var lastFrameAtMs = 0L

    private fun holdFrameWifiLock() {
        lastFrameAtMs = System.currentTimeMillis()
        if (frameWifiLock == null) {
            frameWifiLock = WifiLockGuard.acquire(appContext)
            scheduleFrameWifiLockCheck()
        }
    }

    private fun scheduleFrameWifiLockCheck() {
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({
                if (frameWifiLock == null) return@postDelayed
                if (System.currentTimeMillis() - lastFrameAtMs >
                    15_000
                ) {
                    releaseFrameWifiLock()
                } else {
                    scheduleFrameWifiLockCheck()
                }
            }, 16_000)
    }

    private fun releaseFrameWifiLock() {
        runCatching { frameWifiLock?.release() }
        frameWifiLock = null
    }

    /**
     * Persistent phone -> TV frame stream: length-prefixed raw
     * JPEG over one signed TLS connection (no per-frame handshake
     * or base64). Ends when the phone closes the socket; the
     * legacy /frame posts remain as fallback.
     */
    private fun receiveFrameStream(input: java.io.InputStream) {
        WifiLockGuard.withLock(appContext) {
            try {
                while (true) {
                    val frame = TransferResume.readFrame(input)
                        ?: break
                    FrameStore.jpeg = frame
                    FrameStore.base64 = null
                    FrameStore.version++
                    val wasStopped = FrameStore.stopped
                    FrameStore.stopped = false
                    if (wasStopped) {
                        runCatching {
                            startActivity(
                                Intent(
                                    appContext,
                                    FrameActivity::class.java
                                ).addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK
                                )
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                // Timeout / dropped connection ends the stream.
            } finally {
                FrameStore.stopped = true
            }
        }
    }

    /**
     * Persistent TV -> phone mirror: push raw JPEG screenshots as
     * fast as accessibility capture allows over one signed TLS
     * connection. The phone closing the socket ends the stream;
     * the per-frame "screenshot" command remains as fallback.
     */
    private fun streamMirror(socket: Socket) {
        val service = TypingAccessibilityService.instance ?: return
        WifiLockGuard.withLock(appContext) {
            val out = socket.getOutputStream()
            var failures = 0
            while (true) {
                val latch = java.util.concurrent.CountDownLatch(1)
                var image: ByteArray? = null
                service.screenshotJpegBytes {
                    image = it
                    latch.countDown()
                }
                latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
                val frame = image
                if (frame == null) {
                    if (++failures > 5) break
                    Thread.sleep(300)
                    continue
                }
                failures = 0
                try {
                    TransferResume.writeFrame(out, frame)
                } catch (e: Exception) {
                    break
                }
                Thread.sleep(80)
            }
        }
    }

    /** Phone microphone live on the TV speakers (PCM16 mono 16 kHz). */
    private fun playMicStream(input: java.io.InputStream) {
        val rate = 16_000
        val minBuffer = android.media.AudioTrack.getMinBufferSize(
            rate,
            android.media.AudioFormat.CHANNEL_OUT_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        )
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(
                        android.media.AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(
                        android.media.AudioAttributes.CONTENT_TYPE_SPEECH
                    )
                    .build()
            )
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(
                        android.media.AudioFormat.ENCODING_PCM_16BIT
                    )
                    .setChannelMask(
                        android.media.AudioFormat.CHANNEL_OUT_MONO
                    )
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer, 16_384))
            .build()
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                android.widget.Toast.makeText(
                    appContext, "ميكروفون الجوال يعمل على الشاشة 🎙",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
        try {
            track.play()
            val buffer = ByteArray(4096)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) track.write(buffer, 0, n)
            }
        } catch (e: Exception) {
            CompanionPrefs.recordError(appContext, "تشغيل ميكروفون الجوال", e)
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    /**
     * Packages with an enabled accessibility service right now,
     * read from the secure setting (readable without permission).
     * Maintenance must never stop these apps: killing one switches
     * its accessibility service off (MONET, TVSERVICE on this box).
     */
    private fun enabledAccessibilityPackages(): Set<String> =
        runCatching {
            android.provider.Settings.Secure.getString(
                contentResolver,
                android.provider.Settings.Secure
                    .ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
                .split(':')
                .map { it.trim().substringBefore('/') }
                .filter { it.isNotEmpty() && it != "null" }
                .toSet()
        }.getOrDefault(emptySet())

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
        // The phone remembers this while the TV is awake so it can
        // wake the box later (Wake-on-LAN) when it stops answering.
        val mac = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .firstOrNull { iface ->
                    iface.isUp && !iface.isLoopback &&
                        iface.inetAddresses.toList().any {
                            !it.isLoopbackAddress &&
                                it is java.net.Inet4Address
                        } &&
                        (iface.hardwareAddress?.size ?: 0) == 6
                }
                ?.hardwareAddress
                ?.joinToString(":") { "%02X".format(it) }
                .orEmpty()
        }.getOrDefault("")
        return Protocol.okJson(
            "\"app\":\"mi-remote-companion\",\"version\":\"" +
                Protocol.escape(companionVersion()) + "\"," +
                "\"model\":\"${Protocol.escape(
                    android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                )}\"," +
                "\"android\":\"${Protocol.escape(android.os.Build.VERSION.RELEASE)}\"," +
                "\"width\":${resources.displayMetrics.widthPixels}," +
                "\"height\":${resources.displayMetrics.heightPixels}," +
                "\"accessibility\":${TypingAccessibilityService.instance != null}," +
                "\"ip\":\"${Protocol.escape(ip)}\"," +
                "\"mac\":\"${Protocol.escape(mac)}\"," +
                "\"storageFreeMb\":$storage,\"memoryFreeMb\":$memory," +
                "\"lastError\":\"${Protocol.escape(
                    CompanionPrefs.lastError(appContext).orEmpty()
                )}\"," +
                "\"foreground\":\"${Protocol.escape(
                    TypingAccessibilityService.foregroundPackage.orEmpty()
                )}\"," + volumeExtra()
        )
    }

    private fun companionVersion(): String = runCatching {
        @Suppress("DEPRECATION")
        appContext.packageManager
            .getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull() ?: "unknown"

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
                "apps_list" -> {
                    // Launchable TV apps from the companion itself, so
                    // favorites discovery never needs anything else.
                    val seen = linkedMapOf<String, String>()
                    for (category in listOf(
                        Intent.CATEGORY_LEANBACK_LAUNCHER,
                        Intent.CATEGORY_LAUNCHER
                    )) {
                        val query = Intent(Intent.ACTION_MAIN)
                            .addCategory(category)
                        @Suppress("DEPRECATION")
                        val resolved = runCatching {
                            packageManager.queryIntentActivities(query, 0)
                        }.getOrDefault(emptyList())
                        for (info in resolved) {
                            val pkg = info.activityInfo.packageName
                            if (pkg == appContext.packageName) continue
                            val label = info.loadLabel(packageManager)
                                .toString().replace(";", " ").replace("|", " ")
                            seen.putIfAbsent(pkg, label)
                        }
                    }
                    val apps = seen.entries
                        .sortedBy { it.value.lowercase() }
                        .joinToString(";") { "${it.key}|${it.value}" }
                    200 to Protocol.okJson(
                        "\"apps\":\"${Protocol.escape(apps)}\""
                    )
                }
                "bg_apps" -> {
                    val am = getSystemService(
                        Context.ACTIVITY_SERVICE
                    ) as android.app.ActivityManager
                    @Suppress("DEPRECATION")
                    val running = runCatching {
                        am.getRunningAppProcesses().orEmpty()
                    }.getOrDefault(emptyList())
                    val foreground =
                        TypingAccessibilityService.foregroundPackage
                    // Never offer to stop an app whose accessibility
                    // service is enabled (e.g. the MONET launcher or
                    // TVSERVICE): killing it switches its service
                    // off, which is exactly the reported breakage.
                    val accessibilityPackages =
                        enabledAccessibilityPackages()
                    val apps = running
                        .flatMap { it.pkgList?.toList().orEmpty() }
                        .distinct()
                        .filter {
                            it != appContext.packageName &&
                                it != foreground &&
                                it !in accessibilityPackages
                        }
                        .mapNotNull { pkg ->
                            val info = runCatching {
                                packageManager.getApplicationInfo(pkg, 0)
                            }.getOrNull() ?: return@mapNotNull null
                            if (info.flags and
                                android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                            ) return@mapNotNull null
                            val label = packageManager
                                .getApplicationLabel(info).toString()
                                .replace(";", " ").replace("|", " ")
                            "$pkg|$label"
                        }
                        .sorted()
                        .joinToString(";")
                    200 to Protocol.okJson(
                        "\"apps\":\"${Protocol.escape(apps)}\""
                    )
                }
                "kill_app" -> {
                    val pkg = command.pkg.orEmpty()
                    if (pkg.isBlank() || pkg == appContext.packageName ||
                        pkg in enabledAccessibilityPackages()
                    ) {
                        // Refuse to stop an app with an enabled
                        // accessibility service (MONET, TVSERVICE):
                        // killing it turns that service off.
                        400 to Protocol.errorJson("تطبيق غير صالح")
                    } else {
                        val am = getSystemService(
                            Context.ACTIVITY_SERVICE
                        ) as android.app.ActivityManager
                        runCatching { am.killBackgroundProcesses(pkg) }
                        200 to Protocol.okJson()
                    }
                }
                "trim_cache" -> {
                    // Own cache only: Android gives no app the right
                    // to trim other apps' caches, and no data is
                    // deleted. Report free space before/after.
                    fun freeMb() = runCatching {
                        android.os.StatFs(
                            android.os.Environment.getDataDirectory().path
                        ).availableBytes / (1024 * 1024)
                    }.getOrDefault(-1L)
                    val before = freeMb()
                    runCatching {
                        appContext.cacheDir.deleteRecursively()
                        appContext.externalCacheDir?.deleteRecursively()
                    }
                    200 to Protocol.okJson(
                        "\"freeBeforeMb\":$before," +
                            "\"freeAfterMb\":${freeMb()}"
                    )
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
                    releaseFrameWifiLock()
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
                "cursor_move", "cursor_scroll" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    val v = command.text.orEmpty().split(",")
                        .mapNotNull { it.toFloatOrNull()?.div(1000f) }
                    if (v.size != 2) {
                        400 to Protocol.errorJson("حركة مؤشر غير صالحة")
                    } else if (command.cmd == "cursor_move") {
                        if (service.moveCursor(v[0], v[1]))
                            200 to Protocol.okJson()
                        else 500 to Protocol.errorJson("تعذر تحريك المؤشر")
                    } else {
                        if (service.scrollCursor(v[0], v[1]))
                            200 to Protocol.okJson()
                        else 500 to Protocol.errorJson("تعذر التمرير")
                    }
                }
                "cursor_set" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    val v = command.text.orEmpty().split(",")
                        .mapNotNull { it.toFloatOrNull()?.div(1000f) }
                    if (v.size != 2) {
                        400 to Protocol.errorJson("موضع مؤشر غير صالح")
                    } else if (service.setCursor(v[0], v[1])) {
                        200 to Protocol.okJson()
                    } else {
                        500 to Protocol.errorJson("تعذر ضبط موضع المؤشر")
                    }
                }
                "cursor_tap" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    if (service.tapCursor()) 200 to Protocol.okJson()
                    else 500 to Protocol.errorJson("تعذر النقر عند المؤشر")
                }
                "cursor_center" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    if (service.centerCursor()) 200 to Protocol.okJson()
                    else 500 to Protocol.errorJson("تعذر توسيط المؤشر")
                }
                "cursor_hide" -> {
                    TypingAccessibilityService.instance?.hideCursor()
                    200 to Protocol.okJson()
                }
                "pairing_code" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    val code = service.visiblePairingCode()
                    if (code == null) {
                        404 to Protocol.errorJson("لا رمز ظاهر على الشاشة بعد")
                    } else {
                        200 to Protocol.okJson(
                            "\"code\":\"${Protocol.escape(code)}\""
                        )
                    }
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
                "swipe_at" -> {
                    val service = TypingAccessibilityService.instance
                        ?: return 503 to Protocol.errorJson(
                            "فعّل خدمة إمكانية الوصول على الشاشة أولاً"
                        )
                    val v = command.text.orEmpty().split(",")
                        .mapNotNull { it.toFloatOrNull()?.div(1000f) }
                    if (v.size == 4 && service.swipeBetween(
                            v[0], v[1], v[2], v[3]
                        )
                    ) 200 to Protocol.okJson()
                    else 500 to Protocol.errorJson("تعذر تنفيذ السحب")
                }
                "upload_small" -> {
                    // Small file over the Bluetooth data channel:
                    // base64 body, capped, saved to Download/Mi Remote.
                    val name = Protocol.sanitizeFileName(
                        command.pkg.orEmpty()
                    )
                    val data = runCatching {
                        android.util.Base64.decode(
                            command.text.orEmpty(),
                            android.util.Base64.DEFAULT
                        )
                    }.getOrNull()
                    when {
                        name.isBlank() || data == null ->
                            400 to Protocol.errorJson("ملف غير صالح")
                        data.size > 256 * 1024 ->
                            413 to Protocol.errorJson(
                                "الملف كبير لقناة البلوتوث؛ يُرسل عبر الوايفاي"
                            )
                        else -> {
                            val result = receiveUpload(
                                java.io.ByteArrayInputStream(data),
                                data.size.toLong(), name,
                                overwrite = command.percent == 1,
                                mimeType = "application/octet-stream",
                                offset = 0L,
                                total = data.size.toLong(),
                                sha256 = HmacAuth.sha256Hex(data)
                            )
                            result
                        }
                    }
                }
                "cast_media" -> {
                    val url = command.text.orEmpty()
                    if (url.isBlank()) {
                        400 to Protocol.errorJson("رابط الوسائط فارغ")
                    } else {
                        CastStore.stopped = false
                        startActivity(
                            Intent(appContext, CastActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                .putExtra("url", url)
                                .putExtra("mime", command.pkg.orEmpty())
                        )
                        200 to Protocol.okJson()
                    }
                }
                "cast_stop" -> {
                    CastStore.stopped = true
                    200 to Protocol.okJson()
                }
                "file_list" -> {
                    val files = downloadEntries().joinToString(",") { e ->
                        "{\"name\":\"${Protocol.escape(e.name)}\"," +
                            "\"size\":${e.size}," +
                            "\"mime\":\"${Protocol.escape(e.mime)}\"}"
                    }
                    200 to Protocol.okJson("\"files\":[$files]")
                }
                "unpair" -> {
                    // Wipe the pairing secret and the pinned phone
                    // certificate. The next token() call mints a
                    // fresh token; re-pairing needs the window.
                    CompanionPrefs.resetPairing(appContext)
                    SecureChannel.clearPairingPins(appContext)
                    200 to Protocol.okJson()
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

        @Volatile private var instance: CompanionService? = null

        /**
         * Starts the in-process server. Never throws and never uses
         * startService()/startForegroundService(), so calling it from
         * the accessibility service, at boot or from the UI can never
         * get the process (and the accessibility binding) killed.
         */
        fun start(context: Context): Boolean = runCatching {
            val server = instance ?: synchronized(this) {
                instance ?: CompanionService(
                    context.applicationContext
                ).also { instance = it }
            }
            server.startServer()
            true
        }.onFailure {
            state = "تعذر بدء خدمة المرافق"
            CompanionPrefs.recordError(context, "طلب بدء خدمة المرافق", it)
        }.getOrDefault(false)

        // Shared protocol guards: Wi-Fi and BLE dedupe/replay/rate
        // state is one, so the same command id executes at most once
        // across both channels.
        private val commandDedupe = CommandDedupe()
        private val replayGuard = ReplayGuard()
        // Generous: cursor moves / share-screen frames are frequent.
        private val rateLimiter = RateLimiter(60_000L, 6_000)
        private val pairRateLimiter = RateLimiter(60_000L, 30)

        /** Audit-log a sensitive command (never its typed content). */
        internal fun auditSensitive(
            context: Context, source: String,
            command: Protocol.Command, status: Int
        ) {
            if (command.cmd !in Protocol.SENSITIVE_COMMANDS) return
            val detail = when (command.cmd) {
                "launch" -> command.pkg.orEmpty()
                "type" -> "len=${command.text?.length ?: 0}"
                "tap", "cursor_tap" -> command.text.orEmpty()
                "cast_media" -> runCatching {
                    val uri = java.net.URI(command.text.orEmpty())
                    uri.host?.let { host -> "${uri.scheme}://$host" } ?: ""
                }.getOrDefault("")
                "upload_small" -> command.pkg.orEmpty()
                else -> ""
            }
            SecureChannel.audit(
                context, source, command.cmd, "$detail status=$status"
            )
        }

        // Authenticated BLE device addresses (recent valid signed
        // command). The unsigned mic characteristic is gated on this.
        private val bleAuthSessions = BleAuthSessions()

        /** True while [address] may stream mic audio over BLE. */
        fun isBleAuthenticated(address: String?): Boolean =
            bleAuthSessions.isAuthenticated(
                address, System.currentTimeMillis()
            )

        fun clearBleAuthSession(address: String?) {
            bleAuthSessions.clear(address)
            if (!address.isNullOrBlank()) micSessions.remove(address)
        }

        fun clearBleAuthSessions() {
            bleAuthSessions.clearAll()
            micSessions.clear()
        }

        // Authenticated mic sessions: opened only by a signed
        // mic_begin command, each packet carries an 8-byte HMAC tag
        // bound to the session id and its sequence header, replayed
        // sequence numbers are rejected, and the session dies on
        // mic_end, disconnect, or expiry.
        private class MicSession(
            val id: String,
            val expiresAtMs: Long,
        ) {
            val seenSeq = HashSet<Int>()
        }

        private val micSessions =
            java.util.concurrent.ConcurrentHashMap<String, MicSession>()
        private const val MIC_SESSION_TTL_MS = 5 * 60_000L
        const val MIC_TAG_SIZE = 8

        /**
         * Verify one mic packet's trailing HMAC tag and sequence.
         * Returns the packet without its tag, or null to drop it.
         */
        fun verifyMicPacket(
            context: Context, address: String, value: ByteArray
        ): ByteArray? {
            val session = micSessions[address] ?: return null
            val now = System.currentTimeMillis()
            if (now >= session.expiresAtMs) {
                micSessions.remove(address)
                return null
            }
            if (value.size <= MIC_TAG_SIZE) return null
            val packet = value.copyOf(value.size - MIC_TAG_SIZE)
            val presented = value.copyOfRange(
                value.size - MIC_TAG_SIZE, value.size
            )
            val expected = HmacAuth.micTag(
                CompanionPrefs.token(context), session.id, packet
            )
            if (!java.security.MessageDigest.isEqual(expected, presented)) {
                return null
            }
            val header = BleAudioCodec.parseHeader(packet) ?: return null
            synchronized(session) {
                if (!session.seenSeq.add(header.seq)) return null
                if (session.seenSeq.size > 4096) {
                    // Bound memory: forget seqs far behind current.
                    session.seenSeq.removeAll {
                        ((header.seq - it) and 0xFFFF) > 2048
                    }
                }
            }
            return packet
        }

        /**
         * Bluetooth-channel command: same command set and guards as
         * Wi-Fi. Authentication is "sig" = HMAC over the complete body
         * derived from the pairing token; the token itself is never
         * accepted on this channel. The command id doubles as the
         * replay key through the shared dedupe. A valid signature
         * also (re)authenticates [deviceAddress] for the unsigned
         * mic characteristic for BleAuthSessions.DEFAULT_TTL_MS.
         */
        fun executeBleCommand(
            context: Context, body: String, deviceAddress: String?
        ): String {
            val command = Protocol.parseCommand(body)
                ?: return Protocol.errorJson("أمر غير صالح")
            val id = command.id
            val ts = command.ts
            val now = System.currentTimeMillis()
            if (id.isNullOrBlank() ||
                !HmacAuth.isTimestampFresh(ts, now)
            ) {
                return Protocol.errorJson("أمر بلا معرّف أو خارج النافذة")
            }
            val expected = HmacAuth.bleSignature(
                CompanionPrefs.token(context),
                HmacAuth.canonicalBleBody(body)
            )
            if (!HmacAuth.verify(expected, command.sig)) {
                return Protocol.errorJson("توقيع غير صحيح")
            }
            // Signature proven: this device address may now use the
            // unsigned mic characteristic until the session expires
            // or it disconnects.
            bleAuthSessions.recordAuthenticated(deviceAddress, now)
            // Mic session lifecycle over signed commands only: the
            // session id is covered by the full-body signature, and
            // every mic packet must carry its HMAC tag (see
            // BleCompanionServer.onMicWrite).
            when (command.cmd) {
                "mic_begin" -> {
                    val sessionId = Protocol.stringField(body, "session")
                    if (!sessionId.isNullOrBlank() &&
                        !deviceAddress.isNullOrBlank()
                    ) {
                        micSessions[deviceAddress] =
                            MicSession(sessionId, now + MIC_SESSION_TTL_MS)
                    }
                    return Protocol.withAck(
                        Protocol.okJson(), command.seq
                    )
                }
                "mic_end" -> {
                    if (!deviceAddress.isNullOrBlank()) {
                        micSessions.remove(deviceAddress)
                    }
                    return Protocol.withAck(
                        Protocol.okJson(), command.seq
                    )
                }
            }
            if (!rateLimiter.allow("ble", now)) {
                return Protocol.errorJson("طلبات كثيرة؛ انتظر قليلاً")
            }
            val server = instance ?: synchronized(this) {
                instance ?: CompanionService(
                    context.applicationContext
                ).also { instance = it }
            }
            server.startServer()
            val result = commandDedupe.execute(id, now) {
                val executed = server.execute(body)
                auditSensitive(context, "ble", command, executed.first)
                executed
            }.second
            return Protocol.withAck(result, command.seq)
        }

        @Volatile private var micTrack: android.media.AudioTrack? = null

        /** Assistant voice PCM16 mono 16 kHz over Bluetooth. */
        fun playMicChunk(chunk: ByteArray) {
            runCatching {
                val track = micTrack ?: run {
                    val rate = 16_000
                    val minBuffer =
                        android.media.AudioTrack.getMinBufferSize(
                            rate,
                            android.media.AudioFormat.CHANNEL_OUT_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT
                        )
                    android.media.AudioTrack.Builder()
                        .setAudioAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(
                                    android.media.AudioAttributes.USAGE_MEDIA
                                )
                                .setContentType(
                                    android.media.AudioAttributes
                                        .CONTENT_TYPE_SPEECH
                                )
                                .build()
                        )
                        .setAudioFormat(
                            android.media.AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setEncoding(
                                    android.media.AudioFormat
                                        .ENCODING_PCM_16BIT
                                )
                                .setChannelMask(
                                    android.media.AudioFormat
                                        .CHANNEL_OUT_MONO
                                )
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minBuffer, 16_384))
                        .build()
                        .also { it.play(); micTrack = it }
                }
                track.write(chunk, 0, chunk.size)
            }
        }

        fun stopMicStream() {
            runCatching { micTrack?.stop() }
            runCatching { micTrack?.release() }
            micTrack = null
        }

        /** Full restart for the on-screen recovery button. */
        fun restart(context: Context): Boolean {
            runCatching { instance?.stopServer() }
            instance = null
            return start(context)
        }
    }
}
