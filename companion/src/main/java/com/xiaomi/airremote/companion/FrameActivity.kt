package com.xiaomi.airremote.companion

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.ImageView

/** Latest phone frame shared by the phone (Share Screen). */
object FrameStore {
    @Volatile var base64: String? = null
    /** Raw JPEG from the persistent frame stream (preferred). */
    @Volatile var jpeg: ByteArray? = null
    @Volatile var version: Long = 0
    @Volatile var stopped: Boolean = true
}

/** Full-screen viewer for Share Screen frames from the phone. */
class FrameActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var shownVersion = -1L
    private lateinit var image: ImageView
    private var wifiLock: WifiLockGuard.Handle? = null
    private val tick = object : Runnable {
        override fun run() {
            if (FrameStore.stopped) {
                finish()
                return
            }
            if (FrameStore.version != shownVersion) {
                shownVersion = FrameStore.version
                val bytes = FrameStore.jpeg ?: FrameStore.base64?.let {
                    runCatching { Base64.decode(it, Base64.DEFAULT) }
                        .getOrNull()
                }
                if (bytes != null) {
                    runCatching {
                        BitmapFactory.decodeByteArray(
                            bytes, 0, bytes.size
                        )
                    }.getOrNull()?.let { image.setImageBitmap(it) }
                }
            }
            handler.postDelayed(this, 80)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        setContentView(image)
        wifiLock = WifiLockGuard.acquire(this)
        handler.post(tick)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        runCatching { wifiLock?.release() }
        wifiLock = null
        FrameStore.stopped = true
        super.onDestroy()
    }
}
