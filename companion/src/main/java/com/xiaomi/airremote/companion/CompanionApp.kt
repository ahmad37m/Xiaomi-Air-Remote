package com.xiaomi.airremote.companion

import android.app.Application
import kotlin.concurrent.thread

/**
 * Records any unexpected crash so the next launch shows what happened on the
 * TV screen in Arabic instead of the app closing silently with no clue.
 */
class CompanionApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Crash recorder first, so even a startup failure is shown on
        // the TV screen at next launch instead of a silent close.
        // recordCrash commits synchronously: the process is about to
        // die, and an async apply() record died with it.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            CompanionPrefs.recordCrash(this, thread.name, error)
            previous?.uncaughtException(thread, error)
        }
        // Always receiving on the local network: the in-process server
        // starts with the process and is kept alive by the bound
        // accessibility service -- no started/foreground service, so
        // Android background limits cannot stop it minutes later.
        // Started off the main thread: Application.onCreate also runs
        // on the cold start triggered by enabling accessibility, and
        // server/BLE/NSD setup must never block (or ANR) that bind.
        thread(name = "companion-start", isDaemon = true) {
            // Let the process finish starting (accessibility bind
            // included) before any server/BLE/NSD work begins; on
            // this 2GB box, doing it all in the first moments gets
            // the process killed and the accessibility toggle
            // flipped back off.
            runCatching { Thread.sleep(2_500) }
            runCatching { CompanionService.start(this) }
                .onFailure {
                    CompanionPrefs.recordError(this, "بدء خادم المرافق", it)
                }
        }
    }
}
