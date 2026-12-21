package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.data.BgKind
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import android.view.ViewGroup

/**
 * Minimal monitor outline (screen + stand) drawn on a canvas, with an
 * optional filled play mark (the v3 "Show on PC" glyph). Also the toast icon.
 */
class MonitorIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var strokeColor: Int = Theme.TEXT2
        set(value) {
            field = value
            invalidate()
        }

    var playMark: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Theme.dp(1, this@MonitorIconView).toFloat()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tri = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val inset = paint.strokeWidth / 2f
        val stand = h * 0.24f
        val screenBottom = h - stand
        paint.color = strokeColor
        fill.color = strokeColor
        canvas.drawRoundRect(
            inset, inset, w - inset, screenBottom,
            w * 0.14f, w * 0.14f, paint,
        )
        canvas.drawLine(w / 2f, screenBottom, w / 2f, h - inset, paint)
        canvas.drawLine(w * 0.28f, h - inset, w * 0.72f, h - inset, paint)
        if (playMark) {
            val sw = w - 2 * inset
            val sh = screenBottom - inset
            tri.reset()
            tri.moveTo(inset + sw * 0.389f, inset + sh * 0.29f)
            tri.lineTo(inset + sw * 0.611f, inset + sh * 0.5f)
            tri.lineTo(inset + sw * 0.389f, inset + sh * 0.71f)
            tri.close()
            canvas.drawPath(tri, fill)
        }
    }
}

/** Power / X / check / list glyphs for the action buttons (24-box paths, scaled). */
class GlyphView @JvmOverloads constructor(
    context: Context,
    val glyph: Glyph,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class Glyph { POWER, CLOSE, CHECK, LIST }

    var strokeColor: Int = Theme.TEXT
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arc = RectF()
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        val k = s / 24f
        paint.color = strokeColor
        fill.color = strokeColor
        when (glyph) {
            Glyph.POWER -> {
                paint.strokeWidth = 2.2f * k
                canvas.drawLine(12f * k, 3f * k, 12f * k, 11f * k, paint)
                arc.set(4f * k, 4.5f * k, 20f * k, 20.5f * k)
                canvas.drawArc(arc, -47.5f, 275f, false, paint)
            }
            Glyph.CLOSE -> {
                paint.strokeWidth = 2.2f * k
                canvas.drawLine(6f * k, 6f * k, 18f * k, 18f * k, paint)
                canvas.drawLine(18f * k, 6f * k, 6f * k, 18f * k, paint)
            }
            Glyph.CHECK -> {
                paint.strokeWidth = 2.4f * k
                path.reset()
                path.moveTo(5f * k, 12.5f * k)
                path.lineTo(9.5f * k, 17f * k)
                path.lineTo(19f * k, 7.5f * k)
                canvas.drawPath(path, paint)
            }
            Glyph.LIST -> {
                // G8 Sessions button: 3 lines + 3 dots (v4 prototype list icon).
                paint.strokeWidth = 2.2f * k
                for (y in floatArrayOf(6f, 12f, 18f)) {
                    canvas.drawLine(9f * k, y * k, 20f * k, y * k, paint)
                    canvas.drawCircle(4.5f * k, y * k, 1.4f * k, fill)
                }
            }
        }
    }
}

