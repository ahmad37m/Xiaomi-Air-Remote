package com.xiaomi.airremote.companion

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build

/**
 * One shared, reference-counted Wi-Fi lock for transfers and
 * streaming/mirroring. Wi-Fi power saving otherwise throttles or
 * stalls long LAN transfers and frame streams when the screen dims.
 *
 * Every [acquire] returns a handle whose [Handle.release] (or
 * `use {}`) must run in a finally block; releasing twice is a
 * no-op, and the underlying lock is dropped as soon as the last
 * holder releases. Acquiring never throws: on a device/ROM where
 * the lock is unavailable the transfer simply proceeds without it.
 * Requires WAKE_LOCK (declared in the manifest).
 */
object WifiLockGuard {
    private val counter = LockRefCounter()
    private var lock: WifiManager.WifiLock? = null

    class Handle internal constructor() : java.io.Closeable {
        @Volatile private var released = false

        fun release() {
            synchronized(this) {
                if (released) return
                released = true
            }
            releaseShared()
        }

        override fun close() = release()
    }

    @Synchronized
    fun acquire(context: Context): Handle {
        if (counter.acquire()) {
            runCatching {
                val manager = context.applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL
                }
                lock = manager?.createWifiLock(mode, "MiRemoteCompanion:transfer")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.onFailure { lock = null }
        }
        return Handle()
    }

    @Synchronized
    private fun releaseShared() {
        if (counter.release()) {
            runCatching { lock?.takeIf { it.isHeld }?.release() }
            lock = null
        }
    }

    /** Hold the lock for exactly the duration of [block]. */
    inline fun <T> withLock(context: Context, block: () -> T): T =
        acquire(context).use { block() }
}
