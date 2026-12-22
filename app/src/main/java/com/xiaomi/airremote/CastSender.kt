package com.xiaomi.airremote

import android.content.Context
import android.net.Uri
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Cast options: the standard default media receiver, no custom app. */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder()
            .setReceiverApplicationId(
                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
            )
            .build()

    override fun getAdditionalSessionProviders(
        context: Context
    ): List<SessionProvider>? = null
}

/**
 * Native Cast (Chromecast built-in) media playback without the
 * companion: the phone serves the picked file over the local
 * network with Range support and the TV receiver plays it
 * directly. The file is never copied; the existing companion
 * cast and two-way file transfer are unchanged.
 */
internal fun MainActivity.requestNativeCast() {
    val intent = android.content.Intent(
        android.content.Intent.ACTION_OPEN_DOCUMENT
    ).apply {
        addCategory(android.content.Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(
            android.content.Intent.EXTRA_MIME_TYPES,
            arrayOf("video/*", "image/*", "audio/*")
        )
    }
    runCatching { startActivityForResult(intent, 7009) }
        .onFailure { show("تعذر فتح متصفح الملفات على الجوال") }
}

@Volatile
internal var nativeCastServer: ServerSocket? = null

internal fun MainActivity.startNativeCast(uri: Uri) {
    val castContext = runCatching {
        CastContext.getSharedInstance(this)
    }.getOrElse {
        show("بث Cast غير متاح على هذا الجوال")
        return
    }
    val selector = MediaRouteSelector.Builder()
        .addControlCategory(
            CastMediaControlIntent.categoryForCast(
                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
            )
        )
        .build()
    val router = MediaRouter.getInstance(this)
    // Discovery needs the router actively scanning; ask for it and
    // read the routes a moment later.
    router.addCallback(
        selector,
        object : MediaRouter.Callback() {},
        MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY
    )
    show("جارٍ البحث عن شاشة Cast على الشبكة…")
    android.os.Handler(android.os.Looper.getMainLooper())
        .postDelayed({
            val routes = router.routes.filter {
                !it.isDefault && it.matchesSelector(selector)
            }
            if (routes.isEmpty()) {
                show(
                    "لم تُوجد شاشة Cast؛ تأكد أن الشاشة والجوال " +
                        "على نفس الوايفاي"
                )
                return@postDelayed
            }
            val names = routes.map { it.name }.toTypedArray()
            themedBuilder()
                .setTitle("اختر الشاشة")
                .setItems(names) { _, which ->
                    router.selectRoute(routes[which])
                    loadNativeCastMedia(castContext, uri)
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }, 2500)
}

private fun MainActivity.loadNativeCastMedia(
    castContext: CastContext,
    uri: Uri
) {
    val ip = localIpAddress() ?: run {
        show("تعذر معرفة عنوان جوالك على الشبكة؛ تأكد من Wi-Fi")
        return
    }
    val mime = contentResolver.getType(uri) ?: "video/mp4"
    val (name, size) = fileNameAndSize(uri)
    runCatching { nativeCastServer?.close() }
    val server = runCatching { ServerSocket(0) }.getOrElse {
        show("تعذر فتح منفذ البث على الجوال"); return
    }
    nativeCastServer = server
    val token = java.util.UUID.randomUUID().toString()
    val wifiLock = WifiLockGuard.acquire(this)
    thread(isDaemon = true) {
        try {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }
                    .getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        client.use { socket ->
                            socket.soTimeout = 30_000
                            val reader = socket.getInputStream()
                                .bufferedReader(Charsets.UTF_8)
                            val requestLine = reader.readLine().orEmpty()
                            var rangeStart = 0L
                            var rangeEnd = -1L
                            while (true) {
                                val line = reader.readLine()
                                if (line.isNullOrEmpty()) break
                                if (line.lowercase()
                                        .startsWith("range:")
                                ) {
                                    val spec = line.substringAfter("=")
                                    rangeStart = spec.substringBefore("-")
                                        .trim().toLongOrNull() ?: 0L
                                    rangeEnd = spec
                                        .substringAfter("-", "")
                                        .trim().toLongOrNull() ?: -1L
                                }
                            }
                            val out = socket.getOutputStream()
                            if (!requestLine.contains(token)) {
                                out.write(
                                    ("HTTP/1.1 404 Not Found\r\n" +
                                        "Content-Length: 0\r\n" +
                                        "Connection: close\r\n\r\n")
                                        .toByteArray(Charsets.UTF_8)
                                )
                                out.flush()
                                return@use
                            }
                            val total = if (size > 0) size else -1L
                            val end = when {
                                rangeEnd >= 0 -> rangeEnd
                                total > 0 -> total - 1
                                else -> -1L
                            }
                            val length = if (total > 0 && end >= 0) {
                                end - rangeStart + 1
                            } else -1L
                            val head = buildString {
                                append(
                                    if (rangeStart > 0) {
                                        "HTTP/1.1 206 Partial Content\r\n"
                                    } else {
                                        "HTTP/1.1 200 OK\r\n"
                                    }
                                )
                                append("Content-Type: $mime\r\n")
                                append("Accept-Ranges: bytes\r\n")
                                if (length >= 0) {
                                    append("Content-Length: $length\r\n")
                                }
                                if (total > 0 && end >= 0) {
                                    append(
                                        "Content-Range: bytes " +
                                            "$rangeStart-$end/$total\r\n"
                                    )
                                }
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(head.toByteArray(Charsets.UTF_8))
                            contentResolver.openInputStream(uri)
                                ?.use { input ->
                                    var toSkip = rangeStart
                                    while (toSkip > 0) {
                                        val skipped = input.skip(toSkip)
                                        if (skipped <= 0) break
                                        toSkip -= skipped
                                    }
                                    val buffer = ByteArray(64 * 1024)
                                    var remaining = length
                                    while (remaining != 0L) {
                                        val want = if (remaining < 0) {
                                            buffer.size
                                        } else {
                                            minOf(
                                                buffer.size.toLong(),
                                                remaining
                                            ).toInt()
                                        }
                                        val n = input.read(buffer, 0, want)
                                        if (n < 0) break
                                        out.write(buffer, 0, n)
                                        if (remaining > 0) remaining -= n
                                    }
                                }
                            out.flush()
                        }
                    }
                }
            }
        } finally {
            wifiLock.release()
        }
    }
    val url = "http://$ip:${server.localPort}/cast/$token"
    val metadata = MediaMetadata(
        if (mime.startsWith("image/")) {
            MediaMetadata.MEDIA_TYPE_PHOTO
        } else {
            MediaMetadata.MEDIA_TYPE_MOVIE
        }
    ).apply {
        putString(MediaMetadata.KEY_TITLE, name)
    }
    val mediaInfo = MediaInfo.Builder(url)
        .setStreamType(
            if (mime.startsWith("image/")) {
                MediaInfo.STREAM_TYPE_NONE
            } else {
                MediaInfo.STREAM_TYPE_BUFFERED
            }
        )
        .setContentType(mime)
        .setMetadata(metadata)
        .build()
    // The session may still be starting after route selection;
    // wait for it briefly instead of failing immediately.
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    var attempts = 0
    fun tryLoad() {
        val client: RemoteMediaClient? = castContext.sessionManager
            .currentCastSession?.remoteMediaClient
        if (client != null) {
            client.load(
                MediaLoadRequestData.Builder()
                    .setMediaInfo(mediaInfo)
                    .setAutoplay(true)
                    .build()
            )
            show("جارٍ بث $name على الشاشة عبر Cast")
        } else if (++attempts <= 20) {
            handler.postDelayed({ tryLoad() }, 500)
        } else {
            show("تعذر بدء جلسة Cast؛ أعد المحاولة")
        }
    }
    tryLoad()
}
