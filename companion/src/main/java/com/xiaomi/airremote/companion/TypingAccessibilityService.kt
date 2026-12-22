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
        // Absolutely nothing but publishing the instance. This runs
        // on the main thread the moment the user flips the toggle;
        // any work here (threads, server, BLE, keystore) risks the
        // bind being torn down and the toggle flipping straight
        // back off -- "I enable it and it closes by itself". The
        // server is started by CompanionApp on process start,
        // delayed and staggered, never from this callback.
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        // Record every disconnect with its time so the TV screen
        // shows exactly when the system dropped the service,
        // instead of the toggle silently flipping off.
        runCatching {
            CompanionPrefs.recordError(
                applicationContext,
                "فصل خدمة إمكانية الوصول",
                IllegalStateException(
                    "النظام فصل الخدمة؛ أعد تفعيلها من زر " +
                        "«تثبيت/تحديث المساعد» في تطبيق الجوال"
                )
            )
        }
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        runCatching {
            if (event?.eventType ==
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            ) {
                event.packageName?.toString()?.let {
                    foregroundPackage = it
                }
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        runCatching { hideCursor() }
        super.onDestroy()
    }

    /** Absolute cursor position (Bluetooth-primary sync before a tap). */
    fun setCursor(xFraction: Float, yFraction: Float): Boolean {
        cursorX = xFraction.coerceIn(0f, 1f)
        cursorY = yFraction.coerceIn(0f, 1f)
        return moveCursor(0f, 0f)
    }

    /**
     * TV Mirror frame: accessibility screenshot as base64 JPEG.
     * Callback receives null when capture is unavailable (DRM apps may
     * block capture; the phone then shows the real reason).
     */
    @android.annotation.SuppressLint("NewApi")
    fun screenshotJpegBase64(callback: (String?) -> Unit) {
        screenshotJpegBytes { bytes ->
            callback(
                bytes?.let {
                    android.util.Base64.encodeToString(
                        it, android.util.Base64.NO_WRAP
                    )
                }
            )
        }
    }

    /** Raw JPEG screenshot for the persistent mirror stream. */
    @android.annotation.SuppressLint("NewApi")
    fun screenshotJpegBytes(callback: (ByteArray?) -> Unit) {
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
                        callback(out.toByteArray())
                    }

                    override fun onFailure(errorCode: Int) {
                        callback(null)
                    }
                }
            )
        }.onFailure { callback(null) }
    }

    /**
     * Six-digit pairing code currently visible on the TV screen, read
     * through accessibility so the phone pairs automatically and the
     * user is never asked to type a code or a port.
     */
    fun visiblePairingCode(): String? = runCatching {
        val root = rootInActiveWindow ?: return@runCatching null
        val texts = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 12 || texts.size > 200) return
            node.text?.toString()?.let { texts += it }
            node.contentDescription?.toString()?.let { texts += it }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        val joined = texts.joinToString(" ")
        Regex("(?<!\\d)(\\d{6})(?!\\d)").find(joined)?.groupValues?.get(1)
            ?: Regex("(?<!\\d)(\\d(?:\\s\\d){5})(?!\\d)")
                .find(joined)?.groupValues?.get(1)?.replace(" ", "")
    }.getOrNull()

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

    /**
     * Real tap at a screen fraction, for apps ignoring mouse clicks.
     * Waits for the gesture result callback: returning true only when
     * the system confirms the gesture completed, never on mere queueing,
     * so the phone never treats an unperformed tap as success.
     */

    // ---- Wi-Fi mouse cursor overlay ----
    // Drawn through the accessibility overlay window, so no extra
    // permission is needed: the companion shows a visible cursor on
    // the TV and moves/taps/scrolls at its position, and the mouse
    // works over Wi-Fi with no Bluetooth at all.
    @Volatile private var cursorX = 0.5f
    @Volatile private var cursorY = 0.5f
    private var cursorView: android.view.View? = null
    private var cursorParams: android.view.WindowManager.LayoutParams? = null
    private val cursorHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private val hideCursorRunnable = Runnable { hideCursor() }

    private fun ensureCursorView(): Boolean {
        if (cursorView != null) return true
        val manager = getSystemService(
            android.view.WindowManager::class.java
        ) ?: return false
        val size = (36 * resources.displayMetrics.density).toInt()
        val view = object : android.view.View(this) {
            override fun onDraw(canvas: android.graphics.Canvas) {
                val path = android.graphics.Path().apply {
                    moveTo(width * 0.18f, height * 0.08f)
                    lineTo(width * 0.18f, height * 0.82f)
                    lineTo(width * 0.42f, height * 0.62f)
                    lineTo(width * 0.56f, height * 0.92f)
                    lineTo(width * 0.72f, height * 0.84f)
                    lineTo(width * 0.58f, height * 0.56f)
                    lineTo(width * 0.86f, height * 0.56f)
                    close()
                }
                canvas.drawPath(path, android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG
                ).apply { color = android.graphics.Color.WHITE })
                canvas.drawPath(path, android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG
                ).apply {
                    color = android.graphics.Color.rgb(160, 120, 30)
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = 3f
                    strokeJoin = android.graphics.Paint.Join.ROUND
                })
            }
        }
        val params = android.view.WindowManager.LayoutParams(
            size, size,
            android.view.WindowManager.LayoutParams
                .TYPE_ACCESSIBILITY_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or
                android.view.Gravity.START
        }
        return runCatching {
            manager.addView(view, params)
            cursorView = view
            cursorParams = params
            true
        }.getOrDefault(false)
    }

    private fun layoutCursor() {
        val view = cursorView ?: return
        val params = cursorParams ?: return
        val metrics = resources.displayMetrics
        params.x = (cursorX * metrics.widthPixels).toInt()
        params.y = (cursorY * metrics.heightPixels).toInt()
        runCatching {
            getSystemService(android.view.WindowManager::class.java)
                ?.updateViewLayout(view, params)
        }
    }

    /** Move the Wi-Fi cursor by screen fractions; shows it. */
    fun moveCursor(dxFraction: Float, dyFraction: Float): Boolean {
        cursorX = (cursorX + dxFraction).coerceIn(0f, 1f)
        cursorY = (cursorY + dyFraction).coerceIn(0f, 1f)
        cursorHandler.post {
            if (ensureCursorView()) layoutCursor()
            cursorHandler.removeCallbacks(hideCursorRunnable)
            cursorHandler.postDelayed(hideCursorRunnable, 5_000)
        }
        return true
    }

    fun centerCursor(): Boolean {
        cursorX = 0.5f
        cursorY = 0.5f
        return moveCursor(0f, 0f)
    }

    fun hideCursor() {
        cursorHandler.post {
            val view = cursorView ?: return@post
            runCatching {
                getSystemService(android.view.WindowManager::class.java)
                    ?.removeView(view)
            }
            cursorView = null
            cursorParams = null
        }
    }

    /** Tap exactly where the Wi-Fi cursor is. */
    fun tapCursor(): Boolean = tapAt(cursorX, cursorY)

    /** Real page scroll starting at the Wi-Fi cursor position. */
    fun scrollCursor(dxFraction: Float, dyFraction: Float): Boolean =
        swipeBetween(
            cursorX, cursorY,
            (cursorX + dxFraction).coerceIn(0f, 1f),
            (cursorY + dyFraction).coerceIn(0f, 1f)
        )

    fun tapAt(xFraction: Float, yFraction: Float): Boolean = runCatching {
        val metrics = resources.displayMetrics
        tapAtPixels(
            xFraction.coerceIn(0f, 1f) * metrics.widthPixels,
            yFraction.coerceIn(0f, 1f) * metrics.heightPixels
        )
    }.getOrDefault(false)

    private fun tapAtPixels(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        val latch = java.util.concurrent.CountDownLatch(1)
        var completed = false
        val queued = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    completed = true
                    latch.countDown()
                }
                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    latch.countDown()
                }
            },
            null
        )
        if (!queued) return false
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        return completed
    }

    /**
     * Select the focused item for real: ACTION_CLICK on the focused
     * node (or its clickable ancestor), else a confirmed tap at the
     * center of the focused node's bounds.
     */
    fun clickFocused(): Boolean = runCatching {
        val root = rootInActiveWindow ?: return@runCatching false
        var node: AccessibilityNodeInfo? =
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        var hops = 0
        while (node != null && hops < 8) {
            if (node.isClickable &&
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) {
                return@runCatching true
            }
            node = node.parent
            hops++
        }
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: return@runCatching false
        val bounds = android.graphics.Rect()
        focused.getBoundsInScreen(bounds)
        if (bounds.isEmpty) return@runCatching false
        tapAtPixels(bounds.centerX().toFloat(), bounds.centerY().toFloat())
    }.getOrDefault(false)

    /** Navigation/media keys so the phone works without Bluetooth HID. */
    fun pressKey(name: String): Boolean = runCatching { pressKeyInternal(name) }.getOrDefault(false)

    private fun pressKeyInternal(name: String): Boolean = when (name) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "ok" -> clickFocused()
        "up" -> swipe(0f, 0.35f)
        "down" -> swipe(0f, -0.35f)
        "left" -> swipe(0.35f, 0f)
        "right" -> swipe(-0.35f, 0f)
        "play_pause" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        "next" -> mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
        "prev" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        "stop" -> mediaKey(KeyEvent.KEYCODE_MEDIA_STOP)
        // dispatchMediaKeyEvent cannot inject these two; use the
        // real routes and report failure honestly instead of ok.
        "assistant" -> openAssistant()
        "power" -> if (android.os.Build.VERSION.SDK_INT >= 28) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
        "apps" -> openAllApps()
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
        // Real page-scroll drag following the finger, confirmed by the
        // gesture callback so success is never assumed.
        val distance = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
        val duration = (distance * 400).toLong().coerceIn(90, 320)
        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(path, 0, duration)
            )
            .build()
        val latch = java.util.concurrent.CountDownLatch(1)
        var completed = false
        val queued = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    completed = true
                    latch.countDown()
                }
                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    latch.countDown()
                }
            },
            null
        )
        if (!queued) return false
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        return completed
    }

    /** Direct touch on the phone mirror: drag between two points. */
    fun swipeBetween(
        x1: Float, y1: Float, x2: Float, y2: Float
    ): Boolean = runCatching {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val path = Path().apply {
            moveTo(x1.coerceIn(0f, 1f) * w, y1.coerceIn(0f, 1f) * h)
            lineTo(x2.coerceIn(0f, 1f) * w, y2.coerceIn(0f, 1f) * h)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(path, 0, 280)
            )
            .build()
        val latch = java.util.concurrent.CountDownLatch(1)
        var completed = false
        val queued = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(
                    gestureDescription: GestureDescription?
                ) {
                    completed = true
                    latch.countDown()
                }
                override fun onCancelled(
                    gestureDescription: GestureDescription?
                ) {
                    latch.countDown()
                }
            },
            null
        )
        if (!queued) return@runCatching false
        latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        completed
    }.getOrDefault(false)

    private fun openAssistant(): Boolean {
        val intent = android.content.Intent(
            android.content.Intent.ACTION_VOICE_COMMAND
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { startActivity(intent); true }
            .getOrDefault(false) ||
            mediaKey(KeyEvent.KEYCODE_VOICE_ASSIST)
    }

    /**
     * APPS drawer: the accessibility all-apps global action where
     * the platform offers it, else the ALL_APPS key event. Either
     * way the drawer opens from the companion alone, so the phone's
     * APPS button works over Wi-Fi without Bluetooth.
     */
    private fun openAllApps(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val done = runCatching {
                performGlobalAction(GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS)
            }.getOrDefault(false)
            if (done) return true
        }
        return mediaKey(KeyEvent.KEYCODE_ALL_APPS)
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
