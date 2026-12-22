package com.xiaomi.airremote

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * Shared view-building primitives for the remote UI, extracted
 * verbatim from MainActivity (same sizes, colors and behavior) so
 * the activity keeps only state and wiring. They are Context
 * extensions, so existing call sites inside the activity resolve
 * unchanged through its implicit receiver.
 */

internal fun Context.dp(value: Int): Int =
    (value * resources.displayMetrics.density).toInt()

internal fun Context.shape(
    color: Int,
    radius: Int = 18,
    stroke: Int = 0
): GradientDrawable {
    return GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }
}

/**
 * Button background with the icon drawable centered exactly in the
 * button. A compound drawable on an empty TextView sticks to the
 * start edge in RTL instead of centering, which is what the user saw.
 */
internal fun Context.centeredIconBackground(
    color: Int, stroke: Int, icon: BitmapDrawable,
    radius: Int = 16, iconSize: Int = 26,
    iconTopInsetDp: Int = 0, doubleRing: Boolean = false
): android.graphics.drawable.LayerDrawable {
    icon.gravity = Gravity.CENTER
    val layers = if (doubleRing) {
        // Outer ring + inner disc, like the approved picture's
        // power/assistant circles.
        arrayOf(
            shape(color, radius, stroke),
            shape(color, radius, stroke),
            icon
        )
    } else {
        arrayOf(shape(color, radius, stroke), icon)
    }
    val iconLayer = layers.lastIndex
    return android.graphics.drawable.LayerDrawable(layers).apply {
        if (doubleRing) {
            setLayerInset(1, dp(5), dp(5), dp(5), dp(5))
        }
        if (iconTopInsetDp > 0) {
            // Icon sits above centre so the label can live inside
            // the bottom of the circle, as in the picture.
            setLayerGravity(
                iconLayer, Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
            setLayerInset(iconLayer, 0, dp(iconTopInsetDp), 0, 0)
        } else {
            setLayerGravity(iconLayer, Gravity.CENTER)
        }
        setLayerSize(iconLayer, dp(iconSize), dp(iconSize))
    }
}

internal fun Context.makeText(
    value: String,
    size: Float,
    color: Int = RemoteTheme.white,
    bold: Boolean = false
): TextView {
    return TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        includeFontPadding = false
        setLineSpacing(0f, 1.05f)
        setPadding(0, 0, 0, 0)
        if (bold) setTypeface(null, Typeface.BOLD)
    }
}

internal fun Context.makeButton(
    value: String,
    onClick: () -> Unit
): TextView {
    return makeText(value, 14f, RemoteTheme.white, true).apply {
        background = shape(RemoteTheme.button, 18, goldStroke())
        isClickable = true
        isFocusable = true
        // Ease of use basics: a comfortable thumb target and a
        // light haptic tick confirming the press landed. Long
        // presses elsewhere use the stronger LONG_PRESS feedback.
        minimumHeight = dp(48)
        setOnClickListener { view ->
            view.performHapticFeedback(
                HapticFeedbackConstants.KEYBOARD_TAP
            )
            onClick()
        }
    }
}

internal fun Context.horizontalRow(): LinearLayout {
    return LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
}

internal fun Context.weightedButton(
    parent: LinearLayout,
    value: String,
    weight: Float = 1f,
    onClick: () -> Unit
): TextView {
    val button = makeButton(value, onClick)
    parent.addView(
        button,
        LinearLayout.LayoutParams(0, -1, weight).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        }
    )
    return button
}

internal fun Context.goldStroke(): Int = Color.rgb(133, 106, 44)

/** Every dialog uses the charcoal/gold identity, no exceptions. */
internal fun Context.themedBuilder(): AlertDialog.Builder =
    AlertDialog.Builder(
        android.view.ContextThemeWrapper(this, R.style.MiRemoteDialog)
    )

/** Gold slider, never the system cyan. */
internal fun SeekBar.tintGold(): SeekBar = apply {
    val gold = android.content.res.ColorStateList.valueOf(RemoteTheme.accent)
    progressTintList = gold
    thumbTintList = gold
    progressBackgroundTintList =
        android.content.res.ColorStateList.valueOf(Color.rgb(70, 62, 44))
}

/** Charcoal/gold text field, never light gray or cyan. */
internal fun EditText.styleGold(): EditText = apply {
    setTextColor(RemoteTheme.white)
    setHintTextColor(RemoteTheme.muted)
    backgroundTintList =
        android.content.res.ColorStateList.valueOf(RemoteTheme.accent)
    includeFontPadding = true
}

/**
 * Scroll strip drawn as gold lines only -- no text, no arrows --
 * exactly as the approved example: stacked horizontal lines in
 * the vertical strip, side-by-side vertical lines in the
 * horizontal strip. Drawn on Canvas (thick, centered) instead of
 * text glyphs, which rendered tiny and faint at 11sp.
 */
/** Invisibly widen a slim strip's touch area on every side. */
internal fun Context.expandTouchArea(view: View, extraPx: Int) {
    view.post {
        val parent = view.parent as? View ?: return@post
        val rect = android.graphics.Rect()
        view.getHitRect(rect)
        rect.inset(-extraPx, -extraPx)
        parent.touchDelegate =
            android.view.TouchDelegate(rect, view)
    }
}

internal fun Context.makeScrollLinesView(vertical: Boolean): View {
    return object : View(this) {
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = RemoteTheme.accent
            strokeWidth = dp(3).toFloat()
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (vertical) {
                val count = 10
                val spacing = dp(20).toFloat()
                val halfLength = dp(8).toFloat()
                val centerX = width / 2f
                val firstY = height / 2f - spacing * (count - 1) / 2f
                for (i in 0 until count) {
                    val y = firstY + i * spacing
                    canvas.drawLine(
                        centerX - halfLength, y,
                        centerX + halfLength, y, linePaint
                    )
                }
            } else {
                val count = 17
                val spacing = dp(16).toFloat()
                val halfLength = dp(7).toFloat()
                val centerY = height / 2f
                val firstX = width / 2f - spacing * (count - 1) / 2f
                for (i in 0 until count) {
                    val x = firstX + i * spacing
                    canvas.drawLine(
                        x, centerY - halfLength,
                        x, centerY + halfLength, linePaint
                    )
                }
            }
        }
    }.apply {
        background = shape(Color.rgb(28, 27, 24), 24, goldStroke())
        contentDescription = if (vertical) "تمرير عمودي" else "تمرير أفقي"
    }
}
