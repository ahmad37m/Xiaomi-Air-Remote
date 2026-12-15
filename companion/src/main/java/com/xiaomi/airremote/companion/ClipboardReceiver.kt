package com.xiaomi.airremote.companion

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Base64

/**
 * Clipboard bridge for Arabic typing over Wireless ADB: modern Android
 * has no shell clipboard command, so the phone asks this receiver (via
 * `am broadcast`) to put the text on the TV clipboard, then sends
 * KEYCODE_PASTE. The result code/data confirm success to the phone
 * instead of failing silently. Text travels base64-encoded so Arabic,
 * spaces and quotes survive the shell.
 */
class ClipboardReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val encoded = intent.getStringExtra("text_b64")
        val text = try {
            if (encoded.isNullOrEmpty()) null
            else String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
        if (text.isNullOrEmpty()) {
            resultCode = 0
            resultData = "empty"
            return
        }
        val clipboard =
            context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            resultCode = 0
            resultData = "no-clipboard"
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("mi-remote", text))
        resultCode = 1
        resultData = "ok"
    }
}
