package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * 7-day spend bars (limits-proto `drawBars`, Canvas — no chart library): slim
 * rounded bars fading toward the bottom, grey except today (provider accent
 * with the value above), a dotted average line, and day letters below.
 * Pure geometry lives in `barChart()` (LimitsView.kt, JVM-tested).
 * B10: the avg label sits at the left above the dotted line on a BG pad so it
 * never covers a bar; everything (labels included) draws inside the bounds.
 */
class SpendBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Oldest-first per-day cost, today last; null entry = unpriced day. */
    var dayCosts: List<Double?> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    /** Provider accent for the today bar/label. */
    var accent: Int = Theme.TEXT
        set(value) {
            field = value
            invalidate()
        }

    /** Day labels (6 letters); index 6 is today and renders "Today". */
    var labels: List<String> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    /** "avg $1.25" for the dotted line; empty draws no label. */
    var avgText: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /** Today's value above the last bar; empty draws none. */
    var todayText: String = ""
        set(value) {
            field = value
            invalidate()
        }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val padPaint = Paint()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        pathEffect = DashPathEffect(floatArrayOf(2f, 4f), 0f) // scaled in onDraw
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val chart = barChart(dayCosts)
        val top = px(TOP_DP)
        val labelBaseline = height - px(LABEL_BASE_DP)
        val base = height - px(BOTTOM_DP)
        if (base <= top || width <= 0) return
        val slot = width / 7f
        val bw = minOf(px(BAR_MAX_DP), slot * 0.34f)
        val h = base - top

        linePaint.pathEffect = DashPathEffect(floatArrayOf(px(1.333f), px(2.667f)), 0f)
        if (chart.max > 0.0) {
            val ay = base - h * (chart.avg / chart.max).toFloat()
            linePaint.color = Theme.TAB_DISABLED
            linePaint.strokeWidth = px(0.667f)
            canvas.drawLine(0f, ay, width.toFloat(), ay, linePaint)
            if (avgText.isNotEmpty()) {
                textPaint.color = Theme.TEXT3
                textPaint.textSize = px(CHART_LABEL_DP)
                textPaint.typeface = android.graphics.Typeface.DEFAULT
                textPaint.isFakeBoldText = false
                val ty = ay - px(AVG_LABEL_UP_DP)
                // B10: BG pad behind the label so it never sits on a bar.
                val tw = textPaint.measureText(avgText)
                val pad = px(AVG_PAD_DP)
                rect.set(
                    0f,
                    ty + textPaint.fontMetrics.top - pad,
                    tw + 2 * pad,
                    ty + textPaint.fontMetrics.bottom + pad,
                )
                padPaint.color = Theme.BG
                canvas.drawRect(rect, padPaint)
                canvas.drawText(avgText, pad, ty, textPaint)
            }
        }

        for (i in 0 until 7) {
            val bh = (h * chart.heights[i].toFloat()).coerceAtLeast(px(MIN_BAR_DP))
            val cx = slot * i + slot / 2f
            rect.set(cx - bw / 2f, base - bh, cx + bw / 2f, base)
            val today = i == 6
            val c = if (today) accent else Theme.TAB_DISABLED
            barPaint.shader = LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                c, (c and 0x00FFFFFF) or (FADE_ALPHA shl 24),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRoundRect(rect, bw / 2f, bw / 2f, barPaint)

            textPaint.isFakeBoldText = today
            if (today && todayText.isNotEmpty()) {
                textPaint.color = accent
                textPaint.textSize = px(CAPTION_DP)
                val tw = textPaint.measureText(todayText)
                val tx = (cx - tw / 2f).coerceIn(0f, width - tw)
                canvas.drawText(todayText, tx, base - bh - px(VALUE_UP_DP), textPaint)
            }
            val label = if (today) "Today" else labels.getOrElse(i) { "" }
            if (label.isNotEmpty()) {
                textPaint.color = if (today) Theme.TEXT else Theme.TEXT3
                textPaint.textSize = px(CHART_LABEL_DP)
                val lw = textPaint.measureText(label)
                val lx = (cx - lw / 2f).coerceIn(0f, width - lw)
                canvas.drawText(label, lx, labelBaseline, textPaint)
            }
        }
        textPaint.isFakeBoldText = false
    }

    private fun px(dp: Float): Float = dp * resources.displayMetrics.density

    private companion object {
        const val TOP_DP = 12f          // 36 px (18 CSS)
        const val BOTTOM_DP = 13.333f   // bar base 40 px above bottom (20 CSS)
        const val BAR_MAX_DP = 10.667f  // 32 px (16 CSS)
        const val MIN_BAR_DP = 1.333f   // 4 px (2 CSS)
        const val LABEL_BASE_DP = 2f    // label baseline 6 px above the bottom
        const val AVG_LABEL_UP_DP = 3.333f // avg label 10 px above the line (5 CSS)
        const val AVG_PAD_DP = 1.333f   // BG pad behind the avg label (4 px)
        const val VALUE_UP_DP = 4.667f  // today value 14 px above the bar (7 CSS)
        const val FADE_ALPHA = 0x59     // ~35%
    }
}
