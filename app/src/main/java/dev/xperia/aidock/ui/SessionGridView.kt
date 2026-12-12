package dev.xperia.aidock.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.ui.SessionPresentation.ActionRow
import dev.xperia.aidock.ui.SessionPresentation.GridModel
import dev.xperia.aidock.ui.SessionPresentation.Pager
import dev.xperia.aidock.ui.SessionPresentation.Tile
import kotlin.math.abs

/**
 * Pure dp geometry of one grid tile (G14/G20 + v6), extracted so the layout
 * math is unit-testable without device rendering. All values are design dp on
 * the 640x360 dock canvas (2 columns x 4 rows, 6 dp gaps). Every px of the v6
 * prototype is dp here; all text sizes are DIP (the phone's font_scale 1.15
 * must not enlarge them).
 */
object TileGeometry {
    const val COLS = 2
    const val ROWS = 4
    const val GRID_SLOTS = COLS * ROWS

    /** Screen root horizontal padding, one side (the grid sits inside it). */
    const val ROOT_PAD_DP = 12
    const val GRID_GAP_DP = 6

    /** G20: creature area 60 dp at the tile's left edge, text column at 62 dp. */
    const val CREATURE_DP = 60
    const val TEXT_COL_START_DP = 62

    /** G13: right padding = the pin glyph area. */
    const val END_PAD_DP = 22

    const val TITLE_DP = 15f
    const val AGO_DP = 10f
    const val CHIP_TEXT_DP = 12f
    const val ACTIVITY_DP = 10.5f

    /** v6 tile rows: gap 2 name->chips/ago pairings, 10 across chips, 2 between wrapped chip lines. */
    const val ROW_GAP_DP = 3
    const val NAME_GAP_DP = 2
    const val CHIP_COL_GAP_DP = 10
    const val CHIP_ROW_GAP_DP = 2
    const val CHIP_DOT_DP = 7
    const val CHIP_DOT_GAP_DP = 5

    /**
     * G19 action row (v40/v41): Back is 34 dp wide with a 14 dp chevron and
     * NO label; the three flex buttons carry 16 dp icons over 9 dp labels
     * with a 6 dp gap. Buttons radius 5 dp; the row's flex area pads 2 dp.
     */
    const val ACTION_BACK_DP = 34
    const val ACTION_BACK_ICON_DP = 14
    const val ACTION_BACK_STROKE_DP = 2.2f
    const val ACTION_ICON_DP = 16
    const val ACTION_LABEL_DP = 9f
    const val ACTION_ICON_LABEL_GAP_DP = 6
    const val ACTION_BTN_RADIUS_DP = 5
    const val ACTION_FLEX_PAD_DP = 2

    /**
     * G22: end pad of the action row itself. With the flex's 2 dp end pad and
     * the 2 dp border that keeps >= 6 dp of clear fill between the last label
     * and the border's inner edge, on any label width.
     */
    const val ACTION_ROW_END_PAD_DP = 6

    /**
     * F4: the isActions frame stroke, and the row content inset on its left/
     * top/bottom so the Back column's opaque fill and divider sit INSIDE the
     * frame and never cover the orange stroke.
     */
    const val ACTION_FRAME_STROKE_DP = 2

    /**
     * Grid width beside the rail: canvas minus the root padding on both
     * sides, the rail and the rail's gap. 640 - 24 - 214 - 8 = 394.
     */
    fun gridWidthDp(canvasWidthDp: Int, railWidthDp: Int): Int =
        canvasWidthDp - 2 * ROOT_PAD_DP - railWidthDp - 8

    fun cellWidthDp(gridWidthDp: Int): Int = (gridWidthDp - GRID_GAP_DP) / COLS

    /** 4 rows of equal cells: (H - 3 * gap) / 4 (274 -> 64 on the phone). */
    fun cellHeightDp(gridHeightDp: Int): Int = (gridHeightDp - (ROWS - 1) * GRID_GAP_DP) / ROWS

    /** Text column: 62 dp offset to the 22 dp end pad (110 dp at the 194 dp cell). */
    fun textColumnDp(cellWidthDp: Int): Int = cellWidthDp - TEXT_COL_START_DP - END_PAD_DP

    /** Name row width: the column, minus the right-aligned ago box on session tiles. */
    fun nameWidthDp(cellWidthDp: Int, showAgo: Boolean): Float =
        textColumnDp(cellWidthDp) - if (showAgo) agoBoxDp() + NAME_GAP_DP else 0f

    /**
     * Perf (U7): fixed "ago" box width = the widest compact ago ("33h25m";
     * >= 100 h drops the minutes) plus a 1 dp safety. Fixed width + single
     * line keeps the 1 Hz "28s" -> "29s" swap on TextView's bounds-identical
     * path (no whole-tree relayout).
     */
    private const val WIDE_AGO = "33h25m"
    fun agoBoxDp(): Float = textWidthDp(WIDE_AGO, AGO_DP) + 1f

    /**
     * Width model for tile text at [sizeDp] DIP (Roboto): sum of the
     * device-calibrated per-character advances in [advanceEm], times
     * [WIDTH_FACTOR], divided by the phone's [FONT_SCALE]. A deterministic
     * stand-in for Paint.measureText in JVM unit tests.
     *
     * The advance table is calibrated to TWO measured device anchors ("fix
     * round 4"): "Xperia" = 44.3 dp and "BedTimeStories" = 105 dp, both
     * measured at 13.5 SP through the phone's 1.15 font scale, i.e. 15.525 dp
     * glyphs. G5's TEXT RULE moves all UI text to DIP, so the model divides
     * the SP-era calibration out ([FONT_SCALE]) and takes raw DIP sizes.
     */
    fun textWidthDp(text: String, sizeDp: Float): Float {
        var em = 0f
        for (ch in text) em += advanceEm(ch)
        return em * WIDTH_FACTOR * sizeDp / FONT_SCALE
    }

    /** The phone's font_scale (SP text renders 15% above the approved design). */
    const val FONT_SCALE = 1.15f

    /** Medium-weight factor (fix round 2: was 1.04): device ratio ~1.05 + margin. */
    private const val WIDTH_FACTOR = 1.08f

    /**
     * Per-character advance widths in em, calibrated to the phone (fix round
     * 4). Roboto Regular base; the two device anchors need NON-UNIFORM
     * corrections (a uniform factor cannot hit both - they differ by ~4%
     * relative to Regular): the wide/round glyphs B d T m S t o s carry a
     * +0.03 device-tracking correction fitted to the "BedTimeStories" anchor,
     * and X p a carry the correction fitted to the "Xperia" anchor. Both
     * anchors are pinned in SessionGridTest.
     */
    private fun advanceEm(ch: Char): Float = when (ch) {
        'A' -> 0.641f
        'B' -> 0.660f
        'C' -> 0.684f
        'D' -> 0.712f
        'E' -> 0.587f
        'F' -> 0.558f
        'G' -> 0.729f
        'H' -> 0.731f
        'I' -> 0.277f
        'J' -> 0.342f
        'K' -> 0.652f
        'L' -> 0.534f
        'M' -> 0.849f
        'N' -> 0.712f
        'O' -> 0.742f
        'P' -> 0.616f
        'Q' -> 0.742f
        'R' -> 0.652f
        'S' -> 0.634f
        'T' -> 0.598f
        'U' -> 0.703f
        'V' -> 0.641f
        'W' -> 0.907f
        'X' -> 0.693f
        'Y' -> 0.599f
        'Z' -> 0.587f
        'a' -> 0.613f
        'b' -> 0.543f
        'c' -> 0.492f
        'd' -> 0.584f
        'e' -> 0.524f
        'f' -> 0.319f
        'g' -> 0.550f
        'h' -> 0.542f
        'i' -> 0.231f
        'j' -> 0.231f
        'k' -> 0.497f
        'l' -> 0.231f
        'm' -> 0.858f
        'n' -> 0.542f
        'o' -> 0.580f
        'p' -> 0.633f
        'q' -> 0.554f
        'r' -> 0.344f
        's' -> 0.522f
        't' -> 0.366f
        'u' -> 0.542f
        'v' -> 0.495f
        'w' -> 0.732f
        'x' -> 0.495f
        'y' -> 0.507f
        'z' -> 0.467f
        in '0'..'9' -> 0.534f
        ' ' -> 0.238f
        '.' , ',' -> 0.255f
        '-' -> 0.342f
        '\'' -> 0.219f
        ':' , ';' -> 0.257f
        '/' -> 0.415f
        '(' , ')' -> 0.366f
        else -> 0.534f
    }
}

/**
 * G13 tile chrome: interpolates over ~120 ms between the unselected look
 * (1 dp #1F232A border, #131519 fill) and the selected look (1.5 dp #D97757
 * border, #211C1B fill, the 3 dp #D97757 left bar inset 14 dp top/bottom with
 * 0 2 2 0 dp corners). The 3 dp orange glow ring is drawn by the cell's own
 * foreground ([GlowRingDrawable]) and the soft drop shadow (0 6dp 18dp
 * rgba(0,0,0,.45)) by the tile elevation.
 */
class TileChromeDrawable(
    private val density: Float,
    private val radiusPx: Float,
    private val barWidthPx: Float,
    private val barInsetPx: Float,
    private val barRadiusPx: Float,
) : Drawable() {

    /** 0 = unselected, 1 = selected. */
    var fraction: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidateSelf()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barPath = Path()
    private val rect = RectF()

    // F9: the bar rect and radii array are allocated ONCE — the old draw
    // path allocated both on every blend frame.
    private val barRect = RectF()
    private val barRadii =
        floatArrayOf(0f, 0f, barRadiusPx, barRadiusPx, barRadiusPx, barRadiusPx, 0f, 0f)

    override fun draw(canvas: Canvas) {
        val f = fraction
        val strokeW = lerp(1f, 1.5f, f) * density
        val inset = strokeW / 2f
        rect.set(
            bounds.left + inset, bounds.top + inset,
            bounds.right - inset, bounds.bottom - inset,
        )
        paint.style = Paint.Style.FILL
        paint.color = blend(Theme.SURFACE, Theme.SURFACE_SELECTED, f)
        canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = strokeW
        paint.color = blend(Theme.BORDER, Theme.BORDER_SELECTED, f)
        canvas.drawRoundRect(rect, radiusPx, radiusPx, paint)
        if (f > 0f) {
            paint.style = Paint.Style.FILL
            paint.color = Theme.ORANGE
            paint.alpha = (255 * f).toInt()
            barRect.set(
                bounds.left.toFloat(), bounds.top + barInsetPx,
                bounds.left + barWidthPx, bounds.bottom - barInsetPx,
            )
            barPath.reset()
            barPath.addRoundRect(barRect, barRadii, Path.Direction.CW)
            canvas.drawPath(barPath, paint)
        }
    }

    override fun getOutline(outline: Outline) {
        outline.setRoundRect(bounds.left, bounds.top, bounds.right, bounds.bottom, radiusPx)
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private fun lerp(a: Float, b: Float, f: Float): Float = a + (b - a) * f

    private fun blend(a: Int, b: Int, f: Float): Int = Color.argb(
        255,
        lerp(Color.red(a).toFloat(), Color.red(b).toFloat(), f).toInt(),
        lerp(Color.green(a).toFloat(), Color.green(b).toFloat(), f).toInt(),
        lerp(Color.blue(a).toFloat(), Color.blue(b).toFloat(), f).toInt(),
    )
}

/**
 * F9: the G13 selection glow ring, drawn as the CELL's own foreground at the
 * same inset and z-order the grid-level pass used (inside the cell rect, over
 * the tile content). A fraction change therefore dirties ONLY its cell — the
 * old grid-[Canvas.invalidate] pass re-traversed every cell per blend frame.
 */
class GlowRingDrawable(
    private val strokePx: Float,
    private val color: Int,
    private val alphaScale: Float,
    private val radiusPx: Float,
) : Drawable() {

    /** 0 = no ring, 1 = full ring (blends with the chrome fraction). */
    var fraction: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidateSelf()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun draw(canvas: Canvas) {
        val f = fraction
        if (f <= 0f) return
        paint.strokeWidth = strokePx
        paint.color = color
        paint.alpha = (255 * alphaScale * f).toInt()
        val grow = strokePx / 2f
        val radius = (radiusPx - grow).coerceAtLeast(0f)
        canvas.drawRoundRect(
            bounds.left + grow, bounds.top + grow, bounds.right - grow, bounds.bottom - grow,
            radius, radius, paint,
        )
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * F9: which visible grid slots must rebind to show [next] over [prev] — a
 * slot is dirty when its bound model differs. An identical page rebinds
 * NOTHING; a selection move dirties exactly the old and the new tile.
 */
fun dirtySlots(prev: List<Any?>, next: List<Any?>): Set<Int> =
    next.indices.filterTo(HashSet()) { prev.getOrNull(it) != next[it] }

/**
 * Chevrons for the level-header back button (13 dp, stroke 2.2) and the G23
 * pager halves (16 dp, stroke 2.4): a 24x24 viewBox stroke path ("M15 6l-6 6
 * 6 6" left / "M9 6l6 6-6 6" right).
 */
class ChevronDrawable(
    private val left: Boolean,
    private val strokeDp: Float,
    private val color: Int,
    private val density: Float,
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val s = minOf(bounds.width(), bounds.height()) / 24f
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val tipX = cx + ((if (left) 15f else 9f) - 12f) * s
        val inX = cx + ((if (left) 9f else 15f) - 12f) * s
        paint.strokeWidth = strokeDp * density
        paint.color = color
        path.reset()
        path.moveTo(tipX, cy - 6f * s)
        path.lineTo(inX, cy)
        path.lineTo(tipX, cy + 6f * s)
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * G13 pin glyph (13 dp pushpin, rotated 35deg by its view): the v6 SVG path
 * in a 24x24 viewBox, converted to absolute coordinates. G19: the action-row
 * pin draws fill + stroke (solid when UNPINNED, outline `fill: none` when
 * PINNED), stroke #ECEEF1 width 1.4.
 */
class PinGlyphDrawable(
    private val fill: Int,
    private val stroke: Int = Color.TRANSPARENT,
    private val strokeDp: Float = 0f,
    private val density: Float = 1f,
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path().apply {
        moveTo(16f, 9f)
        lineTo(16f, 4f)
        lineTo(17f, 4f)
        cubicTo(17.55f, 4f, 18f, 3.55f, 18f, 3f)
        cubicTo(18f, 2.55f, 17.55f, 2f, 17f, 2f)
        lineTo(7f, 2f)
        cubicTo(6.45f, 2f, 6f, 2.45f, 6f, 3f)
        cubicTo(6f, 3.55f, 6.45f, 4f, 7f, 4f)
        lineTo(8f, 4f)
        lineTo(8f, 9f)
        cubicTo(8f, 10.66f, 6.66f, 12f, 5f, 12f)
        lineTo(5f, 14f)
        lineTo(10.97f, 14f)
        lineTo(10.97f, 21f)
        lineTo(11.97f, 22f)
        lineTo(12.97f, 21f)
        lineTo(12.97f, 14f)
        lineTo(19f, 14f)
        lineTo(19f, 12f)
        cubicTo(17.34f, 12f, 16f, 10.66f, 16f, 9f)
        close()
    }

    override fun draw(canvas: Canvas) {
        val s = minOf(bounds.width(), bounds.height()) / 24f
        canvas.save()
        canvas.translate(bounds.exactCenterX() - 12f * s, bounds.exactCenterY() - 12f * s)
        canvas.scale(s, s)
        if (Color.alpha(fill) != 0) {
            fillPaint.color = fill
            canvas.drawPath(path, fillPaint)
        }
        if (Color.alpha(stroke) != 0 && strokeDp > 0f) {
            strokePaint.color = stroke
            strokePaint.strokeWidth = strokeDp * density / s
            canvas.drawPath(path, strokePaint)
        }
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * G19 "Show on PC" icon (16 dp): the v6 monitor + play-triangle SVG in a
 * 24x24 viewBox, stroke #ECEEF1 width 2, triangle filled.
 */
class MonitorPlayDrawable(
    private val color: Int,
    private val strokeDp: Float,
    private val density: Float,
) : Drawable() {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val frame = Path().apply {
        addRect(RectF(3f, 4f, 21f, 16f), Path.Direction.CW)
        moveTo(8f, 20f)
        lineTo(16f, 20f)
        moveTo(12f, 16f)
        lineTo(12f, 20f)
    }
    private val triangle = Path().apply {
        moveTo(10f, 7.5f)
        lineTo(14f, 10f)
        lineTo(10f, 12.5f)
        close()
    }

    override fun draw(canvas: Canvas) {
        val s = minOf(bounds.width(), bounds.height()) / 24f
        canvas.save()
        canvas.translate(bounds.exactCenterX() - 12f * s, bounds.exactCenterY() - 12f * s)
        canvas.scale(s, s)
        strokePaint.color = color
        strokePaint.strokeWidth = strokeDp * density / s
        canvas.drawPath(frame, strokePaint)
        fillPaint.color = color
        canvas.drawPath(triangle, fillPaint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * G19 "Sessions" icon (16 dp): three lines + three dots (v6 SVG, 24x24
 * viewBox), lines stroke #ECEEF1 width 2.2, dots filled.
 */
class SessionsGlyphDrawable(
    private val color: Int,
    private val strokeDp: Float,
    private val density: Float,
) : Drawable() {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val lines = Path().apply {
        moveTo(9f, 6f)
        lineTo(20f, 6f)
        moveTo(9f, 12f)
        lineTo(20f, 12f)
        moveTo(9f, 18f)
        lineTo(20f, 18f)
    }

    override fun draw(canvas: Canvas) {
        val s = minOf(bounds.width(), bounds.height()) / 24f
        canvas.save()
        canvas.translate(bounds.exactCenterX() - 12f * s, bounds.exactCenterY() - 12f * s)
        canvas.scale(s, s)
        strokePaint.color = color
        strokePaint.strokeWidth = strokeDp * density / s
        canvas.drawPath(lines, strokePaint)
        fillPaint.color = color
        for (y in floatArrayOf(6f, 12f, 18f)) canvas.drawCircle(4.5f, y, 1.4f, fillPaint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * F7: one reused chip slot — icon (or dot) + text. A chip group is never
 * replaced; slots are added/dropped at the tail and the fields of kept slots
 * are updated in place.
 */
private class ChipSlot(
    val root: LinearLayout,
    val icon: StateIconView,
    val dot: View,
    val text: TextView,
) {
    var dotColor: Int? = null
}

/**
 * Minimal wrap flow for the tile count chips (dot + 12 dp text): 10 dp across,
 * 2 dp between wrapped lines (v6 `gap: 2px 10px`). ponytail: greedy single-
 * pass wrap is enough for <= 4 short chips in a 110 dp column; a real flexbox
 * if chip labels ever get long.
 */
private class TileChipFlow(context: Context) : ViewGroup(context) {
    private val hGap = Theme.dp(TileGeometry.CHIP_COL_GAP_DP, this)
    private val vGap = Theme.dp(TileGeometry.CHIP_ROW_GAP_DP, this)

    /** F7: reused chip slots (see [ChipSlot]). */
    val chipSlots = ArrayList<ChipSlot>()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        var x = 0
        var lineH = 0
        var totalH = 0
        var widest = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            measureChild(c, widthMeasureSpec, heightMeasureSpec)
            if (x > 0 && x + c.measuredWidth > maxW) {
                widest = maxOf(widest, x - hGap)
                totalH += lineH + vGap
                x = 0
                lineH = 0
            }
            x += c.measuredWidth + hGap
            lineH = maxOf(lineH, c.measuredHeight)
        }
        widest = maxOf(widest, x - hGap)
        totalH += lineH
        setMeasuredDimension(
            resolveSize(widest, widthMeasureSpec),
            resolveSize(totalH, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l
        var x = 0
        var y = 0
        var lineH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (x > 0 && x + c.measuredWidth > maxW) {
                x = 0
                y += lineH + vGap
                lineH = 0
            }
            c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
            x += c.measuredWidth + hGap
            lineH = maxOf(lineH, c.measuredHeight)
        }
    }
}

/**
 * v6 tile grid for the 640x360 dock canvas: always 2 columns x 4 rows of
 * equal cells (6 dp gaps) at both levels, one project tile per project (home)
 * or one session tile per session (project level), plus the pager tile (G14)
 * in the last slot when the items overflow. Binds by stable key: the clawd
 * animation is only reset when the mapped stem changes, so recycle/rebind
 * never flashes the wrong animation. G20: each tile's ClawdView is
 * [Placement.TILE] in a 60 dp x full-height creature box at the tile's left
 * edge (ClawdPlacement owns the scale/anchor - no per-animation sizing);
 * the text column starts at 62 dp above it (z 1, G16: never shares a layer
 * with the animated creature). A tile tap reports the tapped [Tile] (the
 * caller only selects); the selected tile gets the orange chrome (see
 * [TileChromeDrawable], the glow in the cell foreground ([GlowRingDrawable])
 * and the ~120 ms
 * [animateChrome]). A horizontal swipe (G23 v45: right = next page) changes
 * the page via [onSwipe].
 */
class SessionGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : ViewGroup(context, attrs) {

    var onTileTap: ((Tile) -> Unit)? = null
    /** G23 v45: left half = previous page, right half = next page (wrap). */
    var onPagerNav: ((next: Boolean) -> Unit)? = null
    /** [next] = towards the next page (RIGHT swipe, G23 v45). */
    var onSwipe: ((next: Boolean) -> Unit)? = null

    /** G19: a long-press on a home project tile (500 ms, [onLongClick]). */
    var onTileLongPress: ((Tile) -> Unit)? = null
    var onActionsBack: ((Tile) -> Unit)? = null
    var onActionsPin: ((Tile) -> Unit)? = null
    var onActionsShow: ((Tile) -> Unit)? = null
    var onActionsSessions: ((Tile) -> Unit)? = null

    private inner class Cell {
        val tileChrome = TileChromeDrawable(
            density = resources.displayMetrics.density,
            radiusPx = dp(SessionPresentation.TILE_RADIUS_DP).toFloat(),
            barWidthPx = dp(SessionPresentation.SELECTED_BAR_DP).toFloat(),
            barInsetPx = dp(SessionPresentation.SELECTED_BAR_INSET_DP).toFloat(),
            barRadiusPx = dp(SessionPresentation.SELECTED_BAR_RADIUS_DP).toFloat(),
        )
        /** F9: the selection glow ring lives in the cell's own foreground. */
        val ring = GlowRingDrawable(
            strokePx = dp(SessionPresentation.SELECTED_GLOW_DP).toFloat(),
            color = Theme.ORANGE,
            alphaScale = SessionPresentation.SELECTED_GLOW_ALPHA,
            radiusPx = dp(SessionPresentation.TILE_RADIUS_DP).toFloat(),
        )
        val pagerChrome = GradientDrawable()
        /** G19 v6 isActions container: 2 dp #D97757, #211C1B, radius 6, no shadow. */
        val actionsChrome = GradientDrawable().apply {
            // G22: configured here - the bare drawable showed #0A0B0D with no
            // stroke. Nothing overwrites root.background after bindTile sets it.
            cornerRadius = dp(SessionPresentation.TILE_RADIUS_DP).toFloat()
            setColor(Theme.SURFACE_SELECTED)
            setStroke(dp(TileGeometry.ACTION_FRAME_STROKE_DP), Theme.BORDER_SELECTED)
        }
        val root = FrameLayout(context)
        val tileContent = LinearLayout(context)
        val clawd = ClawdView(context)
        val textCol = LinearLayout(context)
        val line1 = LinearLayout(context)
        val title = TextView(context)
        val ago = TextView(context)
        val chipsFlow = TileChipFlow(context)
        val activity = TextView(context)
        val pinBox = FrameLayout(context)
        val pin = View(context)
        val actionsRow = LinearLayout(context)
        val actionBack = FrameLayout(context)
        val actionBackIcon = View(context)
        val actionBackDivider = View(context)
        val actionFlex = LinearLayout(context)
        val actionPin = LinearLayout(context)
        val actionPinIcon = View(context)
        val actionPinLabel = TextView(context)
        val actionShow = LinearLayout(context)
        val actionShowIcon = View(context)
        val actionShowLabel = TextView(context)
        val actionSessions = LinearLayout(context)
        val actionSessionsIcon = View(context)
        val actionSessionsLabel = TextView(context)
        val pagerContent = FrameLayout(context)
        val pagerHalves = LinearLayout(context)
        val pagerHalfPrev = FrameLayout(context)
        val pagerHalfNext = FrameLayout(context)
        val pagerSquarePrev = FrameLayout(context)
        val pagerSquareNext = FrameLayout(context)
        val pagerChevronPrev = View(context)
        val pagerChevronNext = View(context)
        val pagerCount = TextView(context)
        val pagerDots = LinearLayout(context)
        var stem: String? = null
        var bound: Any? = null // Tile or Pager
        var mode: Int? = null // MODE_TILE / MODE_PAGER / MODE_EMPTY
        var chipsSig: String? = null
        var dotsSig: String? = null
        var pagerSig: String? = null // prev/next half labels
        var chromeSelected: Boolean? = null
        var chromeAnim: ValueAnimator? = null
        var desc: String? = null
        var pinned: Boolean? = null
        var agoShown: Boolean? = null
        var activityShown: Boolean? = null
        var actionsShown: Boolean? = null
        var actionSig: String? = null
        /** G19: long-press swaps this tile for the row (home-level project tiles). */
        var longPressable = false
    }

    private val cells = ArrayList<Cell>()
    private val gapPx = dp(TileGeometry.GRID_GAP_DP)
    /** G23 v45: swipe fires at 24 dp of horizontal travel (was touchSlop). */
    private val swipeThresholdPx = dp(SessionPresentation.SWIPE_THRESHOLD_DP)
    private var downX = 0f
    private var downY = 0f
    private var swiping = false

    private fun dp(v: Int): Int = Theme.dp(v, this)

    /**
     * Binds one level/page through the G23 slot plan: tiles first, blanks
     * before the pinned pager (grid slot 8) on a short last page, pager last.
     * F9: the visible slot models are diffed first — an unchanged slot never
     * rebinds (a selection move dirties just the two cells it touches).
     */
    fun bind(model: GridModel) {
        val plan = SessionPresentation.slotPlan(model.tiles.size, model.pager != null)
        while (cells.size < plan.size) {
            val cell = buildCell()
            addView(cell.root)
            cells.add(cell)
        }
        // G19: only home-level project tiles open the action row.
        val homeLevel = model.level == SessionPresentation.GridLevel.Projects
        val alpha = if (model.dimmed) OFFLINE_TILE_ALPHA else 1f
        // F9: one model per visible slot (Tile / Pager / blank) for the diff.
        val next = ArrayList<Any?>(plan.size)
        var tileAt = 0
        for (p in plan) {
            next.add(
                when (p) {
                    SessionPresentation.Slot.TILE -> model.tiles[tileAt++]
                    SessionPresentation.Slot.EMPTY -> null
                    SessionPresentation.Slot.PAGER -> model.pager!!
                },
            )
        }
        val dirty = dirtySlots(cells.map { it.bound }, next)
        for (i in cells.indices) {
            val cell = cells[i]
            if (i >= plan.size) {
                if (cell.root.visibility != GONE) cell.root.visibility = GONE
                cell.bound = null // stale Tile/Pager must not leak (actions rect)
                continue
            }
            if (cell.root.visibility != VISIBLE) cell.root.visibility = VISIBLE
            // G16: alpha only when the tile is offline (the 0.6 dim).
            if (cell.root.alpha != alpha) cell.root.alpha = alpha
            // F9: skip unchanged slots — but never skip a cell whose MODE does
            // not match the slot kind (a fresh blank cell must still go dark).
            val targetMode = when (plan[i]) {
                SessionPresentation.Slot.TILE -> MODE_TILE
                SessionPresentation.Slot.EMPTY -> MODE_EMPTY
                SessionPresentation.Slot.PAGER -> MODE_PAGER
            }
            if (i !in dirty && cell.mode == targetMode) continue
            @Suppress("UNCHECKED_CAST")
            when (plan[i]) {
                SessionPresentation.Slot.TILE -> bindTile(cell, next[i] as Tile, homeLevel)
                SessionPresentation.Slot.EMPTY -> bindEmpty(cell)
                SessionPresentation.Slot.PAGER -> bindPager(cell, next[i] as Pager)
            }
        }
    }

    /**
     * F2: the tick's time-label pass — writes the visible tiles' age labels
     * only (no structural bind, no chips, no chrome).
     */
    fun refreshAgo(agos: Map<String, String>) {
        for (cell in cells) {
            if (cell.mode != MODE_TILE) continue
            val t = cell.bound as? Tile ?: continue
            if (!t.showAgo) continue
            val a = agos[t.key] ?: continue
            if (t.ago == a) continue
            Theme.setText(cell.ago, a)
            cell.bound = t.copy(ago = a) // keep the F9 diff base honest
        }
    }

    /** G23: blank pad cell before the pinned pager - shown but inert. */
    private fun bindEmpty(cell: Cell) {
        cell.bound = null
        if (cell.mode != MODE_EMPTY) {
            cell.mode = MODE_EMPTY
            cell.root.background = null
            cell.root.isClickable = false
            cell.root.isLongClickable = false
            cell.tileContent.visibility = GONE
            cell.pagerContent.visibility = GONE
            cell.actionsRow.visibility = GONE
            cell.actionsShown = null
            cell.actionSig = null
            cell.chromeSelected = null
            // F9: ring/elevation resets dirty the cell only (no grid invalidate).
            cell.ring.fraction = 0f
            cell.root.elevation = 0f
        }
        if (cell.desc != null) {
            cell.desc = null
            cell.root.contentDescription = null
        }
    }

    /**
     * Screen rect of the cell currently swapped for the G19 action row (null
     * when no row is open) - a tap inside it must never dismiss the row.
     */
    fun actionsRect(): RectF? {
        for (cell in cells) {
            if (cell.root.visibility != VISIBLE) continue
            val t = cell.bound as? Tile ?: continue
            if (t.actions == null) continue
            val loc = IntArray(2)
            cell.root.getLocationOnScreen(loc)
            return RectF(
                loc[0].toFloat(), loc[1].toFloat(),
                (loc[0] + cell.root.width).toFloat(), (loc[1] + cell.root.height).toFloat(),
            )
        }
        return null
    }

    private fun bindTile(cell: Cell, t: Tile, homeLevel: Boolean) {
        cell.bound = t
        cell.longPressable = homeLevel && t.key != SessionPresentation.SLEEPING_KEY
        if (cell.mode != MODE_TILE) {
            cell.mode = MODE_TILE
            cell.chromeSelected = null // chrome was the pager/blank style
            cell.root.background = cell.tileChrome
            cell.root.isClickable = true
            cell.root.isLongClickable = true
            cell.tileContent.visibility = VISIBLE
            cell.pagerContent.visibility = GONE
        }
        setStem(cell, t.anim)
        val actions = t.actions
        if (actions != null) {
            if (cell.actionsShown != true) {
                cell.actionsShown = true
                cell.actionsRow.visibility = VISIBLE
                cell.tileContent.visibility = GONE
                cell.pinBox.visibility = GONE
                cell.root.background = cell.actionsChrome
                cell.pinned = null // the restore path re-applies the glyph
                cell.chromeSelected = null
                cell.tileChrome.fraction = 1f // the tile stays selected underneath
                // F9: the glow is the cell foreground — no grid invalidate.
                cell.ring.fraction = 1f
                cell.root.elevation = 0f // v6 isActions: glow only, no shadow
            }
            bindActionRow(cell, t, actions)
            return
        }
        if (cell.actionsShown != false) {
            cell.actionsShown = false
            cell.actionSig = null
            cell.actionsRow.visibility = GONE
            cell.tileContent.visibility = VISIBLE
            cell.root.background = cell.tileChrome
            cell.pinned = null
            cell.chromeSelected = null // re-animate the selection chrome
        }
        Theme.setText(cell.title, t.title)
        if (cell.agoShown != t.showAgo) {
            cell.agoShown = t.showAgo
            cell.ago.visibility = if (t.showAgo) VISIBLE else GONE
        }
        if (t.showAgo) Theme.setText(cell.ago, t.ago)
        // The secondary line carries the PC caption on a multi-PC view (TEXT3
        // host, then the activity); one line either way, so the tile height holds.
        val showLine = t.activity.isNotEmpty() || t.host.isNotEmpty()
        if (cell.activityShown != showLine) {
            cell.activityShown = showLine
            cell.activity.visibility = if (showLine) VISIBLE else GONE
        }
        if (showLine) {
            val line = activityLine(t)
            if (cell.activity.text?.toString() != line.toString()) cell.activity.text = line
        }
        setChips(cell, t.chips)
        if (cell.pinned != t.pinned) {
            cell.pinned = t.pinned
            cell.pinBox.visibility = if (t.pinned) VISIBLE else GONE
        }
        if (cell.chromeSelected != t.selected) {
            cell.chromeSelected = t.selected
            animateChrome(cell, t.selected)
        }
        // Perf (U7): only touch contentDescription when it changes - every
        // set fires an accessibility subtree notification (requestLayout for
        // accessibility on API 26) and the 1 Hz rebinds were arming layout
        // work for nothing.
        if (cell.desc != t.label) {
            cell.desc = t.label
            cell.root.contentDescription = t.label
        }
    }

    /**
     * G19 row content (v6 isActions): the pin icon is solid when UNPINNED and
     * outline when PINNED. The sig keeps the 1 Hz rebinds off the
     * accessibility path (perf U7).
     */
    private fun bindActionRow(cell: Cell, t: Tile, a: ActionRow) {
        val sig = "${t.title}/${a.pinLabel}/${a.pinFilled}"
        if (cell.actionSig != sig) {
            cell.actionSig = sig
            Theme.setText(cell.actionPinLabel, a.pinLabel)
            cell.actionPinIcon.background = PinGlyphDrawable(
                fill = if (a.pinFilled) Theme.TEXT else Color.TRANSPARENT,
                stroke = Theme.TEXT,
                strokeDp = ACTION_PIN_STROKE_DP,
                density = resources.displayMetrics.density,
            )
            val group = "${t.title} actions"
            if (cell.desc != group) {
                cell.desc = group
                cell.root.contentDescription = group
            }
            cell.actionBack.contentDescription = a.backLabel
            cell.actionPin.contentDescription = "${a.pinLabel} ${t.title}"
            cell.actionShow.contentDescription = a.showLabel
            cell.actionSessions.contentDescription = a.sessionsLabel
        }
    }

    /**
     * Chips are updated in place (F7): the signature keeps unchanged groups to
     * zero writes and a changed group REUSES its slots — fields update one by
     * one instead of rebuilding the whole group. U2: icon chips render the
     * animated state glyph + count (tile state chips: glyph alone); word chips
     * keep the dot + text look.
     */
    private fun setChips(cell: Cell, chips: List<RailChip>) {
        val sig = chips.joinToString("|") { "${it.text}/${it.color}/${it.weight}/${it.icon}/${it.desc}" }
        if (cell.chipsSig == sig) return
        cell.chipsSig = sig
        val flow = cell.chipsFlow
        val slots = flow.chipSlots
        while (slots.size > chips.size) {
            flow.removeView(slots.removeAt(slots.size - 1).root)
        }
        while (slots.size < chips.size) {
            val slot = chipSlot(sizeDp = 12, textSizeDp = TileGeometry.CHIP_TEXT_DP)
            slots.add(slot)
            flow.addView(
                slot.root,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        for ((i, c) in chips.withIndex()) updateChipSlot(slots[i], c)
    }

    /** One tile chip slot: 12 dp glyph / 7 dp dot / 12 dp text (5 dp gap). */
    private fun chipSlot(sizeDp: Int, textSizeDp: Float): ChipSlot {
        val icon = StateIconView(context, StateIcon.IDLE, sizeDp = sizeDp)
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            }
        }
        val text = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, textSizeDp)
            maxLines = 1
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(icon, LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)))
            addView(
                dot,
                LinearLayout.LayoutParams(dp(TileGeometry.CHIP_DOT_DP), dp(TileGeometry.CHIP_DOT_DP)),
            )
            addView(
                text,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(TileGeometry.CHIP_DOT_GAP_DP) },
            )
        }
        return ChipSlot(root, icon, dot, text)
    }

    /** F7: per-field slot update — no view is recreated. */
    private fun updateChipSlot(slot: ChipSlot, c: RailChip) {
        val icon = c.icon
        if (icon != null) {
            if (slot.icon.visibility != VISIBLE) slot.icon.visibility = VISIBLE
            if (slot.dot.visibility != GONE) slot.dot.visibility = GONE
            slot.icon.icon = icon
            slot.icon.color = c.color
            slot.icon.desc = c.desc
        } else {
            if (slot.icon.visibility != GONE) slot.icon.visibility = GONE
            if (slot.dot.visibility != VISIBLE) slot.dot.visibility = VISIBLE
            if (slot.dotColor != c.color) {
                slot.dotColor = c.color
                (slot.dot.background as? GradientDrawable)?.setColor(c.color)
            }
        }
        if (c.text.isNotEmpty()) {
            if (slot.text.visibility != VISIBLE) slot.text.visibility = VISIBLE
            Theme.setText(slot.text, c.text)
            if (slot.text.currentTextColor != c.color) slot.text.setTextColor(c.color)
            val tf = if (c.weight >= 500) Type.w500() else Type.w400()
            if (slot.text.typeface != tf) slot.text.typeface = tf
        } else if (slot.text.visibility != GONE) {
            slot.text.visibility = GONE
        }
    }

    /**
     * G13: ~120 ms blend of border/fill/bar plus the glow ring and shadow.
     * F9: the blend steps dirty ONLY this cell — the ring lives in the cell
     * foreground and the chrome in its background (no grid invalidate).
     */
    private fun animateChrome(cell: Cell, selected: Boolean) {
        cell.chromeAnim?.cancel()
        val from = cell.tileChrome.fraction
        val to = if (selected) 1f else 0f
        if (from == to) {
            // Rebind shortcut (perf U7): nothing to animate - never touch the
            // elevation or the ring when the chrome already matches.
            if (cell.ring.fraction != to) cell.ring.fraction = to
            val elevation = to * dp(SHADOW_ELEV_DP)
            if (cell.root.elevation != elevation) cell.root.elevation = elevation
            return
        }
        val anim = ValueAnimator.ofFloat(from, to).apply {
            duration = CHROME_ANIM_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                cell.tileChrome.fraction = f
                cell.ring.fraction = f
                cell.root.elevation = f * dp(SHADOW_ELEV_DP)
            }
        }
        cell.chromeAnim = anim
        anim.start()
    }

    // F9: the G13 glow ring is no longer painted here (the old pass walked
    // every cell on each blend frame). It lives in the cell's own foreground
    // ([GlowRingDrawable]) at the same inset — inside the cell rect, G22 —
    // and the same z-order (over the tile content).

    private fun bindPager(cell: Cell, p: Pager) {
        cell.bound = p
        if (cell.mode != MODE_PAGER) {
            cell.mode = MODE_PAGER
            // G23 v45 card: #1C2026 fill, 1 dp #2E333B border, radius 6.
            cell.pagerChrome.cornerRadius = dp(SessionPresentation.TILE_RADIUS_DP).toFloat()
            cell.pagerChrome.setColor(Theme.BTN_SURFACE)
            cell.pagerChrome.setStroke(dp(1), Theme.BORDER_SOFT)
            cell.root.background = cell.pagerChrome
            cell.root.isClickable = false // the two halves are the buttons
            cell.root.isLongClickable = false
            cell.tileContent.visibility = GONE
            cell.pagerContent.visibility = VISIBLE
            // G19: a recycled action-row cell must not keep the row or its glow.
            cell.actionsRow.visibility = GONE
            cell.actionsShown = null
            cell.actionSig = null
            cell.ring.fraction = 0f
            cell.root.elevation = 0f
        }
        Theme.setText(cell.pagerCount, p.count)
        setDots(cell, p)
        val sig = "${p.prevLabel}|${p.nextLabel}"
        if (cell.pagerSig != sig) {
            cell.pagerSig = sig
            cell.pagerHalfPrev.contentDescription = p.prevLabel
            cell.pagerHalfNext.contentDescription = p.nextLabel
        }
        if (cell.desc != p.label) {
            cell.desc = p.label
            cell.root.contentDescription = p.label
        }
    }

    /** v6 pager dots: 4 dp tall, radius 2 dp, gap 4; 16 dp #D97757 current, 6 dp #2E333B. */
    private fun setDots(cell: Cell, p: Pager) {
        val sig = p.dots.joinToString("|") { "${it.widthDp}/${it.color}" }
        if (cell.dotsSig == sig) return
        cell.dotsSig = sig
        cell.pagerDots.removeAllViews()
        for ((i, d) in p.dots.withIndex()) {
            cell.pagerDots.addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(2).toFloat()
                        setColor(d.color)
                    }
                },
                LinearLayout.LayoutParams(dp(d.widthDp), dp(4)).apply {
                    if (i > 0) marginStart = dp(4) // gap 4
                },
            )
        }
    }

    /** Animation swap only on stem change (no flash on recycle). */
    private fun setStem(cell: Cell, anim: String) {
        if (cell.stem == anim) return
        cell.stem = anim
        cell.clawd.setAnimation(anim)
    }

    private fun buildCell(): Cell {
        val c = Cell()
        c.root.background = c.tileChrome
        // F9: the selection ring rides the cell foreground (same inset/z as the
        // old grid-level pass) so blend frames dirty this cell only.
        c.root.foreground = c.ring
        c.root.clipToOutline = true

        // G20: creature box = 60 dp x full tile height at the left edge; the
        // ClawdView itself is that box, so the art clips there and
        // ClawdPlacement.TILE lands the torso centre at (30 dp, centre + 13 dp).
        c.clawd.placement = Placement.TILE
        c.tileContent.orientation = LinearLayout.HORIZONTAL
        c.tileContent.gravity = Gravity.CENTER_VERTICAL
        c.tileContent.setPadding(0, 0, dp(TileGeometry.END_PAD_DP), 0)
        c.tileContent.addView(
            c.clawd,
            LinearLayout.LayoutParams(dp(TileGeometry.CREATURE_DP), LinearLayout.LayoutParams.MATCH_PARENT),
        )

        // G16: tile text is NOT layered (sharp glyphs, like the panel) and the
        // text column starts at 62 dp above the creature (z 1 by child order).
        c.title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, TileGeometry.TITLE_DP)
        c.title.setTextColor(Theme.NAME)
        c.title.maxLines = 1
        c.title.ellipsize = TextUtils.TruncateAt.END
        c.title.typeface = Type.w500()
        c.title.letterSpacing = Type.LS_NAME

        c.ago.setTextSize(TypedValue.COMPLEX_UNIT_DIP, TileGeometry.AGO_DP)
        c.ago.setTextColor(Theme.TEXT3)
        c.ago.maxLines = 1
        c.ago.includeFontPadding = false
        c.ago.gravity = Gravity.END
        c.ago.fontFeatureSettings = "tnum"

        c.activity.setTextSize(TypedValue.COMPLEX_UNIT_DIP, TileGeometry.ACTIVITY_DP)
        c.activity.setTextColor(Theme.TEXT2)
        c.activity.maxLines = 1
        c.activity.ellipsize = TextUtils.TruncateAt.END

        c.line1.orientation = LinearLayout.HORIZONTAL
        c.line1.gravity = Gravity.CENTER_VERTICAL
        c.line1.addView(
            c.title,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        c.line1.addView(
            c.ago,
            LinearLayout.LayoutParams(
                dp(kotlin.math.ceil(TileGeometry.agoBoxDp()).toInt()),
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(TileGeometry.NAME_GAP_DP) },
        )

        c.textCol.orientation = LinearLayout.VERTICAL
        c.textCol.addView(
            c.line1,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        c.textCol.addView(
            c.chipsFlow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(TileGeometry.ROW_GAP_DP) },
        )
        c.textCol.addView(
            c.activity,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(TileGeometry.ROW_GAP_DP) },
        )
        c.tileContent.addView(
            c.textCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(TileGeometry.TEXT_COL_START_DP - TileGeometry.CREATURE_DP)
            },
        )
        c.root.addView(
            c.tileContent,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // G13 pin glyph: 13 dp rotated 35deg in a 16 dp box at top 7 dp right 8 dp.
        c.pin.background = PinGlyphDrawable(Theme.TEXT2)
        c.pin.rotation = 35f
        c.pinBox.addView(
            c.pin,
            FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER),
        )
        c.pinBox.visibility = GONE
        c.root.addView(
            c.pinBox,
            FrameLayout.LayoutParams(dp(16), dp(16)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(7)
                marginEnd = dp(8)
            },
        )

        // G19 action row (v6 isActions): 34 dp Back (chevron only, v41) and
        // three equal buttons over full tile height. A tap on the row's dead
        // space is "keep" (prototype stopPropagation) - never a tile tap.
        val density = resources.displayMetrics.density
        val btnRadius = dp(TileGeometry.ACTION_BTN_RADIUS_DP).toFloat()
        c.actionsRow.orientation = LinearLayout.HORIZONTAL
        c.actionsRow.gravity = Gravity.CENTER_VERTICAL
        // G22: the row's end pad - keeps >= 6 dp between the Sessions label
        // and the border's inner edge (buttons still share the width evenly).
        // F4: inset left/top/bottom by the frame stroke so the Back column's
        // opaque fill never paints over the orange frame.
        c.actionsRow.setPadding(
            dp(TileGeometry.ACTION_FRAME_STROKE_DP),
            dp(TileGeometry.ACTION_FRAME_STROKE_DP),
            dp(TileGeometry.ACTION_ROW_END_PAD_DP),
            dp(TileGeometry.ACTION_FRAME_STROKE_DP),
        )
        c.actionsRow.setOnClickListener { }

        c.actionBack.background = GradientDrawable().apply {
            cornerRadii = floatArrayOf(
                btnRadius, btnRadius, 0f, 0f,
                0f, 0f, btnRadius, btnRadius,
            )
            setColor(Theme.BTN_SURFACE)
        }
        c.actionBackIcon.background = ChevronDrawable(
            left = true,
            strokeDp = TileGeometry.ACTION_BACK_STROKE_DP,
            color = Theme.TEXT,
            density = density,
        )
        c.actionBack.addView(
            c.actionBackIcon,
            FrameLayout.LayoutParams(
                dp(TileGeometry.ACTION_BACK_ICON_DP),
                dp(TileGeometry.ACTION_BACK_ICON_DP),
                Gravity.CENTER,
            ),
        )
        c.actionBackDivider.background = GradientDrawable().apply { setColor(Theme.BORDER_SOFT) }
        c.actionBack.addView(
            c.actionBackDivider,
            FrameLayout.LayoutParams(dp(1), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END),
        )
        c.actionBack.setOnClickListener { (c.bound as? Tile)?.let { t -> onActionsBack?.invoke(t) } }
        c.actionsRow.addView(
            c.actionBack,
            LinearLayout.LayoutParams(dp(TileGeometry.ACTION_BACK_DP), LinearLayout.LayoutParams.MATCH_PARENT),
        )

        c.actionFlex.orientation = LinearLayout.HORIZONTAL
        c.actionFlex.setPadding(dp(TileGeometry.ACTION_FLEX_PAD_DP), 0, dp(TileGeometry.ACTION_FLEX_PAD_DP), 0)
        c.actionsRow.addView(
            c.actionFlex,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
        )

        fun actionButton(btn: LinearLayout, icon: View, label: TextView, text: String) {
            btn.orientation = LinearLayout.VERTICAL
            btn.gravity = Gravity.CENTER
            btn.addView(
                icon,
                LinearLayout.LayoutParams(dp(TileGeometry.ACTION_ICON_DP), dp(TileGeometry.ACTION_ICON_DP)),
            )
            label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, TileGeometry.ACTION_LABEL_DP)
            label.setTextColor(Theme.TEXT_X)
            label.typeface = Type.w400()
            label.maxLines = 1
            label.includeFontPadding = false
            label.text = text
            btn.addView(
                label,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(TileGeometry.ACTION_ICON_LABEL_GAP_DP) },
            )
            c.actionFlex.addView(
                btn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
            )
        }
        actionButton(c.actionPin, c.actionPinIcon, c.actionPinLabel, "Pin")
        actionButton(c.actionShow, c.actionShowIcon, c.actionShowLabel, "Show on PC")
        actionButton(c.actionSessions, c.actionSessionsIcon, c.actionSessionsLabel, "Sessions")
        c.actionPinIcon.rotation = 35f // v6: the pin path rotated 35deg
        c.actionShowIcon.background = MonitorPlayDrawable(Theme.TEXT, 2f, density)
        c.actionSessionsIcon.background = SessionsGlyphDrawable(Theme.TEXT, 2.2f, density)
        c.actionPin.setOnClickListener { (c.bound as? Tile)?.let { t -> onActionsPin?.invoke(t) } }
        c.actionShow.setOnClickListener { (c.bound as? Tile)?.let { t -> onActionsShow?.invoke(t) } }
        c.actionSessions.setOnClickListener { (c.bound as? Tile)?.let { t -> onActionsSessions?.invoke(t) } }
        c.actionsRow.visibility = GONE
        c.root.addView(
            c.actionsRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // G23 v45 isPager: two full-height halves (prev left / next right),
        // the count "2/3" centred over them and the page dots 8 dp above the
        // bottom edge. Count/dots are not clickable, so touches fall through
        // to the halves underneath.
        fun halfSquare(square: FrameLayout, chevron: View, left: Boolean) {
            // The 6 dp radius shows only as the pressed state of the half.
            square.background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    GradientDrawable().apply {
                        cornerRadius = dp(SessionPresentation.TILE_RADIUS_DP).toFloat()
                        setColor(Theme.BORDER_SOFT)
                    },
                )
                addState(
                    intArrayOf(),
                    GradientDrawable().apply {
                        cornerRadius = dp(SessionPresentation.TILE_RADIUS_DP).toFloat()
                        setColor(Color.TRANSPARENT)
                    },
                )
            }
            chevron.background = ChevronDrawable(
                left = left,
                strokeDp = 2.4f,
                color = Theme.ORANGE,
                density = density,
            )
            square.addView(chevron, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        }
        halfSquare(c.pagerSquarePrev, c.pagerChevronPrev, left = true)
        halfSquare(c.pagerSquareNext, c.pagerChevronNext, left = false)

        c.pagerHalfPrev.setPadding(dp(10), 0, 0, 0)
        c.pagerHalfPrev.addView(
            c.pagerSquarePrev,
            FrameLayout.LayoutParams(dp(30), dp(30), Gravity.START or Gravity.CENTER_VERTICAL),
        )
        c.pagerHalfNext.setPadding(0, 0, dp(10), 0)
        c.pagerHalfNext.addView(
            c.pagerSquareNext,
            FrameLayout.LayoutParams(dp(30), dp(30), Gravity.END or Gravity.CENTER_VERTICAL),
        )
        c.pagerHalves.orientation = LinearLayout.HORIZONTAL
        c.pagerHalves.addView(
            c.pagerHalfPrev,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
        )
        c.pagerHalves.addView(
            c.pagerHalfNext,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
        )
        c.pagerContent.addView(
            c.pagerHalves,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )

        c.pagerCount.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        c.pagerCount.setTextColor(Theme.TEXT)
        c.pagerCount.typeface = Type.w400()
        c.pagerCount.maxLines = 1
        c.pagerCount.includeFontPadding = false
        c.pagerCount.fontFeatureSettings = "tnum"
        c.pagerCount.isClickable = false
        c.pagerCount.isFocusable = false
        c.pagerContent.addView(
            c.pagerCount,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        c.pagerDots.orientation = LinearLayout.HORIZONTAL
        c.pagerDots.gravity = Gravity.CENTER_VERTICAL
        c.pagerContent.addView(
            c.pagerDots,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = dp(8) },
        )
        c.pagerHalfPrev.setOnClickListener { onPagerNav?.invoke(false) }
        c.pagerHalfNext.setOnClickListener { onPagerNav?.invoke(true) }
        c.pagerContent.visibility = GONE
        c.root.addView(
            c.pagerContent,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // One stable listener per cell: taps read the currently bound item.
        // The pager card's halves own their taps (never the cell root).
        c.root.setOnClickListener {
            val b = c.bound
            if (b is Tile) onTileTap?.invoke(b)
        }
        // G19: a long press is NEVER a tile tap (session tiles must not select
        // from it either) - home project tiles swap in the action row.
        c.root.setOnLongClickListener {
            val b = c.bound
            if (b is Tile && c.longPressable) onTileLongPress?.invoke(b)
            true
        }
        return c
    }

    // ------------------------------------------------------------------ swipe

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                swiping = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!swiping && isHorizontalSwipe(ev.x - downX, ev.y - downY)) {
                    swiping = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
        }
        return swiping
    }

    // Intercepting at the threshold cancels the half that tracked ACTION_DOWN
    // (the framework sends it ACTION_CANCEL), so the tap at the end of a swipe
    // can never also fire a half's click.
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (swiping) {
                    val dx = ev.x - downX
                    swiping = false
                    if (ev.actionMasked == MotionEvent.ACTION_UP && abs(dx) >= swipeThresholdPx) {
                        onSwipe?.invoke(dx > 0) // G23 v45: right swipe = next page
                    }
                    return true
                }
            }
        }
        return swiping
    }

    private fun isHorizontalSwipe(dx: Float, dy: Float): Boolean =
        abs(dx) >= swipeThresholdPx && abs(dx) > abs(dy) * 2

    // ----------------------------------------------------------------- layout

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var w = MeasureSpec.getSize(widthMeasureSpec)
        if (w <= 0) w = resources.displayMetrics.widthPixels
        val h = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.UNSPECIFIED -> w / 2 * 3
            else -> MeasureSpec.getSize(heightMeasureSpec)
        }
        val cellW = (w - gapPx) / 2
        val cellH = (h - 3 * gapPx) / TileGeometry.ROWS
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            c.measure(
                MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(cellH, MeasureSpec.EXACTLY),
            )
        }
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val cellW = (r - l - gapPx) / 2
        val cellH = (b - t - 3 * gapPx) / TileGeometry.ROWS
        var i = 0
        for (n in 0 until childCount) {
            val child = getChildAt(n)
            if (child.visibility == GONE) continue
            val x = (i % 2) * (cellW + gapPx)
            val y = (i / 2) * (cellH + gapPx)
            child.layout(x, y, x + cellW, y + cellH)
            i++
        }
    }

    private companion object {
        const val MODE_TILE = 0
        const val MODE_PAGER = 1
        const val MODE_EMPTY = 2

        const val OFFLINE_TILE_ALPHA = 0.6f

        /** G13 selection-change animation (spec: about 120 ms). */
        const val CHROME_ANIM_MS = 120L

        /** G13 selected-tile soft drop shadow (view elevation, px = dp*6). */
        const val SHADOW_ELEV_DP = 6

        /** G19 action-row pin icon stroke (v6: #ECEEF1 width 1.4). */
        const val ACTION_PIN_STROKE_DP = 1.4f
    }
}

/** Secondary line text: "<host> · <activity>" with the host in TEXT3 (multi-PC only). */
private fun activityLine(t: Tile): CharSequence {
    if (t.host.isEmpty()) return t.activity
    val text = if (t.activity.isEmpty()) t.host else "${t.host} · ${t.activity}"
    return android.text.SpannableString(text).apply {
        setSpan(
            android.text.style.ForegroundColorSpan(Theme.TEXT3),
            0,
            t.host.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
}
