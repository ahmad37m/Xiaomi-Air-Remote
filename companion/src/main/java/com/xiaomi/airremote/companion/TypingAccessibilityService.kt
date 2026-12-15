package com.xiaomi.airremote.companion

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Types Unicode (Arabic) text into the focused field and tracks the
 * foreground app. Must be enabled once in TV Settings > Accessibility.
 */
class TypingAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        // Keep this minimal and never let it throw: if binding fails the
        // system flips the accessibility toggle straight back off.
        instance = this
        // Start the command server slightly later, fully guarded, so a
        // failure there can never break the accessibility binding itself.
        runCatching {
            android.os.Handler(mainLooper).postDelayed({
                runCatching { CompanionService.start(this) }
                    .onFailure {
                        CompanionPrefs.recordError(this, "بدء خادم المرافق", it)
                    }
            }, 500)
        }.onFailure {
            CompanionPrefs.recordError(this, "تفعيل خدمة إمكانية الوصول", it)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.let { foregroundPackage = it }
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * TV Mirror frame: accessibility screenshot as base64 JPEG.
     * Callback receives null when capture is unavailable (DRM apps may
     * block capture; the phone then shows the real reason).
     */
    @android.annotation.SuppressLint("NewApi")
    fun screenshotJpegBase64(callback: (String?) -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            callback(null); return
        }
        runCatching {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(
                        result: ScreenshotResult
                    ) {
                        val bitmap = runCatching {
                            android.graphics.Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer, result.colorSpace
                            )?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        }.getOrNull()
                        result.hardwareBuffer.close()
                        if (bitmap == null) {
                            callback(null); return
                        }
                        val scale = 960f / bitmap.width
                        val scaled = if (scale < 1f) {
                            android.graphics.Bitmap.createScaledBitmap(
                                bitmap,
                                960,
                                (bitmap.height * scale).toInt().coerceAtLeast(1),
                                true
                            )
                        } else bitmap
                        val out = java.io.ByteArrayOutputStream()
                        scaled.compress(
                            android.graphics.Bitmap.CompressFormat.JPEG, 60, out
                        )
                        callback(
                            android.util.Base64.encodeToString(
                                out.toByteArray(), android.util.Base64.NO_WRAP
                            )
                        )
                    }

                    override fun onFailure(errorCode: Int) {
                        callback(null)
                    }
                }
            )
        }.onFailure { callback(null) }
    }

    /** Appends [text] to the focused editable field. Returns success. */
    fun typeText(text: String): Boolean = runCatching { typeTextInternal(text) }.getOrDefault(false)

    private fun typeTextInternal(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditable(root) ?: return false
        val existing = focused.text?.toString().orEmpty()
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                existing + text,
            )
        }
        if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return true
        }
        // Fallback: clipboard + paste (works in most TV search fields).
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("mi-remote", text))
        return focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    /** Deletes [count] characters before the cursor, chat-style. */
    fun deleteLastChars(count: Int): Boolean = runCatching {
        val root = rootInActiveWindow ?: return@runCatching false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditable(root) ?: return@runCatching false
        val existing = focused.text?.toString().orEmpty()
        if (existing.isEmpty()) return@runCatching true
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                existing.dropLast(count.coerceAtLeast(1)),
            )
        }
        focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }.getOrDefault(false)

    /** Real tap at a screen fraction, for apps ignoring mouse clicks. */
    fun tapAt(xFraction: Float, yFraction: Float): Boolean = runCatching {
        val metrics = resources.displayMetrics
        val path = Path().apply {
            moveTo(
                xFraction.coerceIn(0f, 1f) * metrics.widthPixels,
                yFraction.coerceIn(0f, 1f) * metrics.heightPixels
            )
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, null, null)
    }.getOrDefault(false)

    /** Navigation/media keys so the phone works without Bluetooth HID. */
    fun pressKey(name: String): Boolean = runCatching { pressKeyInternal(name) }.getOrDefault(false)

    private fun pressKeyInternal(name: String): Boolean = when (name) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "ok" -> tapCenter()
        "up" -> swipe(0f, 0.35f)
        "down" -> swipe(0f, -0.35f)
        "left" -> swipe(0.35f, 0f)
        "right" -> swipe(-0.35f, 0f)
        "play_pause" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        "next" -> mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        "prev" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        "stop" -> mediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
        else -> false
    }

    /** Horizontal/vertical swipe; dx,dy as fraction of screen (-1..1). */
    fun swipe(dx: Float, dy: Float): Boolean = runCatching { swipeInternal(dx, dy) }.getOrDefault(false)

    private fun swipeInternal(dx: Float, dy: Float): Boolean {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val path = Path().apply {
            moveTo(w / 2, h / 2)
            lineTo(w / 2 + dx * w, h / 2 + dy * h)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 220))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun tapCenter(): Boolean {
        val metrics = resources.displayMetrics
        val path = Path().apply {
            moveTo(metrics.widthPixels / 2f, metrics.heightPixels / 2f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        // Prefer clicking the focused node when available.
        val focused = rootInActiveWindow
            ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused?.isClickable == true &&
            focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) return true
        return dispatchGesture(gesture, null, null)
    }

    private fun mediaKey(code: Int): Boolean {
        val am = getSystemService(android.media.AudioManager::class.java)
            ?: return false
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return true
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findEditable(child)?.let { return it }
        }
        return null
    }

    companion object {
        @Volatile var instance: TypingAccessibilityService? = null
        @Volatile var foregroundPackage: String? = null
    }
}
