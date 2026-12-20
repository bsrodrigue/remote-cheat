package dev.remotecheat

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Dark, warm palette. Views are built in code: no XML layouts, no libraries. */
object Palette {
    const val BG = 0xFF1F1E1D.toInt()
    const val SURFACE = 0xFF2A2927.toInt()
    const val SURFACE2 = 0xFF393734.toInt()
    const val BORDER = 0xFF45423E.toInt()
    const val TEXT = 0xFFEDEBE6.toInt()
    const val MUTED = 0xFF9E9B94.toInt()
    const val ACCENT = 0xFFD97757.toInt()
    const val GREEN = 0xFF8CC084.toInt()
    const val RED = 0xFFE8806C.toInt()
}

const val NUMBER_INPUT = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD // text keyboard with a digit row: values need "..", "~", "-"

fun Context.dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).toInt()

fun Context.rounded(fill: Int, radiusDp: Number, stroke: Int = 0) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dp(radiusDp).toFloat()
    if (stroke != 0) setStroke(dp(1), stroke)
}

fun Context.pressable(fill: Int, radiusDp: Number, stroke: Int = 0): Drawable =
    RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), rounded(fill, radiusDp, stroke), rounded(Color.WHITE, radiusDp))

fun Context.lp(
    w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, weight: Float = 0f, gravity: Int = Gravity.NO_GRAVITY,
    l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0,
) = LinearLayout.LayoutParams(w, h, weight).apply {
    setMargins(dp(l), dp(t), dp(r), dp(b))
    this.gravity = gravity
}

fun Context.vbox() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

fun Context.hbox() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

fun Context.label(
    text: CharSequence = "", size: Float = 15f, color: Int = Palette.TEXT, bold: Boolean = false, mono: Boolean = false,
) = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(color)
    typeface = when {
        mono -> Typeface.MONOSPACE
        bold -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
        else -> Typeface.DEFAULT
    }
}

fun Context.field(hint: String, initial: String?, input: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
    this.hint = hint
    setText(initial)
    inputType = input
    isSingleLine = true
    textSize = 15f
    setTextColor(Palette.TEXT)
    setHintTextColor(Palette.MUTED)
    background = rounded(Palette.SURFACE2, 12)
    setPadding(dp(14), dp(11), dp(14), dp(11))
}

fun Context.icon(res: Int, tint: Int, sizeDp: Int = 24) = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(tint)
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

fun Context.iconButton(res: Int, tint: Int, sizeDp: Int = 44, onClick: () -> Unit) = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(tint)
    scaleType = ImageView.ScaleType.CENTER
    background = pressable(Color.TRANSPARENT, sizeDp / 2)
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    setOnClickListener { onClick() }
}

fun Context.chip(text: String, iconRes: Int = 0, onClick: () -> Unit) = label(text, 13f).apply {
    background = pressable(Palette.SURFACE, 18, Palette.BORDER)
    setPadding(dp(14), dp(8), dp(14), dp(8))
    if (iconRes != 0) {
        val d = getDrawable(iconRes)!!.mutate().apply { setBounds(0, 0, dp(15), dp(15)); setTint(Palette.ACCENT) }
        setCompoundDrawablesRelative(d, null, null, null)
        compoundDrawablePadding = dp(6)
    }
    setOnClickListener { onClick() }
}

fun Context.divider() = View(this).apply {
    setBackgroundColor(Palette.BORDER)
    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, 1)
}

fun Context.lpWrap(gravity: Int = Gravity.NO_GRAVITY, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
    lp(WRAP_CONTENT, WRAP_CONTENT, gravity = gravity, l = l, t = t, r = r, b = b)
