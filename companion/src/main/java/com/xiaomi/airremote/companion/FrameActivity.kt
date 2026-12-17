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
    @Volatile var version: Long = 0
    @Volatile var stopped: Boolean = true
}

/** Full-screen viewer for Share Screen frames from the phone. */
class FrameActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var shownVersion = -1L
    private lateinit var image: ImageView
    private val tick = object : Runnable {
        override fun run() {
            if (FrameStore.stopped) {
                finish()
                return
            }
            val frame = FrameStore.base64
            if (frame != null && FrameStore.version != shownVersion) {
                shownVersion = FrameStore.version
                runCatching {
                    val bytes = Base64.decode(frame, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }.getOrNull()?.let { image.setImageBitmap(it) }
            }
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        setContentView(image)
        handler.post(tick)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        FrameStore.stopped = true
        super.onDestroy()
    }
}
