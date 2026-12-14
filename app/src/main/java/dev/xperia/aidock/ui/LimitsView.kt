package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.data.LimitWindow
import dev.xperia.aidock.data.Provider
import java.time.Instant
import java.util.EnumSet
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Limits detail page (limits-proto): one full-width slide per provider in a
 * snap horizontal pager (dots below), each slide a faint provider tint with a
 * header, one thin meter row per limit window (left) and the 7-day spend
 * chart (right). Quota bar and its "‹ Sessions" button live in LimitsBarView.
 * Pure slide/row/chart assembly above is JVM-tested.
 */
class LimitsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    /** F1: one retained meter row, keyed by window identity. */
    private class MeterRef(
        val id: String,
        val rowView: View,
        val pct: TextView,
        val pctSign: TextView,
        val status: TextView,
        val dot: View,
        val resets: TextView,
        val meter: MeterView,
        val capLeft: TextView,
        val capRight: TextView,
    ) {
        /** Last window data (rebound without touching views). */
        var window: LimitWindow? = null

        /** Last written fields (null = never bound -> write everything). */
        var fields: MeterFields? = null
    }

    /** F1: one retained slide card, keyed by provider id. */
    private class SlideCard(
        val id: String,
        val root: TintFrame,
        val nameText: TextView,
        val planText: TextView,
        val updatedDot: View,
        val updatedText: TextView,
        val todayText: TextView,
        val sevenText: TextView,
        val avgLine: TextView,
        val bars: SpendBarsView,
        val limitColumn: LinearLayout,
    ) {
        val rows = LinkedHashMap<String, MeterRef>()
        var fields: SlideFields? = null
    }

    private val pager = SnapPager(context)
    private val dots = LinearLayout(context).apply { gravity = Gravity.CENTER_HORIZONTAL }

    /** F1: slide cards keyed by provider id; map order = display order. */
    private var cards = LinkedHashMap<String, SlideCard>()
    private var pageIndex = 0
    private var activeDot = -1

    init {
        orientation = VERTICAL
        pager.onPageChanged = { page ->
            pageIndex = page
            updateDots()
        }
        addView(pager, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(
            dots,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpf(DOTS_TOP_DP)
            },
        )
    }

    /**
     * F1: field-level bind. Structure (cards, rows, dots) reconciles ONLY on
     * provider insert/remove/reorder; re-binding the same providers writes
     * just the changed fields and never moves the pager (F10).
     */
    fun bind(providers: List<Provider>, nowMs: Long, offline: Boolean) {
        val incoming = providers.map { it.id }
        val structure = slideStructure(cardOrder(), incoming, selectedProviderId(), pageIndex)
        if (structure.changed) {
            pageIndex = structure.page
            rebuildCards(providers)
            // F10: restore the page ONLY on a real structure change.
            pager.scrollToPage(pageIndex)
        }
        for (p in providers) {
            val card = cards[p.id] ?: continue
            syncRows(card, p)
            bindRows(card, nowMs)
            bindCard(card, p, nowMs, offline)
        }
    }

    /** 1 s tick — countdowns + G21 expiry flips on the retained meter rows. */
    fun tick(nowMs: Long) {
        for (card in cards.values) bindRows(card, nowMs)
    }

    // ------------------------------------------------- test hooks (same module)

    internal fun cardOrder(): List<String> = cards.keys.toList()
    internal fun cardViews(): List<View> = cards.values.map { it.root }
    internal fun currentPage(): Int = pageIndex
    internal fun rowIds(providerId: String): List<String> =
        cards[providerId]?.rows?.keys?.toList().orEmpty()

    internal fun rowViews(providerId: String): List<View> =
        cards[providerId]?.rows?.values?.map { it.rowView }.orEmpty()

    internal fun snapPager(): SnapPager = pager

    private fun selectedProviderId(): String? = cardOrder().getOrNull(pageIndex)

    /** F1: reuse every kept card; create/drop only for real membership changes. */
    private fun rebuildCards(providers: List<Provider>) {
        val kept = cards
        cards = LinkedHashMap(providers.size)
        for (p in providers) {
            cards[p.id] = kept.remove(p.id) ?: createCard(p)
        }
        pager.clearCards()
        for (card in cards.values) pager.addCard(card.root)
        buildDots(providers.size, pageIndex)
    }

    /** F1: window rows keyed by identity — create/drop only real changes. */
    private fun syncRows(card: SlideCard, p: Provider) {
        val incoming = windowIdentities(p.limits)
        val windows = p.limits.zip(incoming)
        val rec = reconcileRows(card.rows.keys.toList(), incoming)
        if (rec.changed) {
            for (id in rec.drop) {
                card.rows.remove(id)?.let { card.limitColumn.removeView(it.rowView) }
            }
            for ((l, id) in windows) {
                if (id !in card.rows) card.rows[id] = createMeterRow(id, l)
            }
            card.limitColumn.removeAllViews()
            for (id in rec.order) {
                card.limitColumn.addView(
                    card.rows[id]!!.rowView,
                    LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f),
                )
            }
        }
        for ((l, id) in windows) card.rows[id]?.window = l
    }

    /** F1: row fields — text/colors/captions, exactly what changed. */
    private fun bindRows(card: SlideCard, nowMs: Long) {
        for (row in card.rows.values) {
            val window = row.window ?: continue
            val next = meterFields(meterRow(window, nowMs))
            val writes = meterWrites(row.fields, next)
            if (writes.isEmpty()) continue
            for (w in writes) {
                when (w) {
                    MeterWrite.USED_TEXT -> Theme.setText(row.pct, next.usedText)
                    MeterWrite.LEVEL_COLOR -> {
                        row.pctSign.setTextColor(next.levelColor)
                        row.meter.levelColor = next.levelColor
                    }
                    MeterWrite.STATUS_TEXT -> Theme.setText(row.status, next.statusText)
                    MeterWrite.STATUS_COLOR -> {
                        row.status.setTextColor(next.statusColor)
                        row.dot.background.setTint(next.statusColor)
                    }
                    MeterWrite.DOT_VISIBILITY ->
                        row.dot.visibility = if (next.dotVisible) VISIBLE else GONE
                    MeterWrite.RESETS_TEXT -> Theme.setText(row.resets, next.resetsText)
                    MeterWrite.USED_PERCENT -> row.meter.usedPercent = next.usedPercent
                    MeterWrite.PROJECTED -> row.meter.projectedPercent = next.projectedPercent
                    MeterWrite.HITS_LIMIT -> row.meter.projectedHitsLimit = next.hitsLimit
                    MeterWrite.CAP_LEFT -> Theme.setText(row.capLeft, next.capLeft)
                    MeterWrite.CAP_RIGHT -> Theme.setText(row.capRight, next.capRight)
                    MeterWrite.CAP_RIGHT_COLOR -> row.capRight.setTextColor(next.capRightColor)
                }
            }
            row.fields = next
        }
    }

    /** Slide header/spend fields — text/colors only, no layout/structure. */
    private fun bindCard(card: SlideCard, p: Provider, nowMs: Long, offline: Boolean) {
        val status = providerLimitsStatus(p, nowMs)
        // D1: staleness/offline dims only the "updated" marker (0.55),
        // never the whole slide (root stays SLIDE_ROOT_ALPHA).
        val next = slideFields(p, nowMs, offline || status.display != LimitsDisplay.OK)
        val writes = slideWrites(card.fields, next)
        if (writes.isEmpty()) return
        for (w in writes) {
            when (w) {
                SlideWrite.NAME -> Theme.setText(card.nameText, next.name)
                SlideWrite.PLAN -> {
                    Theme.setText(card.planText, next.plan)
                    card.planText.visibility = if (next.plan.isEmpty()) GONE else VISIBLE
                }
                SlideWrite.UPDATED_TEXT -> {
                    Theme.setText(card.updatedText, next.updated)
                    val vis = if (next.updated.isEmpty()) GONE else VISIBLE
                    card.updatedText.visibility = vis
                    card.updatedDot.visibility = vis
                }
                SlideWrite.UPDATED_DIM ->
                    card.updatedText.alpha = if (next.updatedDim) UPDATED_TEXT_DIM else 1f
                SlideWrite.TODAY -> Theme.setText(card.todayText, next.todayText)
                SlideWrite.SEVEN -> Theme.setText(card.sevenText, next.sevenText)
                SlideWrite.AVG_LINE -> Theme.setText(card.avgLine, next.avgLine)
                SlideWrite.BAR_COSTS -> card.bars.dayCosts = next.bars.dayCosts
                SlideWrite.BAR_ACCENT -> card.bars.accent = next.bars.accent
                SlideWrite.BAR_LABELS -> card.bars.labels = next.bars.labels
                SlideWrite.BAR_AVG_TEXT -> card.bars.avgText = next.bars.avgText
                SlideWrite.BAR_TODAY_TEXT -> card.bars.todayText = next.bars.todayText
            }
        }
        card.fields = next
    }

    /**
     * F1: build one slide's VIEW STRUCTURE once (fields bind separately, so
     * re-binding never rebuilds). Plan label + "updated" marker are always
     * allocated and GONE when absent — presence is a field, not structure.
     */
    private fun createCard(p: Provider): SlideCard {
        val accent = Theme.providerAccent(p.id)
        val root = TintFrame(context).apply {
            tintColor = (accent and 0x00FFFFFF) or (TINT_ALPHA shl 24)
            alpha = SLIDE_ROOT_ALPHA
        }
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dpf(SLIDE_PAD_H_DP), dpf(SLIDE_PAD_TOP_DP), dpf(SLIDE_PAD_H_DP), dpf(SLIDE_PAD_BOTTOM_DP))
        }
        // B5: header pinned at the top, body starts right under it.
        val head = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dpf(HEADER_PAD_BOTTOM_DP))
        }
        val iconSize = dpf(ICON_DP)
        head.addView(appIconView(context, p.displayName, 4), LayoutParams(iconSize, iconSize))
        val nameText = text(SLIDE_TITLE_DP, Theme.TEXT, "", Type.w600()).apply {
            letterSpacing = Type.LS_TITLE
        }
        head.addView(
            nameText,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpf(HD_GAP_DP)
            },
        )
        val planText = text(PLAN_DP, Theme.TEXT2, "").apply { visibility = GONE }
        head.addView(
            planText,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpf(HD_GAP_DP)
            },
        )
        head.addView(View(context), LayoutParams(0, 0, 1f))
        val updatedDot = dot(Theme.GREEN, 0.8f).apply { visibility = GONE }
        head.addView(updatedDot, LayoutParams(dpf(DOT_ICON_DP), dpf(DOT_ICON_DP)))
        // D1: the only dimmed element on the slide.
        val updatedText = text(SPEND_LABEL_DP, Theme.TEXT3, "").apply { visibility = GONE }
        head.addView(
            updatedText,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpf(DOT_TEXT_GAP_DP)
            },
        )
        column.addView(head, matchWrap())

        val body = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // The meters' end dots reach past the text column on the right.
            clipChildren = false
        }
        // B3: rows are equal-weight units spaced evenly in the available height.
        val limitColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
        }
        body.addView(
            limitColumn,
            LayoutParams(0, LayoutParams.MATCH_PARENT, 1.5f),
        )
        body.addView(
            View(context).apply { setBackgroundColor(Theme.BORDER) },
            LayoutParams(dp(1), LayoutParams.MATCH_PARENT).apply {
                // B1 column gap 88 px = prototype grid gap: left col -> hairline.
                marginStart = dpf(COL_GAP_DP)
            },
        )
        // Right column (~40%): spend pair, average line, 7-day bars.
        val spend = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dpf(SPEND_PAD_START_DP), 0, 0, 0)
        }
        val todayText = spendValue(Theme.providerAccent(p.id))
        val sevenText = spendValue(Theme.TEXT)
        val pair = SpendPair(context, listOf(todayText, sevenText), dpf(SPEND_FIGURE_DP).toFloat())
        pair.addView(
            spendCol(I18n.t.today, todayText),
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        pair.addView(
            spendCol(I18n.t.last7Days, sevenText),
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dpf(PAIR_GAP_DP) },
        )
        spend.addView(pair, matchWrap())
        // B11: one line, exactly "avg $x/day · today above/below avg", never wrapped.
        val avgLine = text(AVG_LINE_DP, Theme.TEXT3, "").apply {
            setPadding(0, dpf(AVG_PAD_TOP_DP), 0, dpf(AVG_PAD_BOTTOM_DP))
        }
        spend.addView(avgLine, matchWrap())
        val bars = SpendBarsView(context)
        // B10: chart (labels included) sits above the pager dots; pushed to the
        // column bottom like the prototype `.fig { margin-top: auto }`.
        spend.addView(View(context), LayoutParams(0, 0, 1f))
        spend.addView(
            bars,
            LayoutParams(LayoutParams.MATCH_PARENT, dpf(BARS_H_DP)),
        )
        body.addView(spend, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        column.addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        return SlideCard(
            id = p.id,
            root = root,
            nameText = nameText,
            planText = planText,
            updatedDot = updatedDot,
            updatedText = updatedText,
            todayText = todayText,
            sevenText = sevenText,
            avgLine = avgLine,
            bars = bars,
            limitColumn = limitColumn,
        )
    }

    /** B3: one row = [big number] | [name · status · resets] / [meter] / [caption]. */
    private fun createMeterRow(id: String, l: LimitWindow): MeterRef {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // The caption and the end dot overhang the 110 px block.
            clipChildren = false
        }
        // Big number + "%" centred vertically on the 3-line block.
        val pctWrap = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val pct = text(BIG_PCT_DP, Theme.TEXT, "", Type.w200()).apply {
            includeFontPadding = false
            letterSpacing = Type.LS_DISPLAY
        }
        val pctSign = text(PCT_SIGN_DP, Theme.GREEN, "%").apply {
            translationY = -dpf(PCT_SIGN_RAISE_DP).toFloat()
        }
        pctWrap.addView(pct, wrapWrap())
        pctWrap.addView(pctSign, wrapWrap().apply { marginStart = dpf(SIGN_GAP_DP) })
        row.addView(pctWrap, LayoutParams(dpf(PCT_COL_DP), LayoutParams.WRAP_CONTENT))

        // The meter's glow pad and the caption overhang draw past this block's
        // measured 110 px box, so the block must not clip its children.
        val rest = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
        }
        val line1 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = text(LIMIT_NAME_DP, Theme.TEXT, limitTitle(l), Type.w500())
        line1.addView(title, wrapWrap())
        val status = text(STATUS_DP, Theme.TEXT2, "")
        val dot = dot(Theme.TEXT2, 1f)
        val statusWrap = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusWrap.addView(dot, LayoutParams(dpf(DOT_ICON_DP), dpf(DOT_ICON_DP)).apply { marginEnd = dpf(DOT_TEXT_GAP_DP) })
        statusWrap.addView(status, wrapWrap())
        line1.addView(statusWrap, wrapWrap().apply { marginStart = dpf(ROW_GAP_DP) })
        // D2: LinearLayout ignores LayoutParams.gravity — right-align with the
        // TextView's own gravity to the meter column's right edge, one line.
        val resets = text(RESET_TEXT_DP, Theme.TEXT3, "").apply {
            gravity = Gravity.END
            isSingleLine = true
        }
        line1.addView(resets, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dpf(RESET_GAP_DP)
        })
        rest.addView(line1, matchWrap())

        // B2: the meter needs a real fixed height or it measures 0.
        // G1: the canvas grows by the glow pad on each side; the matching
        // negative margins keep name line, meter line and caption where they
        // were (layout unchanged, drawing room only).
        val meter = MeterView(context)
        rest.addView(
            meter,
            LayoutParams(LayoutParams.MATCH_PARENT, dpf(METER_HEIGHT_DP + 2 * METER_GLOW_PAD_DP)).apply {
                // The view is wider than the text column by the end-dot radius on
                // each side, so the track ends still line up with the text edges.
                marginStart = -dpf(END_OUTER_DP)
                marginEnd = -dpf(END_OUTER_DP)
                topMargin = dpf(METER_TOP_DP) - dpf(METER_GLOW_PAD_DP)
                // LinearLayout never lets a negative margin shrink the block, so
                // the glow pad below the meter is trimmed here (the caption
                // margin below adds the same amount back).
                bottomMargin = -dpf(METER_BOTTOM_TRIM_DP)
            },
        )

        val capRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val capLeft = text(CAPTION_DP, Theme.TEXT3, "")
        val capRight = text(CAPTION_DP, Theme.TEXT3, "")
        capRow.addView(capLeft, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        capRow.addView(capRight, wrapWrap())
        rest.addView(
            capRow,
            matchWrap().apply {
                topMargin = dpf(CAPTION_TOP_DP) - dpf(METER_GLOW_PAD_DP) + dpf(METER_BOTTOM_TRIM_DP)
                bottomMargin = -dpf(CAPTION_HANG_DP)
            },
        )

        row.addView(
            rest,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dpf(PCT_TEXT_GAP_DP) },
        )
        return MeterRef(id, row, pct, pctSign, status, dot, resets, meter, capLeft, capRight)
    }

    private fun spendCol(label: String, value: TextView): LinearLayout {
        val col = LinearLayout(context).apply { orientation = VERTICAL }
        col.addView(text(SPEND_LABEL_DP, Theme.TEXT3, label), matchWrap())
        col.addView(value, matchWrap())
        return col
    }

    private fun spendValue(color: Int): TextView =
        text(SPEND_FIGURE_DP, color, "", Type.w200()).apply {
            includeFontPadding = false
            letterSpacing = Type.LS_FIGURE
            // Spend figures never wrap; SpendPair shrinks them to fit instead.
            maxLines = 1
            isSingleLine = true
        }

    /**
     * F10: dot row built once per structure change. The active dot is wider
     * (reserved geometry keeps the gaps identical); steady-state tint is
     * [Theme.ORANGE] active / [Theme.SECTION_RULE] inactive.
     */
    private fun buildDots(count: Int, page: Int) {
        dots.removeAllViews()
        activeDot = page
        for (i in 0 until count) {
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(SessionPresentation.TILE_RADIUS_DP).toFloat()
                    setColor(if (i == page) Theme.ORANGE else Theme.SECTION_RULE)
                }
                setOnClickListener {
                    pageIndex = i
                    pager.scrollToPage(i)
                    updateDots()
                }
            }
            val size = if (i == page) dpf(DOT_ACTIVE_W_DP) else dpf(DOT_DP)
            dots.addView(
                dot,
                LayoutParams(size, dpf(DOT_DP)).apply {
                    marginStart = dpf(DOT_GAP_HALF_DP)
                    marginEnd = dpf(DOT_GAP_HALF_DP)
                },
            )
        }
    }

    /** F10: retint/resize ONLY the old and the new active dots. */
    private fun updateDots() {
        val new = pageIndex
        val old = activeDot
        if (old == new) return
        activeDot = new
        for (i in listOf(old, new)) {
            if (i < 0 || i >= dots.childCount) continue
            val v = dots.getChildAt(i)
            val lp = v.layoutParams
            val w = if (i == new) dpf(DOT_ACTIVE_W_DP) else dpf(DOT_DP)
            if (lp.width != w) {
                lp.width = w
                v.layoutParams = lp
            }
            v.background.setTint(if (i == new) Theme.ORANGE else Theme.SECTION_RULE)
        }
    }

    private fun dot(color: Int, alpha: Float): View = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        this.alpha = alpha
    }

    /** B4: no ellipsis anywhere on this page — never truncate, never clip with "...". */
    private fun text(size: Float, color: Int, s: String, face: Typeface? = null): TextView =
        TextView(context).apply {
            text = s
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, size)
            setTextColor(color)
            fontFeatureSettings = "tnum"
            if (face != null) typeface = face
        }

    private fun matchWrap() =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

    private fun wrapWrap() =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    private fun dp(v: Int): Int = Theme.dp(v, this)

    private fun dpf(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /**
     * Slide background (B6): a soft elliptical provider pool from [tintGlowGeometry]
     * — interior, radial, strictly zero-alpha before every slide edge so no clip
     * step can show. Clipped to the card radius token as a safety.
     */
    private class TintFrame(context: Context) : FrameLayout(context) {
        var tintColor: Int = 0
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun dispatchDraw(canvas: Canvas) {
            if (Color.alpha(tintColor) != 0 && width > 0 && height > 0) {
                val (cx, cy, rx, ry) = tintGlowGeometry(width, height)
                val save = canvas.save()
                val radius = SessionPresentation.TILE_RADIUS_DP * resources.displayMetrics.density
                canvas.clipPath(
                    android.graphics.Path().apply {
                        addRoundRect(
                            0f, 0f, width.toFloat(), height.toFloat(),
                            radius, radius, android.graphics.Path.Direction.CW,
                        )
                    },
                )
                // Unit circle -> rx x ry ellipse about (cx, cy).
                canvas.translate(cx, cy)
                canvas.scale(rx, ry)
                // Pure alpha fade on the same RGB: never darkens the background.
                fun fade(frac: Float): Int =
                    (tintColor and 0x00FFFFFF) or ((Color.alpha(tintColor) * frac).roundToInt() shl 24)
                paint.shader = RadialGradient(
                    0f, 0f, 1f,
                    intArrayOf(tintColor, fade(0.55f), fade(0.15f), fade(0f)),
                    floatArrayOf(0f, 0.5f, 0.8f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(-cx / rx, -cy / ry, (width - cx) / rx, (height - cy) / ry, paint)
                canvas.restoreToCount(save)
            }
            super.dispatchDraw(canvas)
        }
    }

    private companion object {
        const val DOT_DP = 16f / 3f          // pager dot (8 CSS = 16 px)
        const val DOT_ACTIVE_W_DP = 44f / 3f // active dot width (22 CSS = 44 px)
        const val TINT_ALPHA = 0x1A // prototype ~10%
    }
}

/**
 * Today | Last 7 days row. Spend figures never wrap: each one shrinks (see
 * [SpendFit]) to fit its column, and both take the smaller size so their
 * baselines stay on one line.
 */
private class SpendPair(
    context: Context,
    private val figures: List<TextView>,
    private val baseSizePx: Float,
) : LinearLayout(context) {
    init {
        orientation = HORIZONTAL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val target = figures.minOf { tv ->
            val base = Paint(tv.paint).apply { textSize = baseSizePx }
            val width = base.measureText(tv.text?.toString().orEmpty())
            val column = (tv.parent as? View)?.measuredWidth ?: tv.measuredWidth
            SpendFit.fittedSize(baseSizePx, width, column.toFloat())
        }
        if (figures.any { abs(it.textSize - target) > 0.5f }) {
            figures.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, target) }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}
