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

