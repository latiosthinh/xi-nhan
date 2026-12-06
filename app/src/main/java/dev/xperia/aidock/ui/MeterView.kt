package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor

/**
 * One limit meter (limits-proto `.track`): an 18 px track with quarter marks at
 * 25/50/75%, a gradient used fill with glow, a faint projected segment ending
 * in a hollow dot, and a short even-pace tick above the line. Pure row maths
 * lives in LimitsView.kt (JVM-tested); this view only draws what it is told.
 * B2: fixed canvas height — WRAP_CONTENT measured 0 and nothing rendered.
 * D3: track top sits at METER_TRACK_TOP_DP from the content top (10 px, the
 * bar centred 19 px down); the 27 px pace tick and the 42 px end dot draw
 * in the glow pad, so nothing clips. G1: the canvas is the content plus
 * METER_GLOW_PAD_DP of glow room on each side — the used-fill glow is clipped
 * to this view and needs that room to fade out without a cut-off edge.
 *
 * F4: no software layer. The used-fill glow is a pre-rendered bitmap (see
 * [glowBitmap]) composited at the fill's draw slot — after the track and the
 * projection, immediately under the fill, exactly like the old software-layer
 * shadow — and every setter diffs a normalised [MeterDrawState] so an unchanged
 * or countdown-only update costs zero meter draws ([DrawGate]).
 */
class MeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 0..100 used percent. */
    var usedPercent = 0f
        set(value) {
            field = value.coerceIn(0f, 100f)
            applyDrawState()
        }

    /** 0..100 projected percent at reset; null draws no projection. */
    var projectedPercent: Float? = null
        set(value) {
            field = value?.coerceIn(0f, 100f)
            applyDrawState()
        }

    /** 0..100 even-pace (elapsed) percent; null draws no tick. */
    var pacePercent: Float? = null
        set(value) {
            field = value?.coerceIn(0f, 100f)
            applyDrawState()
        }

    /** Level colour of the used fill: green/amber/red. */
    var levelColor: Int = Theme.GREEN
        set(value) {
            field = value
            applyDrawState()
        }

    /** Projection reaches 100 before reset: red segment and end dot. */
    var projectedHitsLimit = false
        set(value) {
            field = value
            applyDrawState()
        }

    /** Normalised drawn state; real changes invalidate exactly once. */
    private val gate = DrawGate(meterDrawState(0f, null, null, Theme.GREEN, false))

    private fun applyDrawState() {
        val next = meterDrawState(
            usedPercent,
            projectedPercent,
            pacePercent,
            levelColor,
            projectedHitsLimit,
        )
        if (gate.update(next)) invalidate()
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val usedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val projPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val endFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val endStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    // F4: draw resources are cached and rebuilt only when parameters change.
    // onDraw allocates nothing: [glowBounds] is the reused glow box and
    // [glowKey]/[fillKey] are the last keys, replaced (never mutated) on change.
    private val glowCache = BoundedLru<GlowKey, Bitmap>(GLOW_CACHE_MAX)
    private val glowBounds = GlowBox()
    private var glowKey: GlowKey? = null
    private val fillShaders = ShaderSlots<FillShaderKey>(1)
    private var fillKey: FillShaderKey? = null
    private var fillShader: LinearGradient? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // B2: real fixed height; G1: content + glow room on each side.
        val h = (px(METER_HEIGHT_DP + 2 * METER_GLOW_PAD_DP) + 0.5f).toInt()
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    override fun onDraw(canvas: Canvas) {
        val trackH = px(METER_TRACK_DP)
        // The track and every mark map into [inset, width - inset], where inset
        // is the end dot's outer radius (dot + ring), so the ring is never cut.
        val inset = px(END_OUTER_DP)
        val usable = width - 2 * inset
        if (usable <= 0f) return
        // D3: known offset from the content top (tick overhang above the track),
        // G1: plus the glow room above it.
        val top = px(METER_TRACK_TOP_DP + METER_GLOW_PAD_DP)
        val bottom = top + trackH
        val cy = top + trackH / 2f
        val usedX = inset + usable * usedPercent / 100f

        // Quarter marks behind the track.
        markPaint.color = Theme.SECTION_RULE
        markPaint.strokeWidth = px(MARK_W_DP)
        val markTop = top - px(METER_BOTTOM_OVER_DP)
        val markBottom = bottom + px(METER_BOTTOM_OVER_DP)
        for (q in QUARTER_MARKS) {
            val x = inset + usable * q / 100f
            canvas.drawLine(x, markTop, x, markBottom, markPaint)
        }

        trackPaint.color = Theme.DIVIDER
        rect.set(inset, top, width - inset, bottom)
        canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, trackPaint)

        val proj = projectedPercent
        val projColor = if (projectedHitsLimit) Theme.RED else levelColor

        if (proj != null && proj > usedPercent) {
            projPaint.color = projColor
            projPaint.alpha = PROJ_ALPHA
            rect.set(usedX, top, inset + usable * proj / 100f, bottom)
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, projPaint)
        }

        if (usedPercent > 0f) {
            val usedXBits = usedX.toBits()
            val prevKey = fillKey
            if (prevKey == null || prevKey.usedXBits != usedXBits || prevKey.color != levelColor) {
                val key = FillShaderKey(usedXBits, levelColor)
                fillKey = key
                if (fillShaders.needsRebuild(0, key)) {
                    fillShader = LinearGradient(
                        0f, 0f, usedX, 0f,
                        (levelColor and 0x00FFFFFF) or (USED_START_ALPHA shl 24),
                        levelColor,
                        Shader.TileMode.CLAMP,
                    )
                }
            }
            usedPaint.shader = fillShader
            rect.set(inset, top, usedX, bottom)
            // F4: glow composited at the fill's draw slot — after the track and
            // the projection, immediately under the fill, exactly like the old
            // software-layer shadow. Cached pre-rendered bitmap, never a
            // software layer.
            drawGlow(canvas, inset, top, bottom, usedX)
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, usedPaint)
        }

        if (proj != null) {
            val endX = inset + usable * proj / 100f
            val r = px(END_DOT_DP) / 2f
            endFillPaint.color = Theme.BG
            canvas.drawCircle(endX, cy, r, endFillPaint)
            endStrokePaint.color = projColor
            endStrokePaint.strokeWidth = px(END_RING_DP)
            canvas.drawCircle(endX, cy, r, endStrokePaint)
        }

        val pace = pacePercent
        if (pace != null) {
            val x = inset + usable * pace / 100f
            tickPaint.color = Theme.TEXT2
            tickPaint.strokeWidth = px(PACE_TICK_W_DP)
            val gap = px(TICK_GAP_DP)
            canvas.drawLine(x, top - gap - px(PACE_TICK_H_DP), x, top - gap, tickPaint)
        }
    }

    /**
     * Draws the cached glow bitmap at its whole-pixel origin (1:1 composite),
     * composited at the fill's draw slot. The box is the reused [glowBounds]
     * field, so this path allocates nothing.
     */
    private fun drawGlow(canvas: Canvas, inset: Float, top: Float, bottom: Float, usedX: Float) {
        val radius = px(GLOW_DP)
        val box = glowBox(inset, top, bottom, usedX, radius, glowBounds)
        val bmp = glowBitmap(box, radius, inset, top, bottom, usedX) ?: return
        canvas.drawBitmap(bmp, box.left.toFloat(), box.top.toFloat(), null)
    }

    /**
     * F4: pre-rendered used-fill glow, cached by (size, density, colour, fill
     * extent). API 26 (minSdk): `setShadowLayer()` on non-text shapes is
     * dropped by hardware canvases before API 28, and `setMaskFilter()`
     * (BlurMaskFilter) is dropped by hardware canvases at *every* API level —
     * so neither can be drawn live here. Instead the blur is baked into this
     * offscreen bitmap: BlurMaskFilter on a software Canvas is API 1 and always
     * renders, and `drawBitmap` is hardware everywhere. That is exactly the
     * platform-recommended fallback ("render the affected drawing into an
     * off-screen software Bitmap"), it needs no API above 26, and nothing in
     * any path falls back to a software layer. It is pixel-matched to the old
     * software-layer shadow: same Skia blur (radius -> sigma, NORMAL style),
     * the same GLOW_ALPHA tint, and composited at the fill's draw slot.
     */
    private fun glowBitmap(
        box: GlowBox,
        radius: Float,
        inset: Float,
        top: Float,
        bottom: Float,
        usedX: Float,
    ): Bitmap? {
        if (box.width <= 0 || box.height <= 0) return null
        val widthPx = width
        val heightPx = height
        val densityBits = resources.displayMetrics.density.toBits()
        val color = glowColor()
        val extentBits = usedX.toBits()
        val prevKey = glowKey
        if (prevKey == null || prevKey.widthPx != widthPx || prevKey.heightPx != heightPx ||
            prevKey.densityBits != densityBits || prevKey.color != color ||
            prevKey.extentBits != extentBits
        ) {
            glowKey = GlowKey(widthPx, heightPx, densityBits, color, extentBits)
        }
        val key = glowKey ?: return null
        val cached = glowCache[key]
        if (cached != null) return cached
        val built = buildGlowBitmap(box, radius, inset, top, bottom, usedX) ?: return null
        glowCache[key] = built
        return built
    }

    private fun buildGlowBitmap(
        box: GlowBox,
        radius: Float,
        inset: Float,
        top: Float,
        bottom: Float,
        usedX: Float,
    ): Bitmap? {
        val bmp = try {
            Bitmap.createBitmap(box.width, box.height, Bitmap.Config.ARGB_8888)
        } catch (oom: OutOfMemoryError) {
            // No glow this draw — degraded, but still hardware and still not a
            // software layer. A few hundred KB; practically unreachable.
            return null
        }
        val trackH = px(METER_TRACK_DP)
        glowPaint.color = glowColor()
        glowPaint.maskFilter = BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL)
        val fill = RectF(inset - box.left, top - box.top, usedX - box.left, bottom - box.top)
        Canvas(bmp).drawRoundRect(fill, trackH / 2f, trackH / 2f, glowPaint)
        return bmp
    }

    /** The old shadow colour: level colour at GLOW_ALPHA. */
    private fun glowColor(): Int = (levelColor and 0x00FFFFFF) or (GLOW_ALPHA shl 24)

    private fun px(dp: Float): Float = dp * resources.displayMetrics.density

    private companion object {
        val QUARTER_MARKS = intArrayOf(25, 50, 75) // hoisted: never per-draw
        const val MARK_W_DP = 2f             // quarter mark width (6 px, 1.5x was 4 px)
        const val GLOW_DP = 24f              // used-fill glow (72 px, 1.5x was 48 px)
        const val PROJ_ALPHA = 71            // ~28%
        const val USED_START_ALPHA = 0x66
        const val GLOW_ALPHA = 0x40
        const val GLOW_CACHE_MAX = 2         // bounded: a few hundred KB each
    }
}

// ------------------------------ pure draw-state helpers (JVM, no Robolectric)

/**
 * Everything [MeterView] paints. Countdown/expiry TEXT is not part of it, so a
 * countdown-only tick compares equal and must produce zero meter draws.
 */
data class MeterDrawState(
    val usedPercent: Float,
    val projectedPercent: Float?,
    val pacePercent: Float?,
    val levelColor: Int,
    val projectedHitsLimit: Boolean,
)

/** Coerced [MeterDrawState]: the only shape the meter ever compares. */
fun meterDrawState(
    usedPercent: Float,
    projectedPercent: Float?,
    pacePercent: Float?,
    levelColor: Int,
    projectedHitsLimit: Boolean,
): MeterDrawState = MeterDrawState(
    usedPercent.coerceIn(0f, 100f),
    projectedPercent?.coerceIn(0f, 100f),
    pacePercent?.coerceIn(0f, 100f),
    levelColor,
    projectedHitsLimit,
)

/**
 * Invalidate gate shared with SpendBarsView: [update] returns true exactly once
 * per real drawn-state change and [invalidations] counts them, so identical or
 * countdown-only updates cost zero draws and a real change costs one.
 */
class DrawGate<S : Any>(initial: S? = null) {
    var state: S? = initial
        private set
    var invalidations = 0
        private set

    fun update(next: S): Boolean {
        if (next == state) return false
        state = next
        invalidations++
        return true
    }
}

/** Bounded LRU (access order) so the glow bitmap cache cannot grow without limit. */
class BoundedLru<K : Any, V : Any>(private val max: Int) {
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    val size: Int get() = map.size
    operator fun get(key: K): V? = map[key]
    operator fun set(key: K, value: V) {
        map.remove(key)
        map[key] = value
        while (map.size > max) map.remove(map.keys.first())
    }
    fun clear() = map.clear()
}

/**
 * Per-slot shader keys (shared with SpendBarsView): [needsRebuild] is true only
 * when a slot's parameters change, so shaders are never rebuilt per draw.
 */
class ShaderSlots<K : Any>(slots: Int) {
    private val keys: Array<Any?> = arrayOfNulls(slots)
    var rebuilds = 0
        private set

    fun needsRebuild(slot: Int, key: K): Boolean {
        if (keys[slot] == key) return false
        keys[slot] = key
        rebuilds++
        return true
    }
}

/** Fill-gradient parameters. */
data class FillShaderKey(val usedXBits: Int, val color: Int)

/** Glow cache key: size + density + colour + used-fill extent. */
data class GlowKey(
    val widthPx: Int,
    val heightPx: Int,
    val densityBits: Int,
    val color: Int,
    val extentBits: Int,
)

/**
 * Whole-pixel glow bitmap box in view coordinates. Mutable and reused per draw
 * (see [glowBox]'s `out`), so the draw path allocates nothing.
 */
data class GlowBox(var left: Int = 0, var top: Int = 0, var right: Int = 0, var bottom: Int = 0) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * Glow bitmap bounds: the used-fill rect grown by the blur support (3.5 sigma,
 * Skia's radius -> sigma conversion) and snapped to whole pixels, so the bitmap
 * composites 1:1 at (left, top) and the falloff can only ever be clipped by
 * the view — never by the bitmap itself. Fills [out] in place and returns it;
 * pass a reused instance from onDraw so nothing is allocated per draw.
 */
fun glowBox(
    inset: Float,
    top: Float,
    bottom: Float,
    usedX: Float,
    blurRadiusPx: Float,
    out: GlowBox = GlowBox(),
): GlowBox {
    val sigma = blurRadiusPx * 0.57735f + 0.5f
    val pad = ceil(3.5f * sigma) + 1f
    out.left = floor(inset - pad).toInt()
    out.top = floor(top - pad).toInt()
    out.right = ceil(usedX + pad).toInt()
    out.bottom = ceil(bottom + pad).toInt()
    return out
}
