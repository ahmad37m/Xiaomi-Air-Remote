package com.xiaomi.airremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** Foreground service required before MediaProjection capture. */
class CaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        startedLatch = java.util.concurrent.CountDownLatch(1)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channelId = "share_screen"
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                channelId, "Share Screen", NotificationManager.IMPORTANCE_LOW
            )
        )
        val notification: Notification =
            Notification.Builder(this, channelId)
                .setContentTitle("Share Screen")
                .setContentText("جارٍ مشاركة شاشة الجوال مع التلفزيون")
                .setSmallIcon(android.R.drawable.presence_video_online)
                .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                42, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(42, notification)
        }
        startedLatch.countDown()
        return START_NOT_STICKY
    }

    companion object {
        @Volatile
        private var startedLatch = java.util.concurrent.CountDownLatch(1)

        /** Waits until startForeground ran (Android 14+ requires the
         *  media-projection foreground service before getMediaProjection). */
        fun awaitStarted(timeoutMs: Long): Boolean =
            runCatching {
                startedLatch.await(
                    timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS
                )
            }.getOrDefault(false)
    }
}
