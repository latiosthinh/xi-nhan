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

data class LimitsRow(
    val limit: String,
    val used: String,
    val usedRed: Boolean,
    val window: String,
    val resets: String,
    val outlook: String,
    val outlookRed: Boolean,
)

/**
 * G21 choke point: a window whose `resetsAt` is in the past renders 0% and
 * [RESET_NOTE] everywhere (bar, table, limit rows) — never a stale high %.
 */
fun windowExpired(resetsAt: String?, nowMs: Long): Boolean {
    val resetMs = Format.parseRfc3339(resetsAt)
    return resetMs != null && resetMs <= nowMs
}

/** G21: a past `resetsAt` renders 0% + [RESET_NOTE]; never a stale high %. */
fun limitsRow(
    l: LimitWindow,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): LimitsRow {
    val resetMs = Format.parseRfc3339(l.resetsAt)
    val past = windowExpired(l.resetsAt, nowMs)
    val used = if (past) 0.0 else l.usedPercent
    val red = SessionPresentation.isRed(used)
    return LimitsRow(
        limit = limitLabel(l.kind),
        used = Format.percent(used),
        usedRed = red,
        window = l.elapsedPercent?.let { Format.percent(it) } ?: "—",
        resets = resetsCell(resetMs, nowMs, zone),
        outlook = SessionPresentation.outlook(
            used,
            l.elapsedPercent,
            l.windowSeconds,
            if (past) null else resetMs?.let { (it - nowMs) / 1000.0 },
        ),
        outlookRed = red,
    )
}

fun resetsCell(
    resetMs: Long?,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    if (resetMs == null) return "—"
    if (resetMs <= nowMs) return RESET_NOTE
    return I18n.t.resetAt(Format.hhmm(resetMs, zone), limitCountdown(resetMs, nowMs))
}

/** "$156.11" / "$1,335.00" / "$0.00" / "—" (unpriced). B7: always 2 decimals. */
fun costAmt(usd: Double?): String {
    if (usd == null) return "—"
    val cents = (usd * 100).roundToLong()
    val intPart = cents / 100
    val frac = abs(cents % 100)
    val intStr = String.format(java.util.Locale.US, "%,d", intPart)
    return "$$intStr." + String.format(java.util.Locale.US, "%02d", frac)
}

fun costLine(todayUsd: Double?, sevenUsd: Double?): String =
    I18n.t.spendLine(costAmt(todayUsd), costAmt(sevenUsd))

/**
 * B11, one line exactly: "avg $1.68/day · today above avg" (today >= avg) or
 * "avg $1.68/day · today below avg". Money always 2 decimals. No average -> "".
 */
fun avgLineText(avgUsd: Double?, todayUsd: Double?): String {
    if (avgUsd == null) return ""
    val avg = costAmt(avgUsd)
    return when {
        todayUsd == null -> I18n.t.avgPerDay(avg)
        todayUsd >= avgUsd -> "${I18n.t.avgPerDay(avg)} · ${I18n.t.todayAboveAvg}"
        else -> "${I18n.t.avgPerDay(avg)} · ${I18n.t.todayBelowAvg}"
    }
}

/** G21: "as of 19:31" marker (device-local time); the view always shows it when known. */
fun asOfText(lastSuccessAtMs: Long?, zone: ZoneId = ZoneId.systemDefault()): String? =
    lastSuccessAtMs?.let { I18n.t.asOf(Format.hhmm(it, zone)) }

/** Pace-caption grey (the only colour outside the approved palette). */
val PACE_GREY = 0xFF98A1AC.toInt()

/** D1: slide root is never dimmed — staleness marks only the "updated" text. */
val SLIDE_ROOT_ALPHA = 1f

/** D1: "updated Xm ago" marker alpha when the limits status is not OK. */
val UPDATED_TEXT_DIM = 0.55f

// ------------------------------- B1 size spec (dp = device px / 3, float)
// Authoritative sizes for the limits page. Locked by LimitsLayoutSizesTest:
// (CONST * 3).roundToInt() == the device-px value from the B1 table.

val BIG_PCT_DP = 88f / 3f           // big % number            88 px
val PCT_SIGN_DP = 34f / 3f          // small "%"               34 px
val SLIDE_TITLE_DP = 38f / 3f       // slide title             38 px
val PLAN_DP = 26f / 3f              // plan                    26 px
val LIMIT_NAME_DP = 28f / 3f        // limit name              28 px
val STATUS_DP = 25f / 3f            // status                  25 px
val RESET_TEXT_DP = 24f / 3f        // reset text              24 px
val CAPTION_DP = 22f / 3f           // caption                 22 px
val SPEND_FIGURE_DP = 72f / 3f      // spend figures           72 px
val SPEND_LABEL_DP = 24f / 3f       // spend labels            24 px
val AVG_LINE_DP = 24f / 3f          // avg line                24 px
val CHART_LABEL_DP = 20f / 3f       // chart labels            20 px
val METER_TRACK_DP = 18f / 3f       // meter line height       18 px (1.5x: was 12)
val END_DOT_DP = 42f / 3f           // end dot diameter        42 px (1.5x: was 28)
val END_RING_DP = 9f / 3f           // end dot ring width       9 px (1.5x: was 6)
// Outer radius of the end dot (dot + half ring): the track is inset by this so
// the ring is drawn fully inside the meter at 0% and 100%.
val END_OUTER_DP = END_DOT_DP / 2f + END_RING_DP / 2f // 8.5 dp = 25.5 px
val SLIDE_PAD_H_DP = 16f / 3f       // slide padding, sides    16 px
val SLIDE_PAD_TOP_DP = 36f / 3f     // slide padding, top      36 px
val COL_GAP_DP = 88f / 3f           // column gap (left col -> hairline) 88 px
val PCT_COL_DP = 208f / 3f          // big-number column       208 px

// Extra prototype geometry (CSS px x 2 = device px).
val PCT_TEXT_GAP_DP = 36f / 3f      // pct column to text (18 CSS)
// D3 meter canvas: the bar is centred 19 px below the content top, so the
// 18 px track starts at 10 px. The content box is 28 px. The 42 px end dot
// draws in the pad. The top margin (20 px) and caption margin (12 px) keep the
// name line, bar and caption where they were (no pace tick is drawn).
val METER_BAR_CENTRE_DP = 19f / 3f
val METER_TRACK_TOP_DP = METER_BAR_CENTRE_DP - METER_TRACK_DP / 2f // 10 px
val METER_BOTTOM_OVER_DP = 6f / 3f  // quarter-mark overhang below track  6 px
val METER_HEIGHT_DP = 28f / 3f      // layout content box, fixed: 28 px
// G1: glow drawing room — the used-fill shadow is clipped to the MeterView
// canvas (software layer), so the canvas is grown by this pad on each side and
// the bar block (track + overhang) stays at its exact layout position.
// 72 px (24 dp) matches the 24 dp glow: the fade is ~2 sigma by the view edge.
val METER_GLOW_PAD_DP = 72f / 3f   // glow room, each side        72 px
// Gaps (device px): name-line box bottom -> content top = 20 (kept so the bar
// does not move); content bottom -> caption box top = 12.
val METER_TOP_DP = 20f / 3f         // meter top margin: 20 px
val CAPTION_TOP_DP = 12f / 3f       // caption top margin: 12 px
// The caption sits 18 px lower than before, and the meter block below the name
// line is trimmed by 48 px at its bottom, so the row block keeps its measured
// 110 px height and the row stays centred where it was: name line and % stay.
val METER_BOTTOM_TRIM_DP = 48f / 3f // meter bottom margin: -48 px
val CAPTION_HANG_DP = 18f / 3f      // caption bottom margin: -18 px
val HEADER_PAD_BOTTOM_DP = 28f / 3f // header -> first row (14 CSS)
val SPEND_PAD_START_DP = 20f        // hairline -> spend text (30 CSS = 60 px)
val SLIDE_PAD_BOTTOM_DP = 4f        // slide padding, bottom (6 CSS = 12 px)
val ICON_DP = 40f / 3f              // header icon (20 CSS = 40 px)
val HD_GAP_DP = 20f / 3f            // header item gap (10 CSS = 20 px)
val DOT_ICON_DP = 10f / 3f          // small status dot (5 CSS = 10 px)
val DOT_TEXT_GAP_DP = 12f / 3f      // dot -> text gap (6 CSS = 12 px)
val PCT_SIGN_RAISE_DP = 12f         // "%" raise (18 CSS = 36 px)
val ROW_GAP_DP = 24f / 3f           // title -> status gap (12 CSS = 24 px)
val RESET_GAP_DP = 24f / 3f         // status -> resets gap (12 CSS = 24 px)
val SIGN_GAP_DP = 4f / 3f           // number -> "%" gap (2 CSS = 4 px)
val PAIR_GAP_DP = 68f / 3f          // Today | Last 7 days gap (34 CSS = 68 px)
val AVG_PAD_TOP_DP = 8f / 3f        // avg line pad top (4 CSS = 8 px)
val AVG_PAD_BOTTOM_DP = 8f          // avg line pad bottom (12 CSS = 24 px)
val BARS_H_DP = 380f / 3f           // 7-day chart height (190 CSS max = 380 px)
val DOTS_TOP_DP = 4f               // pager dots top margin (6 CSS = 12 px)
val DOT_GAP_HALF_DP = 8f / 3f      // gap between dots, each side (4 CSS = 8 px)

// ------------------------------------------------- L2: slide index (pure)

/** Clamp a slide index into `pageCount` (empty pager -> 0). */
fun clampSlide(index: Int, pageCount: Int): Int =
    if (pageCount <= 0) 0 else index.coerceIn(0, pageCount - 1)

/** Slide index under a scroll offset (prototype `cur()`): nearest page. */
fun slideIndex(scrollX: Int, pageWidth: Int, pageCount: Int): Int {
    if (pageWidth <= 0 || pageCount <= 0) return 0
    return clampSlide((scrollX + pageWidth / 2) / pageWidth, pageCount)
}

fun nextSlide(current: Int, pageCount: Int): Int = clampSlide(current + 1, pageCount)

fun prevSlide(current: Int, pageCount: Int): Int = clampSlide(current - 1, pageCount)

// ------------------------------------------- L1: meter + outlook (pure)

/** Big-number "%" colour: green < 50, amber 50-79, red >= 80 (prototype `tone`). */
fun levelColor(usedPercent: Double): Int = when {
    usedPercent >= 80.0 -> Theme.RED
    usedPercent >= 50.0 -> Theme.AMBER
    else -> Theme.GREEN
}

/**
 * Pace status + projection (prototype `outlook()`):
 * `projected = used / (elapsed / 100)`; projected >= 100 -> "Runs out in
 * ~<fullIn>" (red); used > elapsed + 8 -> "Burning fast" (amber);
 * used < elapsed - 15 -> "Plenty left" (muted); else "On pace" (green).
 * Unknown/zero elapsed -> no projection and no status text (never invented).
 */
data class Outlook(
    val text: String,
    val color: Int,
    /** Projected used% at reset (uncapped); null when there is no projection. */
    val projected: Double?,
    /** Projection reaches 100 before reset. */
    val hitsLimit: Boolean,
)

fun outlook(usedPercent: Double, elapsedPercent: Double?, fullIn: String? = null): Outlook {
    val projected = if (elapsedPercent != null && elapsedPercent > 0.0) {
        usedPercent / (elapsedPercent / 100.0)
    } else {
        null
    }
    if (projected != null && projected >= 100.0) {
        return Outlook(
            text = if (fullIn != null) I18n.t.runsOutIn(fullIn) else I18n.t.runsOut,
            color = Theme.RED,
            projected = projected,
            hitsLimit = true,
        )
    }
    if (elapsedPercent == null) return Outlook("", Theme.TEXT2, null, false)
    val (text, color) = when {
        usedPercent > elapsedPercent + 8 -> I18n.t.burningFast to Theme.AMBER
        usedPercent < elapsedPercent - 15 -> I18n.t.plentyLeft to Theme.TEXT2
        else -> I18n.t.onPace to Theme.GREEN
    }
    return Outlook(text, color, projected, false)
}

/**
 * Seconds until used% reaches 100 at the current pace ("full in"), or null
 * when not computable (no usage yet, already full, or no window progress).
 */
fun fullInSeconds(
    usedPercent: Double,
    elapsedPercent: Double?,
    windowSeconds: Double?,
): Double? {
    if (usedPercent <= 0.0 || usedPercent >= 100.0) return null
    if (elapsedPercent == null || elapsedPercent <= 0.0) return null
    if (windowSeconds == null || windowSeconds <= 0.0) return null
    val elapsedS = windowSeconds * elapsedPercent / 100.0
    return elapsedS * (100.0 - usedPercent) / usedPercent
}

/** Row title: wire `label`, falling back to the kind-derived label. */
fun limitTitle(l: LimitWindow): String =
    l.label.trim().ifBlank { limitLabel(l.kind) }

/** Everything one limit row shows (prototype `meter()`); G21-safe. */
data class MeterRow(
    val title: String,
    val usedPercent: Double,
    /** Big number without the "%" sign. */
    val usedText: String,
    val levelColor: Int,
    val statusText: String,
    val statusColor: Int,
    /** "resets 21:40 · 2h 14m" / [RESET_NOTE] / "—". */
    val resetsText: String,
    /** Projected used% at reset to draw; null = no projection. */
    val projectedPercent: Double?,
    val pacePercent: Double?,
    val captionLeft: String,
    val captionRight: String,
    val captionRightColor: Int,
    /** Projection reaches 100 before reset (red end dot + caption). */
    val hitsLimit: Boolean,
)

/**
 * Assembles one limit row: G21 first (past reset -> 0% + "reset" everywhere,
 * unknown reset -> "—" and no projection), then the prototype meter maths.
 */
fun meterRow(
    l: LimitWindow,
    nowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): MeterRow {
    val title = limitTitle(l)
    if (windowExpired(l.resetsAt, nowMs)) {
        return MeterRow(
            title = title,
            usedPercent = 0.0,
            usedText = "0",
            levelColor = levelColor(0.0),
            statusText = RESET_NOTE,
            statusColor = Theme.TEXT2,
            resetsText = RESET_NOTE,
            projectedPercent = null,
            pacePercent = null,
            captionLeft = "",
            captionRight = "",
            captionRightColor = Theme.TEXT3,
            hitsLimit = false,
        )
    }
    val used = l.usedPercent
    val resetMs = Format.parseRfc3339(l.resetsAt)
    val fullIn = fullInSeconds(used, l.elapsedPercent, l.windowSeconds)
        ?.let { limitCountdown(nowMs + (it * 1000).toLong(), nowMs) }
    val o = outlook(used, l.elapsedPercent, fullIn)
    // Projection is "at reset": only a known future reset has one.
    val canProject = resetMs != null && resetMs > nowMs && o.projected != null
    return MeterRow(
        title = title,
        usedPercent = used,
        usedText = Format.percent(used).removeSuffix("%"),
        levelColor = levelColor(used),
        statusText = o.text,
        statusColor = o.color,
        resetsText = if (resetMs == null) "—"
        else I18n.t.resets(Format.hhmm(resetMs, zone), limitCountdown(resetMs, nowMs)),
        projectedPercent = if (canProject) o.projected?.coerceIn(0.0, 100.0) else null,
        pacePercent = l.elapsedPercent?.coerceIn(0.0, 100.0),
        captionLeft = l.elapsedPercent?.let { I18n.t.evenPace("${it.roundToInt()}%") } ?: "",
        captionRight = when {
            !canProject -> ""
            o.hitsLimit -> I18n.t.limitHitBeforeReset
            else -> I18n.t.atReset("${Math.round(o.projected!!)}%")
        },
        captionRightColor = if (o.hitsLimit && canProject) Theme.RED else Theme.TEXT3,
        hitsLimit = o.hitsLimit && canProject,
    )
}

// ---------------------------------------------- L1: spend chart (pure)

/** 7-day cost bars (prototype `drawBars` geometry). */
data class BarChart(
    val max: Double,
    val avg: Double,
    /** Bar heights as 0..1 fractions of the chart; always 7 entries. */
    val heights: List<Double>,
)

/**
 * Bar geometry from `dayCosts` (oldest first, today last): nulls are unpriced
 * days drawn as zero; the average is over all 7 slots.
 */
fun barChart(dayCosts: List<Double?>?): BarChart {
    val src = dayCosts.orEmpty().takeLast(7)
    val days = List(7) { i -> src.getOrNull(i - (7 - src.size)) }
    val vals = days.map { it ?: 0.0 }
    val max = vals.max()
    val avg = vals.sum() / 7.0
    val heights = if (max <= 0.0) List(7) { 0.0 } else vals.map { it / max }
    return BarChart(max, avg, heights)
}

/** Six single-letter weekday labels, oldest first; index 6 is today. */
fun dayLetters(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): List<String> {
    val letters = I18n.t.dayLetters
    val todayIdx = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zone).dayOfWeek.value % 7
    return (6 downTo 1).map { d -> letters[(todayIdx - d + 7) % 7] }
}

/**
 * Provider tint glow geometry `[cx, cy, rx, ry]`: an interior elliptical pool
 * whose zero-alpha ring lies strictly inside the slide, so the fade never
 * meets an edge (the slide clip stays as a safety). Containment contract
 * (w, h >= 2): `rx < cx < w - rx`, `ry < cy < h - ry`, all values > 0.
 */
internal fun tintGlowGeometry(w: Int, h: Int): FloatArray = floatArrayOf(
    0.28f * w, 0.22f * h, // center: slightly up-left of middle
    0.27f * w, 0.21f * h, // semi-axes: 0.01w / 0.01h margin before each edge
)

// ---------------------------- F1/F6/F10: bind planning (pure, JVM-tested)
// The views below apply EXACTLY the writes these plans return: an empty plan
// means zero view writes, and a stable structure plan means zero rebuilds.

/** Everything one meter row's views display (F1: field-level rebind). */
data class MeterFields(
    val usedText: String,
    val levelColor: Int,
    val statusText: String,
    val statusColor: Int,
    val dotVisible: Boolean,
    val resetsText: String,
    val usedPercent: Float,
    val projectedPercent: Float?,
    val hitsLimit: Boolean,
    val capLeft: String,
    val capRight: String,
    val capRightColor: Int,
)

/** [MeterRow] -> displayed fields. */
fun meterFields(r: MeterRow): MeterFields = MeterFields(
    usedText = r.usedText,
    levelColor = r.levelColor,
    statusText = r.statusText,
    statusColor = r.statusColor,
    dotVisible = r.statusText.isNotEmpty(),
    resetsText = r.resetsText,
    usedPercent = r.usedPercent.toFloat(),
    projectedPercent = r.projectedPercent?.toFloat(),
    hitsLimit = r.hitsLimit,
    capLeft = r.captionLeft,
    capRight = r.captionRight,
    capRightColor = r.captionRightColor,
)

/** Which row fields a rebind must write (values always taken from `next`). */
enum class MeterWrite {
    USED_TEXT,
    LEVEL_COLOR,
    STATUS_TEXT,
    STATUS_COLOR,
    DOT_VISIBILITY,
    RESETS_TEXT,
    USED_PERCENT,
    PROJECTED,
    HITS_LIMIT,
    CAP_LEFT,
    CAP_RIGHT,
    CAP_RIGHT_COLOR,
}

/** Writes to go from [prev] to [next]; empty = zero view writes. */
fun meterWrites(prev: MeterFields?, next: MeterFields): Set<MeterWrite> {
    if (prev == null) return MeterWrite.entries.toSet()
    val w = EnumSet.noneOf(MeterWrite::class.java)
    if (prev.usedText != next.usedText) w.add(MeterWrite.USED_TEXT)
    if (prev.levelColor != next.levelColor) w.add(MeterWrite.LEVEL_COLOR)
    if (prev.statusText != next.statusText) w.add(MeterWrite.STATUS_TEXT)
    if (prev.statusColor != next.statusColor) w.add(MeterWrite.STATUS_COLOR)
    if (prev.dotVisible != next.dotVisible) w.add(MeterWrite.DOT_VISIBILITY)
    if (prev.resetsText != next.resetsText) w.add(MeterWrite.RESETS_TEXT)
    if (prev.usedPercent != next.usedPercent) w.add(MeterWrite.USED_PERCENT)
    if (prev.projectedPercent != next.projectedPercent) w.add(MeterWrite.PROJECTED)
    if (prev.hitsLimit != next.hitsLimit) w.add(MeterWrite.HITS_LIMIT)
    if (prev.capLeft != next.capLeft) w.add(MeterWrite.CAP_LEFT)
    if (prev.capRight != next.capRight) w.add(MeterWrite.CAP_RIGHT)
    if (prev.capRightColor != next.capRightColor) w.add(MeterWrite.CAP_RIGHT_COLOR)
    return w
}

/** Slide bars (SpendBarsView) fields. */
data class BarsFields(
    val dayCosts: List<Double?>,
    val accent: Int,
    val labels: List<String>,
    val avgText: String,
    val todayText: String,
)

/**
 * Everything one slide's non-row views display. `plan`/`updated` of "" hide
 * their marker (presence is a field, never a structural change).
 */
data class SlideFields(
    val name: String,
    val plan: String,
    val updated: String,
    val updatedDim: Boolean,
    val todayText: String,
    val sevenText: String,
    val avgLine: String,
    val bars: BarsFields,
)

/** Provider -> displayed slide fields (F1: text/colors rebind without layout). */
fun slideFields(p: Provider, nowMs: Long, dimUpdated: Boolean): SlideFields {
    val chart = barChart(p.totals.dayCosts)
    val avg = p.totals.dayCosts?.let { chart.avg } ?: (p.totals.sevenDay.costUsd?.div(7.0))
    val today = p.totals.today.costUsd
    val freshMs = limitsSource(p.sources)?.freshness?.lastSuccessAt?.let(Format::parseRfc3339)
    return SlideFields(
        name = p.displayName,
        plan = p.planLabel.orEmpty(),
        updated = freshMs?.let { I18n.t.updated(Format.ago(it, nowMs)) }.orEmpty(),
        updatedDim = dimUpdated,
        todayText = costAmt(p.totals.today.costUsd),
        sevenText = costAmt(p.totals.sevenDay.costUsd),
        avgLine = avgLineText(avg, today),
        bars = BarsFields(
            dayCosts = p.totals.dayCosts.orEmpty(),
            accent = Theme.providerAccent(p.id),
            labels = dayLetters(nowMs),
            avgText = avg?.let { I18n.t.avg(costAmt(it)) } ?: "",
            todayText = costAmt(today).takeIf { today != null } ?: "",
        ),
    )
}

/** Which slide fields a rebind must write. */
enum class SlideWrite {
    NAME,
    PLAN,
    UPDATED_TEXT,
    UPDATED_DIM,
    TODAY,
    SEVEN,
    AVG_LINE,
    BAR_COSTS,
    BAR_ACCENT,
    BAR_LABELS,
    BAR_AVG_TEXT,
    BAR_TODAY_TEXT,
}

/** Writes to go from [prev] to [next]; empty = zero view writes. */
fun slideWrites(prev: SlideFields?, next: SlideFields): Set<SlideWrite> {
    if (prev == null) return SlideWrite.entries.toSet()
    val w = EnumSet.noneOf(SlideWrite::class.java)
    if (prev.name != next.name) w.add(SlideWrite.NAME)
    if (prev.plan != next.plan) w.add(SlideWrite.PLAN)
    if (prev.updated != next.updated) w.add(SlideWrite.UPDATED_TEXT)
    if (prev.updatedDim != next.updatedDim) w.add(SlideWrite.UPDATED_DIM)
    if (prev.todayText != next.todayText) w.add(SlideWrite.TODAY)
    if (prev.sevenText != next.sevenText) w.add(SlideWrite.SEVEN)
    if (prev.avgLine != next.avgLine) w.add(SlideWrite.AVG_LINE)
    if (prev.bars.dayCosts != next.bars.dayCosts) w.add(SlideWrite.BAR_COSTS)
    if (prev.bars.accent != next.bars.accent) w.add(SlideWrite.BAR_ACCENT)
    if (prev.bars.labels != next.bars.labels) w.add(SlideWrite.BAR_LABELS)
    if (prev.bars.avgText != next.bars.avgText) w.add(SlideWrite.BAR_AVG_TEXT)
    if (prev.bars.todayText != next.bars.todayText) w.add(SlideWrite.BAR_TODAY_TEXT)
    return w
}

/** F1: meter-row identity — the window's kind + label. */
fun windowIdentity(l: LimitWindow): String = "${l.kind}\u0001${l.label}"

/**
 * F1: identity list of a provider's windows, deduplicated (two windows
 * sharing kind+label keep distinct keys so rows never collide).
 */
fun windowIdentities(limits: List<LimitWindow>): List<String> {
    val seen = HashMap<String, Int>(limits.size)
    return limits.map { l ->
        val base = windowIdentity(l)
        val n = seen.merge(base, 1) { a, b -> a + b }!!
        if (n == 1) base else "$base\u0002$n"
    }
}

/**
 * F1: identity-keyed row reconcile. `changed` only when the window set or
 * order actually differs — re-binding identical windows keeps every view.
 */
data class RowReconcile(val changed: Boolean, val order: List<String>, val drop: List<String>)

fun reconcileRows(existing: List<String>, incoming: List<String>): RowReconcile = RowReconcile(
    changed = existing != incoming,
    order = incoming,
    drop = existing.filter { it !in incoming },
)

/**
 * F1: keyed slide-structure reconcile. `changed` only on provider insert,
 * remove or reorder (a data update keeps the cards); `page` is the page to
 * restore — the SELECTED provider's index in the incoming order (selection
 * survives reordering), clamped when it disappeared.
 */
data class SlideStructure(val changed: Boolean, val page: Int)

fun slideStructure(
    existing: List<String>,
    incoming: List<String>,
    selectedId: String?,
    oldPage: Int,
): SlideStructure {
    val changed = existing != incoming
    if (!changed) return SlideStructure(false, oldPage)
    val page = if (selectedId != null && selectedId in incoming) incoming.indexOf(selectedId)
    else clampSlide(oldPage, incoming.size)
    return SlideStructure(true, page)
}

