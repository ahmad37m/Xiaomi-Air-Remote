package com.xiaomi.airremote.companion

import android.app.Application

/**
 * Records any unexpected crash so the next launch shows what happened on the
 * TV screen in Arabic instead of the app closing silently with no clue.
 */
class CompanionApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            CompanionPrefs.recordError(this, "إغلاق غير متوقع", error)
            previous?.uncaughtException(thread, error)
        }
    }
}
