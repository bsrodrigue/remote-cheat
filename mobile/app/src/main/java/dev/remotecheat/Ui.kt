package dev.remotecheat

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.LinearGradient
import android.graphics.Shader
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

object Palette {
    const val BG = 0xFF0B1016.toInt()
    const val SURFACE = 0xFF141C25.toInt()
    const val SURFACE2 = 0xFF202C38.toInt()
    const val BORDER = 0xFF30404E.toInt()
    const val TEXT = 0xFFF1F5FC.toInt()
    const val MUTED = 0xFFA1B2C2.toInt()
    const val ACCENT = 0xFF69E5C1.toInt()
    const val LILAC = 0xFFB6AFFE.toInt()
    const val RED = 0xFFFF928A.toInt()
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
    isSingleLine = true
    inputType = input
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

fun Context.iconButton(res: Int, tint: Int, description: String, onClick: () -> Unit) = ImageView(this).apply {
    val sizeDp = 48
    contentDescription = description
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(tint)
    scaleType = ImageView.ScaleType.CENTER
    background = pressable(Color.TRANSPARENT, sizeDp / 2)
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    setOnClickListener { onClick() }
}

fun Context.chip(text: String, iconRes: Int = 0, onClick: () -> Unit) = label(text, 13f).apply {
    gravity = Gravity.CENTER
    minHeight = dp(48)
    background = pressable(Palette.SURFACE, 16, Palette.BORDER)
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

fun Context.action(text: String, primary: Boolean = false, click: () -> Unit) =
    label(text, 15f, if (primary) Palette.BG else Palette.ACCENT, true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = pressable(if (primary) Palette.ACCENT else Palette.SURFACE2, 16)
        setOnClickListener { click() }
    }

fun Context.panel() = vbox().apply {
    val pad = dp(16)
    setPadding(pad, pad, pad, pad)
    background = rounded(Palette.SURFACE, 22, Palette.BORDER)
}

fun View.enter(dx: Int = 0, dy: Int = 10) {
    animate().cancel()
    translationX = context.dp(dx).toFloat()
    translationY = context.dp(dy).toFloat()
    alpha = 0f
    animate().alpha(1f).translationX(0f).translationY(0f).setDuration(240)
        .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)).start()
}

/** A short strip of recent samples. The last point is always on the right. */
class Trace(context: Context) : View(context) {
    var points = emptyList<Double>()
        set(value) { field = value; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var fill: Shader? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (h > 0) fill = LinearGradient(0f, 0f, 0f, h.toFloat(), 0x5069E5C1, 0, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val pad = context.dp(6).toFloat()
        val w = width - 2 * pad
        val h = height - 2 * pad
        paint.shader = null
        paint.color = Palette.BORDER
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        for (i in 0..4) canvas.drawLine(pad, pad+h*i/4, pad+w, pad+h*i/4, paint)
        if (points.isEmpty()) return
        val low = points.min()
        val high = points.max()
        path.reset()
        var y = 0f
        for ((i, v) in points.withIndex()) {
            val x = pad + w * (1f - (points.lastIndex-i) / maxOf(points.lastIndex, 8).toFloat())
            y = pad + h * (if (low == high) 0.5f else ((high-v)/(high-low)).toFloat())
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        paint.color = Palette.ACCENT
        paint.strokeWidth = context.dp(2).toFloat()
        paint.strokeJoin = Paint.Join.ROUND
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(w+pad, y, pad * 0.65f, paint)
        canvas.drawCircle(w+pad, y, pad, paint.apply { color = 0x4469E5C1 })
        path.lineTo(w+pad, height.toFloat())
        path.lineTo(pad + w * (1f - points.lastIndex / maxOf(points.lastIndex, 8).toFloat()), height.toFloat())
        paint.shader = fill
        canvas.drawPath(path, paint)
    }
}
