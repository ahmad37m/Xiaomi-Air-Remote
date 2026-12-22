package com.xiaomi.airremote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.widget.ImageView
import android.widget.LinearLayout
import java.io.File

/**
 * Favorite-app icons: the cached TV icon when present, otherwise a
 * branded fallback tile. Extracted verbatim from MainActivity;
 * Context extensions, so call sites resolve unchanged.
 */

internal fun Context.shortcutIconFile(packageName: String): File {
    val directory = File(filesDir, "tv_app_icons").apply { mkdirs() }
    val safeName = packageName.replace(Regex("[^A-Za-z0-9_.]"), "_")
    return File(directory, "$safeName.png")
}

internal fun Context.drawableToBitmap(drawable: Drawable): Bitmap {
    if (drawable is BitmapDrawable && drawable.bitmap != null) return drawable.bitmap
    val width = drawable.intrinsicWidth.coerceAtLeast(dp(48))
    val height = drawable.intrinsicHeight.coerceAtLeast(dp(48))
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, canvas.width, canvas.height)
    drawable.draw(canvas)
    return bitmap
}

internal fun Context.appIconView(packageName: String, size: Int): ImageView {
    return ImageView(this).apply {
        val iconFile = shortcutIconFile(packageName)
        // A corrupt or oversized cached icon must never crash
        // the favorites row: fall back to the branded tile.
        val bitmap = runCatching {
            if (iconFile.exists() && iconFile.length() in 1..2_000_000) {
                BitmapFactory.decodeFile(iconFile.absolutePath)
            } else {
                null
            }
        }.getOrNull()
        if (bitmap != null) setImageBitmap(bitmap)
        else setImageBitmap(fallbackIconBitmap(packageName))
        scaleType = ImageView.ScaleType.CENTER_CROP
        // Circular favorite icons with a gold ring, as in the
        // approved picture (the cached TV icon is clipped round).
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(24, 23, 20))
            setStroke(dp(1), goldStroke())
        }
        setPadding(dp(2), dp(2), dp(2), dp(2))
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(
                view: android.view.View,
                outline: android.graphics.Outline
            ) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        clipToOutline = true
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }
}

// Distinctive branded tile used until the real TV icon is fetched
// over ADB/companion and cached: each known app keeps its own
// colour and initial instead of the generic Android icon.
internal fun Context.fallbackIconBitmap(packageName: String): Bitmap {
    val label = shortcutLabel(packageName)
    val side = dp(116)
    val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    fun tile(colors: IntArray) {
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR, colors
        ).apply {
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1), goldStroke())
            setBounds(0, 0, side, side)
        }.draw(canvas)
    }
    fun textPaint(color: Int, size: Float) =
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = size
            typeface = Typeface.DEFAULT_BOLD
            textAlign = android.graphics.Paint.Align.CENTER
        }
    fun centeredText(text: String, y: Float, paint: android.graphics.Paint) {
        canvas.drawText(
            text, side / 2f,
            y - (paint.descent() + paint.ascent()) / 2f, paint
        )
    }
    when {
        packageName.contains("netflix", true) -> {
            tile(intArrayOf(Color.rgb(28, 28, 28), Color.BLACK))
            centeredText(
                "N", side * 0.52f,
                textPaint(Color.rgb(229, 9, 20), side * 0.72f)
            )
        }
        packageName.contains("youtube", true) -> {
            tile(intArrayOf(Color.WHITE, Color.rgb(235, 235, 235)))
            val paint = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG
            ).apply { color = Color.rgb(255, 0, 0) }
            canvas.drawRoundRect(
                android.graphics.RectF(
                    side * 0.16f, side * 0.27f,
                    side * 0.84f, side * 0.73f
                ), dp(14).toFloat(), dp(14).toFloat(), paint
            )
            paint.color = Color.WHITE
            val triangle = android.graphics.Path().apply {
                moveTo(side * 0.43f, side * 0.39f)
                lineTo(side * 0.43f, side * 0.61f)
                lineTo(side * 0.63f, side * 0.50f)
                close()
            }
            canvas.drawPath(triangle, paint)
        }
        packageName.contains("shahid", true) -> {
            tile(
                intArrayOf(
                    Color.rgb(0, 160, 90), Color.rgb(0, 105, 70)
                )
            )
            centeredText(
                "شاهد", side * 0.46f,
                textPaint(Color.WHITE, side * 0.34f)
            )
            centeredText(
                "shahid", side * 0.72f,
                textPaint(Color.WHITE, side * 0.17f)
            )
        }
        packageName.contains("stc", true) ||
            packageName.contains("jawwy", true) ||
            packageName.contains("intigral", true) ||
            packageName.contains("gadm", true) -> {
            tile(
                intArrayOf(
                    Color.rgb(110, 40, 220), Color.rgb(40, 60, 200)
                )
            )
            centeredText(
                "stc", side * 0.46f,
                textPaint(Color.WHITE, side * 0.40f)
            )
            centeredText(
                "TV", side * 0.73f,
                textPaint(Color.WHITE, side * 0.20f)
            )
        }
        else -> {
            tile(intArrayOf(Color.rgb(42, 42, 48), Color.rgb(30, 30, 34)))
            centeredText(
                label.trim().take(1).uppercase().ifEmpty { "▦" },
                side * 0.52f,
                textPaint(RemoteTheme.accent, side * 0.52f)
            )
        }
    }
    return bitmap
}

internal fun Context.shortcutLabel(packageName: String): String {
    val prefs = getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)
    return prefs.getString("tv_label_$packageName", null)
        ?: KnownTvApps.labelFor(packageName)
        ?: packageName.substringAfterLast('.')
}
