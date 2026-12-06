package com.philipthamm.networkcheck

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal const val BG = 0xff101719.toInt()
internal const val PANEL = 0xff192427.toInt()
internal const val PAPER = 0xffeef6f2.toInt()
internal const val MUTED = 0xffaebfba.toInt()
internal const val MINT = 0xff90e9c3.toInt()
internal const val RED = 0xffffa69d.toInt()
internal const val AMBER = 0xffffd383.toInt()

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

internal fun Context.line() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

internal fun Context.text(value: String, size: Float, color: Int = PAPER, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

internal fun Context.panel(color: Int, radius: Int) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
}

internal fun Context.ripple(color: Int, radius: Int) =
    RippleDrawable(ColorStateList.valueOf(0x278ce9c3), panel(color, radius), panel(Color.WHITE, radius))

internal fun Context.iconButton(icon: Int, label: String, action: () -> Unit) =
    ImageButton(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(MINT)
        background = ripple(PANEL, 16)
        contentDescription = label
        tooltipText = label
        setOnClickListener { action() }
    }

internal fun View.padding(horizontal: Int, vertical: Int) {
    setPadding(context.dp(horizontal), context.dp(vertical), context.dp(horizontal), context.dp(vertical))
}
