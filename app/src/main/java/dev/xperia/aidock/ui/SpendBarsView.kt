package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * 7-day spend bars (limits-proto `drawBars`, Canvas — no chart library): slim
 * rounded bars fading toward the bottom, grey except today (provider accent
 * with the value above), a dotted average line, and day letters below.
 * Pure geometry lives in `barChart()` (LimitsView.kt, JVM-tested).
 * B10: the avg label sits at the left above the dotted line on a BG pad so it
 * never covers a bar; everything (labels included) draws inside the bounds.
 *
 * F8: setters diff a normalised [BarsDrawState] and skip unchanged updates
 * ([DrawGate]); onDraw reuses a [BarsLayout] cached by (width, height,
 * displayed data), a cached dash effect, cached measured label widths and
 * per-bar fade shaders rebuilt only when a bar's rect or colour changes. The
 * static bars therefore draw independently of the labels.
 */
class SpendBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Oldest-first per-day cost, today last; null entry = unpriced day. */
    var dayCosts: List<Double?> = emptyList()
        set(value) {
            field = value
            applyDrawState()
        }

    /** Provider accent for the today bar/label. */
    var accent: Int = Theme.TEXT
        set(value) {
            field = value
            applyDrawState()
        }

    /** Day labels (6 letters); index 6 is today and renders "Today". */
    var labels: List<String> = emptyList()
        set(value) {
            field = value
            applyDrawState()
        }

    /** "avg $1.25" for the dotted line; empty draws no label. */
    var avgText: String = ""
        set(value) {
            field = value
            applyDrawState()
        }

    /** Today's value above the last bar; empty draws none. */
    var todayText: String = ""
        set(value) {
            field = value
            applyDrawState()
        }

    /** Displayed result only — an identical update never invalidates. */
    private val gate = DrawGate(BarsDrawState(emptyList(), Theme.TEXT, emptyList(), "", ""))

    private fun applyDrawState() {
        val next = BarsDrawState(dayCosts, accent, labels, avgText, todayText)
        if (gate.update(next)) invalidate()
    }

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val padPaint = Paint()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    // F8: cached draw resources. The layout (geometry + measured widths) is
    // keyed by (width, height, density, displayed data); bar shaders are keyed
    // per bar by (rect, colour), so a label-only change never rebuilds them.
    private val layoutCache = KeyedCache<BarsKey, BarsLayout?> { key ->
        val density = Float.fromBits(key.densityBits)
        textPaint.textSize = CHART_LABEL_DP * density
        textPaint.typeface = Typeface.DEFAULT
        textPaint.isFakeBoldText = false
        val fm = textPaint.fontMetrics
        barsLayout(
            width = key.widthPx,
            height = key.heightPx,
            density = density,
            state = key.state,
            fontTop = fm.top,
            fontBottom = fm.bottom,
        ) { text, sizePx, bold ->
            textPaint.textSize = sizePx
            textPaint.typeface = Typeface.DEFAULT
            textPaint.isFakeBoldText = bold
            textPaint.measureText(text)
        }
    }
    private val barShaderSlots = ShaderSlots<BarShaderKey>(7)
    private val barShaders = arrayOfNulls<LinearGradient>(7)
    // onDraw allocates nothing: [layoutKey] and [barShaderKeys] are the last
    // keys (replaced, never mutated, on change) and the layout key's state is
    // the gate's normalised [BarsDrawState].
    private var layoutKey: BarsKey? = null
    private val barShaderKeys = arrayOfNulls<BarShaderKey>(7)
    private var dashA = Float.NaN
    private var dashEffect: DashPathEffect? = null

    /** The dotted-line dash effect depends only on density. */
    private fun dash(a: Float, b: Float): DashPathEffect {
        val cached = dashEffect
        if (cached != null && dashA == a) return cached
        val built = DashPathEffect(floatArrayOf(a, b), 0f)
        dashEffect = built
        dashA = a
        return built
    }

    override fun onDraw(canvas: Canvas) {
        // The gate's state is the normalised displayed result (equal content),
        // so drawing never rebuilds one per draw.
        val state = gate.state ?: return
        val densityBits = resources.displayMetrics.density.toBits()
        val prevLayoutKey = layoutKey
        if (prevLayoutKey == null || prevLayoutKey.widthPx != width ||
            prevLayoutKey.heightPx != height || prevLayoutKey.densityBits != densityBits ||
            prevLayoutKey.state != state
        ) {
            layoutKey = BarsKey(width, height, densityBits, state)
        }
        val l = layoutCache.get(layoutKey ?: return) ?: return

        val avgY = l.avgY
        if (avgY != null) {
            linePaint.color = Theme.TAB_DISABLED
            linePaint.strokeWidth = l.lineWidth
            linePaint.pathEffect = dash(l.dashA, l.dashB)
            canvas.drawLine(0f, avgY, width.toFloat(), avgY, linePaint)
        }
        val avgPad = l.avgPad
        if (avgPad != null) {
            // B10: BG pad behind the label so it never sits on a bar.
            padPaint.color = Theme.BG
            canvas.drawRect(avgPad.left, avgPad.top, avgPad.right, avgPad.bottom, padPaint)
        }
        val avgLabel = l.avgText
        if (avgLabel != null) drawText(canvas, avgLabel)

        for (i in 0 until 7) {
            val e = l.bars[i]
            val b = e.box
            val prevKey = barShaderKeys[i]
            if (prevKey == null || prevKey.topBits != b.top.toBits() ||
                prevKey.bottomBits != b.bottom.toBits() || prevKey.color != b.color
            ) {
                val sKey = BarShaderKey(b.top.toBits(), b.bottom.toBits(), b.color)
                barShaderKeys[i] = sKey
                if (barShaderSlots.needsRebuild(i, sKey)) {
                    barShaders[i] = LinearGradient(
                        0f, b.top, 0f, b.bottom,
                        b.color, (b.color and 0x00FFFFFF) or (FADE_ALPHA shl 24),
                        Shader.TileMode.CLAMP,
                    )
                }
            }
            barPaint.shader = barShaders[i]
            rect.set(b.left, b.top, b.right, b.bottom)
            canvas.drawRoundRect(rect, l.barW / 2f, l.barW / 2f, barPaint)
            val valueText = e.valueText
            if (valueText != null) drawText(canvas, valueText)
            val labelText = e.labelText
            if (labelText != null) drawText(canvas, labelText)
        }
        textPaint.isFakeBoldText = false
    }

    private fun drawText(canvas: Canvas, t: TextDraw) {
        textPaint.color = t.color
        textPaint.textSize = t.sizePx
        textPaint.typeface = Typeface.DEFAULT
        textPaint.isFakeBoldText = t.bold
        canvas.drawText(t.text, t.x, t.y, textPaint)
    }
}

// ------------------------------ pure chart helpers (JVM, no Robolectric)

// F8 chart geometry (device px at density 1; see limits-proto `drawBars`).
private const val TOP_DP = 12f          // 36 px (18 CSS)
private const val BOTTOM_DP = 13.333f   // bar base 40 px above bottom (20 CSS)
private const val BAR_MAX_DP = 10.667f  // 32 px (16 CSS)
private const val MIN_BAR_DP = 1.333f   // 4 px (2 CSS)
private const val LABEL_BASE_DP = 2f    // label baseline 6 px above the bottom
private const val AVG_LABEL_UP_DP = 3.333f // avg label 10 px above the line (5 CSS)
private const val AVG_PAD_DP = 1.333f   // BG pad behind the avg label (4 px)
private const val VALUE_UP_DP = 4.667f  // today value 14 px above the bar (7 CSS)
private const val FADE_ALPHA = 0x59     // ~35%
private const val DASH_A_DP = 1.333f    // dotted avg line: 4 px on
private const val DASH_B_DP = 2.667f    // 8 px off
private const val LINE_W_DP = 0.667f    // avg line width (2 px)

/** Everything [SpendBarsView] paints. */
data class BarsDrawState(
    val dayCosts: List<Double?>,
    val accent: Int,
    val labels: List<String>,
    val avgText: String,
    val todayText: String,
)

/** Chart cache key: size + density + displayed data. */
data class BarsKey(
    val widthPx: Int,
    val heightPx: Int,
    val densityBits: Int,
    val state: BarsDrawState,
)

/** One precomputed text draw. */
data class TextDraw(
    val text: String,
    val x: Float,
    val y: Float,
    val sizePx: Float,
    val color: Int,
    val bold: Boolean,
)

/** One bar's rounded rect + fade colour. */
data class BarBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val color: Int,
)

/** Bar rect plus the texts that draw around it, in draw order. */
data class BarEntry(val box: BarBox, val valueText: TextDraw?, val labelText: TextDraw?)

/** BG pad behind the avg label (B10). */
data class PadBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * Everything onDraw needs, precomputed: chart geometry, the dotted line, the
 * avg pad and every text position. Measured label widths live here, so they
 * are cached by the same (width, height, displayed data) key as the geometry.
 */
data class BarsLayout(
    val top: Float,
    val base: Float,
    val labelBaseline: Float,
    val slot: Float,
    val barW: Float,
    val bars: List<BarEntry>,
    val avgY: Float?,
    val avgPad: PadBox?,
    val avgText: TextDraw?,
    val dashA: Float,
    val dashB: Float,
    val lineWidth: Float,
)

/** Bar fade shader parameters. */
data class BarShaderKey(val topBits: Int, val bottomBits: Int, val color: Int)

/** Recomputes only when the key changes; [computes] counts rebuilds. */
class KeyedCache<K : Any, V>(private val compute: (K) -> V) {
    var computes = 0
        private set
    private var key: K? = null
    private var value: V? = null
    private var has = false

    @Suppress("UNCHECKED_CAST")
    fun get(k: K): V {
        if (has && k == key) return value as V
        val v = compute(k)
        computes++
        key = k
        value = v
        has = true
        return v
    }
}

/**
 * Pure chart layout — geometry, per-bar rects/colours and text draws — rebuilt
 * only when (width, height, density, displayed data) change. `measure` supplies
 * text widths and `fontTop`/`fontBottom` the avg-label font metrics, so the
 * whole result is cacheable without touching Paint.
 */
fun barsLayout(
    width: Int,
    height: Int,
    density: Float,
    state: BarsDrawState,
    fontTop: Float,
    fontBottom: Float,
    measure: (text: String, sizePx: Float, bold: Boolean) -> Float,
): BarsLayout? {
    fun px(dp: Float): Float = dp * density
    val chart = barChart(state.dayCosts)
    val top = px(TOP_DP)
    val labelBaseline = height - px(LABEL_BASE_DP)
    val base = height - px(BOTTOM_DP)
    if (base <= top || width <= 0) return null
    val slot = width / 7f
    val bw = minOf(px(BAR_MAX_DP), slot * 0.34f)
    val h = base - top

    var avgY: Float? = null
    var avgPad: PadBox? = null
    var avgLabel: TextDraw? = null
    if (chart.max > 0.0) {
        val ay = base - h * (chart.avg / chart.max).toFloat()
        avgY = ay
        if (state.avgText.isNotEmpty()) {
            val sizePx = px(CHART_LABEL_DP)
            val ty = ay - px(AVG_LABEL_UP_DP)
            val tw = measure(state.avgText, sizePx, false)
            val pad = px(AVG_PAD_DP)
            avgPad = PadBox(0f, ty + fontTop - pad, tw + 2 * pad, ty + fontBottom + pad)
            avgLabel = TextDraw(state.avgText, pad, ty, sizePx, Theme.TEXT3, false)
        }
    }

    val bars = ArrayList<BarEntry>(7)
    for (i in 0 until 7) {
        val bh = (h * chart.heights[i].toFloat()).coerceAtLeast(px(MIN_BAR_DP))
        val cx = slot * i + slot / 2f
        val today = i == 6
        val c = if (today) state.accent else Theme.TAB_DISABLED
        val box = BarBox(cx - bw / 2f, base - bh, cx + bw / 2f, base, c)

        var valueText: TextDraw? = null
        if (today && state.todayText.isNotEmpty()) {
            val sizePx = px(CAPTION_DP)
            val tw = measure(state.todayText, sizePx, true)
            val tx = (cx - tw / 2f).coerceIn(0f, width - tw)
            valueText = TextDraw(state.todayText, tx, base - bh - px(VALUE_UP_DP), sizePx, state.accent, true)
        }

        var labelText: TextDraw? = null
        val label = if (today) I18n.t.todayBar else state.labels.getOrElse(i) { "" }
        if (label.isNotEmpty()) {
            val sizePx = px(CHART_LABEL_DP)
            val lw = measure(label, sizePx, today)
            val lx = (cx - lw / 2f).coerceIn(0f, width - lw)
            labelText = TextDraw(label, lx, labelBaseline, sizePx, if (today) Theme.TEXT else Theme.TEXT3, today)
        }
        bars += BarEntry(box, valueText, labelText)
    }

    return BarsLayout(
        top = top,
        base = base,
        labelBaseline = labelBaseline,
        slot = slot,
        barW = bw,
        bars = bars,
        avgY = avgY,
        avgPad = avgPad,
        avgText = avgLabel,
        dashA = px(DASH_A_DP),
        dashB = px(DASH_B_DP),
        lineWidth = px(LINE_W_DP),
    )
}
