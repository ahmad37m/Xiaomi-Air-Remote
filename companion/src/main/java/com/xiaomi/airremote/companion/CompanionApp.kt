package com.xiaomi.airremote.companion

import android.app.Application

/**
 * Records any unexpected crash so the next launch shows what happened on the
 * TV screen in Arabic instead of the app closing silently with no clue.
 */
class CompanionApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Crash recorder first, so even a startup failure is shown on
        // the TV screen at next launch instead of a silent close.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            CompanionPrefs.recordError(this, "إغلاق غير متوقع", error)
            previous?.uncaughtException(thread, error)
        }
        // Always receiving on the local network: the in-process server
        // starts with the process and is kept alive by the bound
        // accessibility service -- no started/foreground service, so
        // Android background limits cannot stop it minutes later.
        runCatching { CompanionService.start(this) }
            .onFailure {
                CompanionPrefs.recordError(this, "بدء خادم المرافق", it)
            }
    }
}
