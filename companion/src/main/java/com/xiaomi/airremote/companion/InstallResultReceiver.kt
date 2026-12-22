package com.xiaomi.airremote.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/**
 * Receives the system installer's result for a companion self-update
 * sent by the paired phone over Wi-Fi. When the system needs the user
 * to confirm on the TV, its confirmation screen is opened here.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE
        )
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(
                    Intent.EXTRA_INTENT
                )
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(confirm) }
            }
            PackageInstaller.STATUS_SUCCESS ->
                CompanionPrefs.recordError(
                    context, "تحديث المرافق",
                    IllegalStateException("ثُبّت تحديث المرافق بنجاح")
                )
            else -> CompanionPrefs.recordError(
                context, "تحديث المرافق",
                IllegalStateException(
                    intent.getStringExtra(
                        PackageInstaller.EXTRA_STATUS_MESSAGE
                    ) ?: "فشل تثبيت التحديث (رمز $status)"
                )
            )
        }
    }

    companion object {
        const val ACTION =
            "com.xiaomi.airremote.companion.INSTALL_RESULT"
    }
}
