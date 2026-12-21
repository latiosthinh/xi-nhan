package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.R
import dev.xperia.aidock.data.LimitKind
import dev.xperia.aidock.data.LimitWindow
import dev.xperia.aidock.data.Provider
import dev.xperia.aidock.data.Source
import java.time.ZoneId
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs

private val BORDER_LIMITS = 0xFF3A414B.toInt()

/**
 * Bottom limits bar (ui-spec-v2): one 10.5 sp line of per-AI limit items in a
 * horizontal scroller, with the mode label ("Details ›" / "‹ Sessions") pinned
 * right. Tap anywhere = toggle callback; countdowns refresh via [tick] only.
 */
/**
 * The Claude spark (orange 24-point star) as a code-drawn Path - same
 * points as [claudeSparkPoints] so the JVM test pins the geometry.
 */
class SparkIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var fillColor: Int = 0xFFD97757.toInt()
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val pts = claudeSparkPoints()

    override fun onDraw(canvas: Canvas) {
        val sx = width / 24f
        val sy = height / 24f
        path.reset()
        for ((i, pt) in pts.withIndex()) {
            val x = pt.first * sx
            val y = pt.second * sy
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        paint.color = fillColor
        canvas.drawPath(path, paint)
    }
}

/** Round-corner clip for the Codex logo PNG (3 dp bar / 4 dp details). */
fun roundCorners(view: View, radiusDp: Int) {
    val r = Theme.dp(radiusDp, view).toFloat()
    view.outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(v: View, o: Outline) {
            o.setRoundRect(0, 0, v.width, v.height, r)
        }
    }
    view.clipToOutline = true
}

/**
 * F12: pre-scaled Codex logo bitmaps. The shipped PNG is 128x128 px
 * (drawable-nodpi) but is drawn at 14 dp (bar row) and 40/3 dp (details
 * header) — 42 px / 40 px on the 480 dpi dock. Decode + down-scale runs once
 * per drawn size on a daemon worker, so the main thread never decodes the
 * source and the bitmap the view holds is never bigger than its drawn box.
 */
object LogoBitmaps {

    /**
     * Pure: size of the yielded bitmap — fits inside [dstW] x [dstH], never
     * above the source, never 0 (JVM-tested).
     */
    fun scaledSize(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Pair<Int, Int> {
        val dw = dstW.coerceAtLeast(1)
        val dh = dstH.coerceAtLeast(1)
        val s = minOf(dw.toFloat() / srcW.coerceAtLeast(1), dh.toFloat() / srcH.coerceAtLeast(1), 1f)
        val w = (srcW * s).toInt().coerceIn(1, dw)
        val h = (srcH * s).toInt().coerceIn(1, dh)
        return w to h
    }

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "logo-decode").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val cache = ConcurrentHashMap<String, Bitmap>()

    /** Cached bitmap for the exact drawn box, else a coalesced-by-cache decode. */
    fun get(context: Context, resId: Int, dstW: Int, dstH: Int, onReady: (Bitmap) -> Unit) {
        val key = "$resId/${dstW}x$dstH"
        cache[key]?.let {
            onReady(it)
            return
        }
        val app = context.applicationContext
        io.execute {
            val bmp = runCatching { decode(app, resId, dstW, dstH) }.getOrNull() ?: return@execute
            cache[key] = bmp
            main.post { onReady(bmp) }
        }
    }

    /** Decode + pre-scale — runs on [io] (or directly in JVM tests). */
    fun decode(context: Context, resId: Int, dstW: Int, dstH: Int): Bitmap {
        val opts = BitmapFactory.Options().apply {
            inScaled = false
            inDensity = 0
            inTargetDensity = 0
        }
        val src = context.resources.openRawResource(resId)
            .use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("logo decode failed: $resId")
        val (w, h) = scaledSize(src.width, src.height, dstW, dstH)
        if (w == src.width && h == src.height) return src
        val out = Bitmap.createScaledBitmap(src, w, h, true)
        src.recycle()
        return out
    }
}

/** F12: pre-decode the two drawn logo sizes at startup (no first-frame gap). */
fun prewarmLogo(context: Context) {
    val d = context.resources.displayMetrics.density
    val barPx = (14 * d + 0.5f).toInt() // LimitsBarView row icon (14 dp)
    val headPx = (ICON_DP * d + 0.5f).toInt() // LimitsView header icon (40/3 dp)
    LogoBitmaps.get(context, R.drawable.codex_logo, barPx, barPx) {}
    LogoBitmaps.get(context, R.drawable.codex_logo, headPx, headPx) {}
}

/**
 * F12: the logo's pre-scaled bitmap resolves once the drawn box is known
 * (the caller's LayoutParams) — cached hits land before the first draw, cold
 * sizes fill in asynchronously. Nothing is ever decoded on the main thread.
 */
private class LogoIconView(context: Context) : ImageView(context) {

    private var askedW = 0
    private var askedH = 0

    init {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w <= 0 || h <= 0 || (w == askedW && h == askedH)) return
        askedW = w
        askedH = h
        LogoBitmaps.get(context, R.drawable.codex_logo, w, h) { bmp ->
            if (w == askedW && h == askedH) setImageBitmap(bmp)
        }
    }
}

/** G18 app icon view: Codex logo PNG (rounded) or the Claude spark. */
fun appIconView(context: Context, name: String, cornerDp: Int): View = when (appIconFor(name)) {
    AppIcon.PNG_LOGO -> LogoIconView(context).also { roundCorners(it, cornerDp) }
    AppIcon.SPARK -> SparkIconView(context)
}

class LimitsBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val shell = GradientDrawable().apply {
        cornerRadius = dp(6).toFloat()
        setColor(Theme.SURFACE)
        setStroke(dp(1), Theme.BORDER)
    }
    private val groupsContainer = LinearLayout(context)
    private val detailsLabel = TextView(context)

    /** F6: one retained bar cell (countdown freezes once its reset passes). */
    private class BarCellRef(
        val container: LinearLayout,
        val key: TextView,
        val value: TextView,
        val countdown: TextView,
    ) {
        var fields: BarCellFields? = null
        var resetMs: Long? = null
        var expired = false
        var lastCountdown: String? = null
    }

    /** F6: one retained group row, keyed by provider id. */
    private class BarGroupRef(
        val id: String,
        val row: LinearLayout,
        val reason: TextView,
        val cellsWrap: LinearLayout,
        val asOf: TextView,
    ) {
        val cells = ArrayList<BarCellRef>(4)
        var fields: BarGroupFields? = null
    }

    /** F6: group rows keyed by provider id (insertion order = display order). */
    private var groups = LinkedHashMap<String, BarGroupRef>()
    private var toggle: (() -> Unit)? = null
    private var appNames: List<String> = emptyList()
    private var limitsMode = false
    private var boundMode: Boolean? = null
    private var boundTalkLabel: String? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = shell
        setPadding(dp(10), 0, dp(10), 0)

        groupsContainer.orientation = HORIZONTAL
        groupsContainer.gravity = Gravity.CENTER_VERTICAL
        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        scroll.addView(
            groupsContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT),
        )
        // A tap anywhere on the bar toggles — including over the scrollable
        // groups region. HorizontalScrollView.onTouchEvent consumes taps
        // without ever performing a click (its OnClickListener alone never
        // fires), so detect the tap here and route it through the click
        // listener; a drag past the touch slop still only scrolls.
        scroll.setOnClickListener { toggle?.invoke() }
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var tapX = 0f
        var tapY = 0f
        scroll.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tapX = ev.x
                    tapY = ev.y
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(ev.x - tapX) <= touchSlop && abs(ev.y - tapY) <= touchSlop) {
                        v.performClick()
                    }
                }
            }
            false // never consume: the scroll view keeps handling drags/flings
        }
        addView(scroll, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

        detailsLabel.text = I18n.t.details
        detailsLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        detailsLabel.setTextColor(Theme.TEXT2)
        detailsLabel.maxLines = 1
        detailsLabel.gravity = Gravity.CENTER_VERTICAL
        detailsLabel.typeface = Type.w500()
        detailsLabel.fontFeatureSettings = "tnum"
        addView(
            detailsLabel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT).apply {
                marginStart = dp(8)
            },
        )

        setOnClickListener { toggle?.invoke() }
    }

    fun setOnToggle(l: (() -> Unit)?) {
        toggle = l
    }

    /**
     * F6: field-level bind. Group rows are keyed by provider id and retained —
     * a data update (including a session-only update) writes only the
     * displayed fields that changed and never rebuilds structure.
     */
    fun bind(providers: List<Provider>, nowMs: Long) {
        val names = providers.map { it.displayName }
        if (names != appNames) {
            appNames = names
            updateTalkLabel()
        }
        syncGroups(providers, nowMs)
    }

    /** 1 s tick — countdown text, plus 0%/[RESET_NOTE] once a reset passes. */
    fun tick(nowMs: Long) {
        for (g in groups.values) {
            for (c in g.cells) {
                val plan = barTickPlan(c.expired, c.lastCountdown, c.resetMs, nowMs)
                if (plan.expire) {
                    // F6: expiry styling is applied exactly ONCE.
                    Theme.setText(c.value, Format.percent(0.0))
                    c.value.setTextColor(barValueColor(false))
                    Theme.setText(c.countdown, RESET_NOTE)
                    c.lastCountdown = RESET_NOTE
                    c.expired = true
                }
                if (plan.countdown != null) {
                    Theme.setText(c.countdown, plan.countdown)
                    c.lastCountdown = plan.countdown
                }
            }
        }
    }

    /** Limits mode swaps the pinned label and lights the border (write once). */
    fun setLimitsMode(inLimits: Boolean) {
        limitsMode = inLimits
        if (boundMode == inLimits) return
        boundMode = inLimits
        detailsLabel.text = if (inLimits) I18n.t.backToSessions else I18n.t.details
        shell.setStroke(dp(1), if (inLimits) BORDER_LIMITS else Theme.BORDER)
        updateTalkLabel()
    }

    /** G18: the bar's TalkBack label names BOTH apps, not the visible hint. */
    private fun updateTalkLabel() {
        val label = barTalkLabel(appNames, limitsMode)
        if (label == boundTalkLabel) return
        boundTalkLabel = label
        contentDescription = label
    }

    // ------------------------------------------------- test hooks (same module)

    internal fun groupIds(): List<String> = groups.keys.toList()
    internal fun groupRowViews(): List<View> = groups.values.map { it.row }

    /** F6: reconcile rows on provider membership/order change only. */
    private fun syncGroups(providers: List<Provider>, nowMs: Long) {
        val ids = providers.map { it.id }
        if (ids != groups.keys.toList()) {
            val kept = groups
            groups = LinkedHashMap(providers.size)
            for (p in providers) {
                groups[p.id] = kept.remove(p.id) ?: BarGroupRef(
                    id = p.id,
                    row = LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    },
                    reason = text(10.5f, Theme.TEXT2, "").apply { visibility = GONE },
                    cellsWrap = LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    },
                    asOf = text(10.5f, Theme.TEXT3, "").apply { visibility = GONE },
                )
            }
            groupsContainer.removeAllViews()
            for ((idx, g) in groups.values.withIndex()) {
                if (idx > 0) {
                    groupsContainer.addView(
                        View(context).apply { setBackgroundColor(Theme.SECTION_RULE) },
                        LayoutParams(dp(1), dp(16)).apply {
                            marginStart = dp(8)
                            marginEnd = dp(8)
                        },
                    )
                }
                groupsContainer.addView(g.row, LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                ))
            }
        }
        for (p in providers) {
            bindGroup(groups[p.id] ?: continue, p, nowMs)
        }
    }

    /** F6: write only the displayed fields that changed ([barGroupWrites]). */
    private fun bindGroup(ref: BarGroupRef, p: Provider, nowMs: Long) {
        val g = barGroup(p.displayName, p.limits, nowMs, providerLimitsStatus(p, nowMs))
        val next = barGroupFields(g)
        val delta = barGroupWrites(ref.fields, next)
        if (delta.rebuild) {
            rebuildRow(ref, next)
        } else {
            for (w in delta.row) {
                when (w) {
                    BarWrite.DESC -> ref.row.contentDescription = next.desc
                    BarWrite.DIM -> ref.row.alpha = if (next.dimmed) LAST_GOOD_ALPHA else 1f
                    BarWrite.REASON -> {
                        Theme.setText(ref.reason, next.reason)
                        val unavailable = next.reason.isNotEmpty()
                        ref.reason.visibility = if (unavailable) VISIBLE else GONE
                        ref.cellsWrap.visibility = if (unavailable) GONE else VISIBLE
                    }
                    BarWrite.AS_OF -> {
                        Theme.setText(ref.asOf, next.asOf)
                        ref.asOf.visibility = if (next.asOf.isEmpty()) GONE else VISIBLE
                    }
                }
            }
            for ((i, cw) in delta.cells.withIndex()) {
                val cell = ref.cells.getOrNull(i) ?: continue
                for (w in cw) {
                    when (w) {
                        BarCellWrite.KEY -> Theme.setText(cell.key, next.cells[i].key)
                        BarCellWrite.VALUE -> Theme.setText(cell.value, next.cells[i].value)
                        BarCellWrite.RED -> cell.value.setTextColor(barValueColor(next.cells[i].red))
                        BarCellWrite.COUNTDOWN -> {
                            val cd = next.cells[i].countdown
                            if (cd != null) Theme.setText(cell.countdown, cd)
                            cell.countdown.visibility = if (cd == null) GONE else VISIBLE
                        }
                    }
                }
            }
        }
        // Tick state is not a view write: sync reset times (a new reset
        // un-freezes the cell; a reset already passed is frozen, once).
        for ((i, cell) in ref.cells.withIndex()) {
            val f = next.cells.getOrNull(i) ?: continue
            if (cell.resetMs != f.resetMs) {
                cell.expired = false
                cell.lastCountdown = null
            }
            cell.resetMs = f.resetMs
            if (f.resetMs != null && f.resetMs <= nowMs) cell.expired = true
        }
        ref.fields = next
    }

    /** Recreate the row's icon + cells (icon or cell-count change). */
    private fun rebuildRow(ref: BarGroupRef, f: BarGroupFields) {
        ref.row.removeAllViews()
        ref.cells.clear()
        ref.cellsWrap.removeAllViews()
        // G18: the app ICON replaces the words "Claude"/"Codex" in the bar.
        ref.row.addView(appIconView(context, f.name, 3), LayoutParams(dp(14), dp(14)))
        ref.row.addView(ref.reason, itemParams())
        for (c in f.cells) {
            val cell = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val key = text(10.5f, Theme.TEXT2, c.key)
            val value = text(10.5f, barValueColor(c.red), c.value, Type.w400())
            cell.addView(key)
            cell.addView(value, subParams())
            val countdown = text(10.5f, Theme.TEXT3, c.countdown ?: "")
            if (c.countdown == null) countdown.visibility = GONE
            cell.addView(countdown, subParams())
            ref.cellsWrap.addView(cell, itemParams())
            ref.cells.add(BarCellRef(cell, key, value, countdown))
        }
        ref.row.addView(ref.cellsWrap, LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
        ))
        ref.row.addView(ref.asOf, itemParams())
        ref.row.contentDescription = f.desc
        ref.row.alpha = if (f.dimmed) LAST_GOOD_ALPHA else 1f
        Theme.setText(ref.reason, f.reason)
        val unavailable = f.reason.isNotEmpty()
        ref.reason.visibility = if (unavailable) VISIBLE else GONE
        ref.cellsWrap.visibility = if (unavailable) GONE else VISIBLE
        Theme.setText(ref.asOf, f.asOf)
        ref.asOf.visibility = if (f.asOf.isEmpty()) GONE else VISIBLE
    }

    private fun text(size: Float, color: Int, s: String, face: Typeface? = null): TextView =
        TextView(context).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
            setTextColor(color)
            maxLines = 1
            fontFeatureSettings = "tnum"
            if (face != null) typeface = face
        }

    private fun itemParams() = LayoutParams(
        LayoutParams.WRAP_CONTENT,
        LayoutParams.WRAP_CONTENT,
    ).apply { marginStart = dp(8) }

    private fun subParams() = LayoutParams(
        LayoutParams.WRAP_CONTENT,
        LayoutParams.WRAP_CONTENT,
    ).apply { marginStart = dp(4) }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(dp(BAR_HEIGHT_DP), MeasureSpec.EXACTLY),
        )
    }

    private fun dp(v: Int): Int = Theme.dp(v, this)

    private companion object {
        const val BAR_HEIGHT_DP = 34

        /** C4: dimmed last-good values (about 50-60% opacity). */
        const val LAST_GOOD_ALPHA = 0.55f
    }
}
