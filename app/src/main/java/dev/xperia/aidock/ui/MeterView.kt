package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * One limit meter (limits-proto `.track`): a 6 px track with quarter marks at
 * 25/50/75%, a gradient used fill with glow, a faint projected segment ending
 * in a hollow dot, and a short even-pace tick above the line. Pure row maths
 * lives in LimitsView.kt (JVM-tested); this view only draws what it is told.
 * B2: fixed canvas height — WRAP_CONTENT measured 0 and nothing rendered.
 * D3: track top sits at METER_TRACK_TOP_DP from the content top (the 16 px
 * tick overhang); content = 16 + 6 + 6 = 28 px so the 14 px end dot and the
 * 6 px quarter-mark overhang never clip. G1: the canvas is the content plus
 * METER_GLOW_PAD_DP of glow room on each side — the used-fill shadow is
 * clipped to this view (software layer) and needs that room to fade out
 * without a cut-off edge.
 */
class MeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 0..100 used percent. */
    var usedPercent = 0f
        set(value) {
            field = value.coerceIn(0f, 100f)
            invalidate()
        }

    /** 0..100 projected percent at reset; null draws no projection. */
    var projectedPercent: Float? = null
        set(value) {
            field = value?.coerceIn(0f, 100f)
            invalidate()
        }

    /** 0..100 even-pace (elapsed) percent; null draws no tick. */
    var pacePercent: Float? = null
        set(value) {
            field = value?.coerceIn(0f, 100f)
            invalidate()
        }

    /** Level colour of the used fill: green/amber/red. */
    var levelColor: Int = Theme.GREEN
        set(value) {
            field = value
            invalidate()
        }

    /** Projection reaches 100 before reset: red segment and end dot. */
    var projectedHitsLimit = false
        set(value) {
            field = value
            invalidate()
        }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val usedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val projPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val endFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val endStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val rect = RectF()

    init {
        // The used-fill glow (shadow layer) needs software rendering.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // B2: real fixed height; G1: content + glow room on each side.
        val h = (px(METER_HEIGHT_DP + 2 * METER_GLOW_PAD_DP) + 0.5f).toInt()
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    override fun onDraw(canvas: Canvas) {
        val trackH = px(METER_TRACK_DP)
        val inset = px(END_DOT_DP) / 2f
        val usable = width - 2 * inset
        if (usable <= 0f) return
        // D3: known offset from the content top (tick overhang above the track),
        // G1: plus the glow room above it.
        val top = px(METER_TRACK_TOP_DP + METER_GLOW_PAD_DP)
        val bottom = top + trackH
        val cy = top + trackH / 2f

        // Quarter marks behind the track.
        markPaint.color = Theme.SECTION_RULE
        markPaint.strokeWidth = px(MARK_W_DP)
        val markTop = top - px(METER_BOTTOM_OVER_DP)
        val markBottom = bottom + px(METER_BOTTOM_OVER_DP)
        for (q in intArrayOf(25, 50, 75)) {
            val x = inset + usable * q / 100f
            canvas.drawLine(x, markTop, x, markBottom, markPaint)
        }

        trackPaint.color = Theme.DIVIDER
        rect.set(inset, top, width - inset, bottom)
        canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, trackPaint)

        val usedX = inset + usable * usedPercent / 100f
        val proj = projectedPercent
        val projColor = if (projectedHitsLimit) Theme.RED else levelColor

        if (proj != null && proj > usedPercent) {
            projPaint.color = projColor
            projPaint.alpha = PROJ_ALPHA
            rect.set(usedX, top, inset + usable * proj / 100f, bottom)
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, projPaint)
        }

        if (usedPercent > 0f) {
            usedPaint.shader = LinearGradient(
                0f, 0f, usedX, 0f,
                (levelColor and 0x00FFFFFF) or (USED_START_ALPHA shl 24),
                levelColor,
                Shader.TileMode.CLAMP,
            )
            usedPaint.setShadowLayer(px(GLOW_DP), 0f, 0f, (levelColor and 0x00FFFFFF) or (GLOW_ALPHA shl 24))
            rect.set(inset, top, usedX, bottom)
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, usedPaint)
        }

        if (proj != null) {
            val endX = inset + usable * proj / 100f
            val r = px(END_DOT_DP) / 2f
            endFillPaint.color = Theme.BG
            canvas.drawCircle(endX, cy, r, endFillPaint)
            endStrokePaint.color = projColor
            endStrokePaint.strokeWidth = px(END_STROKE_DP)
            canvas.drawCircle(endX, cy, r, endStrokePaint)
        }

        pacePercent?.let { pace ->
            val x = inset + usable * pace / 100f
            tickPaint.color = Theme.TEXT2
            tickPaint.strokeWidth = px(PACE_TICK_W_DP)
            val gap = px(TICK_GAP_DP)
            canvas.drawLine(x, top - gap - px(PACE_TICK_H_DP), x, top - gap, tickPaint)
        }
    }

    private fun px(dp: Float): Float = dp * resources.displayMetrics.density

    private companion object {
        const val MARK_W_DP = 0.667f         // quarter mark width (2 px, 1 CSS)
        const val END_STROKE_DP = 1f         // end dot ring (3 px, 1.5 CSS)
        const val GLOW_DP = 8f               // used-fill glow (24 px, 12 CSS)
        const val PROJ_ALPHA = 71            // ~28%
        const val USED_START_ALPHA = 0x66
        const val GLOW_ALPHA = 0x40
    }
}
