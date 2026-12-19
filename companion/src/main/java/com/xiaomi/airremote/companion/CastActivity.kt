package com.xiaomi.airremote.companion

import android.app.Activity
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import kotlin.concurrent.thread

/** Stop flag for media cast from the phone (no file copy). */
object CastStore {
    @Volatile var stopped: Boolean = true
}

/**
 * Plays media streamed directly from the phone over the local
 * network: video with controls, image full-screen, audio with a
 * label. The file is never copied to the TV.
 */
class CastActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var wifiLock: WifiLockGuard.Handle? = null
    private val tick = object : Runnable {
        override fun run() {
            if (CastStore.stopped) {
                finish()
                return
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wifiLock = WifiLockGuard.acquire(this)
        val url = intent.getStringExtra("url").orEmpty()
        val mime = intent.getStringExtra("mime").orEmpty()
        when {
            mime.startsWith("image") -> {
                val image = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(android.graphics.Color.BLACK)
                }
                setContentView(image)
                thread(isDaemon = true) {
                    runCatching {
                        val bytes = java.net.URL(url).openStream()
                            .use { it.readBytes() }
                        val bitmap = BitmapFactory.decodeByteArray(
                            bytes, 0, bytes.size
                        )
                        runOnUiThread { image.setImageBitmap(bitmap) }
                    }
                }
            }
            mime.startsWith("audio") -> {
                val label = TextView(this).apply {
                    text = "🎵 صوت من الجوال يعمل على الشاشة"
                    textSize = 28f
                    setTextColor(android.graphics.Color.WHITE)
                    gravity = android.view.Gravity.CENTER
                    setBackgroundColor(android.graphics.Color.BLACK)
                }
                setContentView(label)
                player = MediaPlayer().apply {
                    setDataSource(url)
                    setOnPreparedListener { it.start() }
                    setOnErrorListener { _, _, _ ->
                        label.text = "تعذر تشغيل الصوت من الجوال"
                        true
                    }
                    prepareAsync()
                }
            }
            else -> {
                val video = VideoView(this)
                setContentView(video)
                val controls = MediaController(this)
                controls.setAnchorView(video)
                video.setMediaController(controls)
                video.setVideoURI(Uri.parse(url))
                video.setOnPreparedListener { it.start() }
                video.setOnErrorListener { _, _, _ ->
                    val label = TextView(this).apply {
                        text = "تعذر تشغيل الفيديو من الجوال"
                        textSize = 24f
                        setTextColor(android.graphics.Color.WHITE)
                        gravity = android.view.Gravity.CENTER
                        setBackgroundColor(android.graphics.Color.BLACK)
                    }
                    setContentView(label)
                    true
                }
            }
        }
        handler.post(tick)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        runCatching { wifiLock?.release() }
        wifiLock = null
        runCatching { player?.release() }
        player = null
        CastStore.stopped = true
        super.onDestroy()
    }
}
