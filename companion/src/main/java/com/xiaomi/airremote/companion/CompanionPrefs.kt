package com.xiaomi.airremote.companion

import android.content.Context
import kotlin.random.Random

object CompanionPrefs {
    fun token(context: Context): String {
        val prefs = context.getSharedPreferences("companion", Context.MODE_PRIVATE)
        prefs.getString("token", null)?.let { return it }
        val token = (100000 + Random.nextInt(900000)).toString()
        prefs.edit().putString("token", token).apply()
        return token
    }
}
