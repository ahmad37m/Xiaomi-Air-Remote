package com.xiaomi.airremote.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            // Some Android versions forbid starting a dataSync foreground
            // service from boot; never crash the receiver because of it.
            runCatching { CompanionService.start(context) }
                .onFailure { CompanionPrefs.recordError(context, "بدء الخدمة عند الإقلاع", it) }
        }
    }
}
