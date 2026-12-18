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
 *
 * Exported only behind android.permission.DUMP (see manifest): the
 * ADB shell holds it, ordinary apps cannot obtain it, so no other
 * app on the TV can overwrite the clipboard through this receiver.
 * exported=false would also block the shell and break Arabic
 * typing over ADB, which is the receiver's only caller.
 */
class ClipboardReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !=
            "com.xiaomi.airremote.companion.SET_CLIPBOARD"
        ) {
            resultCode = 0
            resultData = "bad-action"
            return
        }
        val encoded = intent.getStringExtra("text_b64")
        // Cap the payload (~75k chars of text): typing needs far
        // less, and an oversized extra must not wedge the receiver.
        if (encoded != null && encoded.length > 100_000) {
            resultCode = 0
            resultData = "too-large"
            return
        }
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
        // Verify the write actually landed: background clipboard access
        // is restricted on some builds and can fail silently, and the
        // phone must only paste on a true confirmation.
        val written = runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("mi-remote", text))
            clipboard.primaryClip?.getItemAt(0)?.text?.toString() == text
        }.getOrDefault(false)
        resultCode = if (written) 1 else 0
        resultData = if (written) "ok" else "clipboard-blocked"
    }
}
