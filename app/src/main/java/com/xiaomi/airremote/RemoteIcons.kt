package com.xiaomi.airremote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable

/**
 * Canvas-drawn remote icons, extracted verbatim from MainActivity
 * (same geometry and colors). Context extensions, so existing call
 * sites inside the activity resolve unchanged.
 */

internal fun Context.strokePaint(color: Int, widthDp: Int = 2) =
    android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = dp(widthDp).toFloat()
        strokeCap = android.graphics.Paint.Cap.ROUND
        strokeJoin = android.graphics.Paint.Join.ROUND
    }

internal fun Context.iconBitmap(iconDp: Int, draw: (Canvas, Int) -> Unit): BitmapDrawable {
    val size = dp(iconDp)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    draw(Canvas(bitmap), size)
    return BitmapDrawable(resources, bitmap)
}

/** Circular remote mark beside the app name, as in the design. */
internal fun Context.remoteIconDrawable(iconDp: Int = 30): BitmapDrawable =
    iconBitmap(iconDp) { canvas, size ->
        val paint = strokePaint(RemoteTheme.accent, 2)
        canvas.save()
        canvas.rotate(-24f, size / 2f, size / 2f)
        canvas.drawRoundRect(
            android.graphics.RectF(
                size * 0.36f, size * 0.14f,
                size * 0.64f, size * 0.88f
            ), dp(5).toFloat(), dp(5).toFloat(), paint
        )
        val fill = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG
        ).apply { color = RemoteTheme.accent }
        for (row in 0..2) for (col in 0..1) {
            canvas.drawCircle(
                size * (0.45f + col * 0.10f),
                size * (0.34f + row * 0.16f),
                dp(1).toFloat() + 0.6f, fill
            )
        }
        canvas.restore()
        canvas.drawArc(
            android.graphics.RectF(
                size * 0.58f, size * 0.04f,
                size * 0.94f, size * 0.40f
            ), -70f, 80f, false, paint
        )
        canvas.drawArc(
            android.graphics.RectF(
                size * 0.66f, size * 0.12f,
                size * 0.88f, size * 0.34f
            ), -70f, 80f, false, paint
        )
    }

internal fun Context.shareIconDrawable(iconDp: Int = 26): BitmapDrawable =
    iconBitmap(iconDp) { canvas, size ->
        val paint = strokePaint(RemoteTheme.accent, 2)
        val left = size * 0.24f to size * 0.50f
        val top = size * 0.74f to size * 0.22f
        val bottom = size * 0.74f to size * 0.78f
        canvas.drawLine(left.first, left.second, top.first, top.second, paint)
        canvas.drawLine(left.first, left.second, bottom.first, bottom.second, paint)
        for ((x, y) in listOf(left, top, bottom)) {
            canvas.drawCircle(x, y, size * 0.11f, paint)
        }
    }

internal fun Context.gearIconDrawable(iconDp: Int = 26): BitmapDrawable =
    iconBitmap(iconDp) { canvas, size ->
        val paint = strokePaint(RemoteTheme.accent, 2)
        val c = size / 2f
        for (i in 0 until 8) {
            val angle = Math.toRadians(i * 45.0)
            canvas.drawLine(
                c + (size * 0.30f * kotlin.math.cos(angle)).toFloat(),
                c + (size * 0.30f * kotlin.math.sin(angle)).toFloat(),
                c + (size * 0.42f * kotlin.math.cos(angle)).toFloat(),
                c + (size * 0.42f * kotlin.math.sin(angle)).toFloat(),
                paint
            )
        }
        canvas.drawCircle(c, c, size * 0.27f, paint)
        canvas.drawCircle(c, c, size * 0.10f, paint)
    }

internal fun Context.modeIconDrawable(mode: ControlMode, color: Int): BitmapDrawable =
    iconBitmap(22) { canvas, size ->
        val paint = strokePaint(color, 2)
        val c = size / 2f
        when (mode) {
            ControlMode.TOUCH -> {
                // Finger tapping with radiating arcs.
                canvas.drawLine(c, size * 0.38f, c, size * 0.86f, paint)
                canvas.drawArc(
                    android.graphics.RectF(
                        c - size * 0.16f, size * 0.30f,
                        c + size * 0.16f, size * 0.62f
                    ), 180f, 180f, false, paint
                )
                canvas.drawArc(
                    android.graphics.RectF(
                        size * 0.18f, size * 0.04f,
                        size * 0.82f, size * 0.52f
                    ), 200f, 140f, false, paint
                )
            }
            ControlMode.NAV -> {
                // D-pad cross.
                canvas.drawRoundRect(
                    android.graphics.RectF(
                        c - size * 0.16f, size * 0.08f,
                        c + size * 0.16f, size * 0.92f
                    ), dp(4).toFloat(), dp(4).toFloat(), paint
                )
                canvas.drawRoundRect(
                    android.graphics.RectF(
                        size * 0.08f, c - size * 0.16f,
                        size * 0.92f, c + size * 0.16f
                    ), dp(4).toFloat(), dp(4).toFloat(), paint
                )
            }
            ControlMode.AIR -> {
                // Swirl arcs.
                for (i in 0..2) {
                    val inset = size * (0.10f + i * 0.14f)
                    canvas.drawArc(
                        android.graphics.RectF(
                            inset, inset, size - inset, size - inset
                        ), i * 70f, 230f, false, paint
                    )
                }
            }
        }
    }

/** Speaker icon: kind -1 = down, 0 = mute, 1 = up. */
internal fun Context.speakerIconDrawable(iconDp: Int = 26, kind: Int): BitmapDrawable =
    iconBitmap(iconDp) { canvas, size ->
        val paint = strokePaint(RemoteTheme.accent, 2)
        val body = android.graphics.Path().apply {
            moveTo(size * 0.12f, size * 0.40f)
            lineTo(size * 0.30f, size * 0.40f)
            lineTo(size * 0.52f, size * 0.22f)
            lineTo(size * 0.52f, size * 0.78f)
            lineTo(size * 0.30f, size * 0.60f)
            lineTo(size * 0.12f, size * 0.60f)
            close()
        }
        canvas.drawPath(body, paint)
        when (kind) {
            1 -> {
                // Sound waves, as in the picture's rocker speaker.
                canvas.drawArc(
                    android.graphics.RectF(
                        size * 0.52f, size * 0.34f,
                        size * 0.84f, size * 0.66f
                    ), -55f, 110f, false, paint
                )
                canvas.drawArc(
                    android.graphics.RectF(
                        size * 0.58f, size * 0.24f,
                        size * 0.98f, size * 0.76f
                    ), -55f, 110f, false, paint
                )
            }
            -1 -> canvas.drawLine(
                size * 0.66f, size * 0.50f,
                size * 0.88f, size * 0.50f, paint
            )
            else -> {
                canvas.drawLine(
                    size * 0.64f, size * 0.38f,
                    size * 0.88f, size * 0.62f, paint
                )
                canvas.drawLine(
                    size * 0.88f, size * 0.38f,
                    size * 0.64f, size * 0.62f, paint
                )
            }
        }
    }

internal fun Context.bottomIconDrawable(id: String, color: Int): BitmapDrawable =
    iconBitmap(24) { canvas, size ->
        val paint = strokePaint(color, 2)
        val c = size / 2f
        when (id) {
            "home" -> {
                val roof = android.graphics.Path().apply {
                    moveTo(size * 0.14f, size * 0.48f)
                    lineTo(c, size * 0.16f)
                    lineTo(size * 0.86f, size * 0.48f)
                }
                canvas.drawPath(roof, paint)
                canvas.drawRect(
                    size * 0.26f, size * 0.44f,
                    size * 0.74f, size * 0.86f, paint
                )
            }
            "back" -> {
                val chevron = android.graphics.Path().apply {
                    moveTo(size * 0.62f, size * 0.20f)
                    lineTo(size * 0.34f, c)
                    lineTo(size * 0.62f, size * 0.80f)
                }
                canvas.drawPath(chevron, paint)
            }
            "apps" -> {
                for (row in 0..1) for (col in 0..1) {
                    canvas.drawRoundRect(
                        android.graphics.RectF(
                            size * (0.16f + col * 0.38f),
                            size * (0.16f + row * 0.38f),
                            size * (0.46f + col * 0.38f),
                            size * (0.46f + row * 0.38f)
                        ), dp(3).toFloat(), dp(3).toFloat(), paint
                    )
                }
            }
            else -> {
                canvas.drawRoundRect(
                    android.graphics.RectF(
                        size * 0.08f, size * 0.24f,
                        size * 0.92f, size * 0.76f
                    ), dp(4).toFloat(), dp(4).toFloat(), paint
                )
                val fill = android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG
                ).apply { this.color = color }
                for (row in 0..1) for (col in 0..3) {
                    canvas.drawCircle(
                        size * (0.24f + col * 0.17f),
                        size * (0.40f + row * 0.20f),
                        dp(1).toFloat() + 0.5f, fill
                    )
                }
            }
        }
    }

/**
 * Touchpad surface as in the approved design: faint concentric
 * rings, light direction chevrons and a central OK ring. Purely
 * decorative; touch handling is unchanged. It takes the Context
 * explicitly (it was an inner class of the activity before).
 */
internal class TouchPadBackground(
    private val context: Context,
    private val showRings: Boolean = true
) : android.graphics.drawable.Drawable() {
    override fun draw(canvas: Canvas) {
        val rect = android.graphics.RectF(bounds)
        val fill = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG
        ).apply {
            shader = android.graphics.LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                Color.rgb(34, 33, 30), Color.rgb(22, 22, 26),
                android.graphics.Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, context.dp(24).toFloat(), context.dp(24).toFloat(), fill)
        if (!showRings) {
            val plainBorder = context.strokePaint(context.goldStroke(), 1)
            val plainInset = plainBorder.strokeWidth / 2f
            canvas.drawRoundRect(
                android.graphics.RectF(
                    rect.left + plainInset, rect.top + plainInset,
                    rect.right - plainInset, rect.bottom - plainInset
                ), context.dp(24).toFloat(), context.dp(24).toFloat(), plainBorder
            )
            return
        }
        val cx = rect.centerX()
        val cy = rect.centerY()
        val maxR = minOf(rect.width(), rect.height()) * 0.48f
        val ring = context.strokePaint(Color.argb(70, 212, 175, 55), 1)
        for (fraction in listOf(0.98f, 0.80f, 0.62f, 0.44f)) {
            canvas.drawCircle(cx, cy, maxR * fraction, ring)
        }
        val chevron = context.strokePaint(Color.argb(200, 212, 175, 55), 2)
        val d = maxR * 0.86f
        val w = context.dp(9).toFloat()
        fun chev(x: Float, y: Float, dx: Float, dy: Float) {
            canvas.drawLine(x - w * dy, y - w * dx, x + w * dx, y + w * dy, chevron)
            canvas.drawLine(x + w * dy, y + w * dx, x + w * dx, y + w * dy, chevron)
        }
        chev(cx, cy - d, 0f, -1f)
        chev(cx, cy + d, 0f, 1f)
        chev(cx - d, cy, -1f, 0f)
        chev(cx + d, cy, 1f, 0f)
        canvas.drawCircle(cx, cy, context.dp(34).toFloat(), chevron)
        val okPaint = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG
        ).apply {
            color = RemoteTheme.accent
            textSize = context.dp(17).toFloat()
            typeface = Typeface.DEFAULT_BOLD
            textAlign = android.graphics.Paint.Align.CENTER
        }
        canvas.drawText(
            "OK", cx,
            cy - (okPaint.descent() + okPaint.ascent()) / 2f, okPaint
        )
        val border = context.strokePaint(context.goldStroke(), 1)
        val inset = border.strokeWidth / 2f
        canvas.drawRoundRect(
            android.graphics.RectF(
                rect.left + inset, rect.top + inset,
                rect.right - inset, rect.bottom - inset
            ), context.dp(24).toFloat(), context.dp(24).toFloat(), border
        )
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(
        colorFilter: android.graphics.ColorFilter?
    ) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int =
        android.graphics.PixelFormat.TRANSLUCENT
}

/** Power symbol drawn like the original remote: broken circle + stem. */
internal fun Context.powerIconDrawable(
    iconDp: Int = 26,
    color: Int = RemoteTheme.accent
): BitmapDrawable {
    val size = dp(iconDp)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = dp(3).toFloat()
        strokeCap = android.graphics.Paint.Cap.ROUND
    }
    val inset = dp(4).toFloat()
    canvas.drawArc(
        android.graphics.RectF(inset, inset, size - inset, size - inset),
        -55f, 290f, false, paint
    )
    canvas.drawLine(
        size / 2f, dp(2).toFloat(), size / 2f, size * 0.45f, paint
    )
    return BitmapDrawable(resources, bitmap)
}

/**
 * Google Assistant microphone in Google's four colors, close to the
 * original Xiaomi remote button: colored mic capsule, arc and stand.
 */
internal fun Context.assistantIconDrawable(iconDp: Int = 26): BitmapDrawable {
    val size = dp(iconDp)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val cx = size / 2f
    fun paint(color: Int, style: android.graphics.Paint.Style) =
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.style = style
            strokeWidth = dp(2).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
        }
    // Mic capsule split into Google-colored segments.
    val micW = dp(8).toFloat()
    val micTop = dp(2).toFloat()
    val micBottom = size * 0.58f
    val segment = (micBottom - micTop) / 4f
    val colors = listOf(
        Color.rgb(66, 133, 244),   // blue
        Color.rgb(234, 67, 53),    // red
        Color.rgb(251, 188, 5),    // yellow
        Color.rgb(52, 168, 83)     // green
    )
    colors.forEachIndexed { i, color ->
        canvas.drawRoundRect(
            android.graphics.RectF(
                cx - micW / 2, micTop + i * segment,
                cx + micW / 2, micTop + (i + 1) * segment
            ),
            micW / 2, micW / 2,
            paint(color, android.graphics.Paint.Style.FILL)
        )
    }
    // Cradle arc + stand in white/gold like the physical button.
    canvas.drawArc(
        android.graphics.RectF(
            cx - dp(8), size * 0.28f, cx + dp(8), size * 0.78f
        ),
        15f, 150f, false,
        paint(RemoteTheme.white, android.graphics.Paint.Style.STROKE)
    )
    canvas.drawLine(
        cx, size * 0.78f, cx, size * 0.92f,
        paint(RemoteTheme.white, android.graphics.Paint.Style.STROKE)
    )
    canvas.drawLine(
        cx - dp(5), size * 0.92f, cx + dp(5), size * 0.92f,
        paint(RemoteTheme.white, android.graphics.Paint.Style.STROKE)
    )
    return BitmapDrawable(resources, bitmap)
}

/** Cast/screen icon for the header, as in the approved picture. */
internal fun Context.castIconDrawable(iconDp: Int = 26): BitmapDrawable =
    iconBitmap(iconDp) { canvas, size ->
        val paint = strokePaint(RemoteTheme.accent, 2)
        canvas.drawRoundRect(
            android.graphics.RectF(
                size * 0.08f, size * 0.16f,
                size * 0.92f, size * 0.84f
            ), dp(4).toFloat(), dp(4).toFloat(), paint
        )
        val fill = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG
        ).apply { color = RemoteTheme.accent }
        canvas.drawCircle(size * 0.24f, size * 0.68f, dp(2).toFloat(), fill)
        canvas.drawArc(
            android.graphics.RectF(
                size * 0.08f, size * 0.36f,
                size * 0.56f, size * 0.84f
            ), -90f, 90f, false, paint
        )
        canvas.drawArc(
            android.graphics.RectF(
                size * 0.08f, size * 0.20f,
                size * 0.74f, size * 0.86f
            ), -90f, 90f, false, paint
        )
    }

/** Gold chevron for the nav dial, as in the approved picture. */
internal fun Context.chevronIconDrawable(
    direction: String, iconDp: Int = 30
): BitmapDrawable = iconBitmap(iconDp) { canvas, size ->
    val paint = strokePaint(RemoteTheme.accent, 3)
    val c = size / 2f
    val a = size * 0.24f
    val b = size * 0.76f
    val path = android.graphics.Path()
    when (direction) {
        "up" -> {
            path.moveTo(a, b - size * 0.10f)
            path.lineTo(c, a + size * 0.10f)
            path.lineTo(b, b - size * 0.10f)
        }
        "down" -> {
            path.moveTo(a, a + size * 0.10f)
            path.lineTo(c, b - size * 0.10f)
            path.lineTo(b, a + size * 0.10f)
        }
        "left" -> {
            path.moveTo(b - size * 0.10f, a)
            path.lineTo(a + size * 0.10f, c)
            path.lineTo(b - size * 0.10f, b)
        }
        else -> {
            path.moveTo(a + size * 0.10f, a)
            path.lineTo(b - size * 0.10f, c)
            path.lineTo(a + size * 0.10f, b)
        }
    }
    canvas.drawPath(path, paint)
}
