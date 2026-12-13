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
import dev.xperia.aidock.data.KeepScreenOn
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
    return "${Format.hhmm(resetMs, zone)} · in ${limitCountdown(resetMs, nowMs)}"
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
    "${costAmt(todayUsd)} today · ${costAmt(sevenUsd)} last 7 days"

/**
 * B11, one line exactly: "avg $1.68/day · today above avg" (today >= avg) or
 * "avg $1.68/day · today below avg". Money always 2 decimals. No average -> "".
 */
fun avgLineText(avgUsd: Double?, todayUsd: Double?): String {
    if (avgUsd == null) return ""
    val avg = costAmt(avgUsd)
    return when {
        todayUsd == null -> "avg $avg/day"
        todayUsd >= avgUsd -> "avg $avg/day · today above avg"
        else -> "avg $avg/day · today below avg"
    }
}

/** G21: "as of 19:31" marker (device-local time); the view always shows it when known. */
fun asOfText(lastSuccessAtMs: Long?, zone: ZoneId = ZoneId.systemDefault()): String? =
    lastSuccessAtMs?.let { "as of ${Format.hhmm(it, zone)}" }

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
            text = if (fullIn != null) "Runs out in ~$fullIn" else "Runs out",
            color = Theme.RED,
            projected = projected,
            hitsLimit = true,
        )
    }
    if (elapsedPercent == null) return Outlook("", Theme.TEXT2, null, false)
    val (text, color) = when {
        usedPercent > elapsedPercent + 8 -> "Burning fast" to Theme.AMBER
        usedPercent < elapsedPercent - 15 -> "Plenty left" to Theme.TEXT2
        else -> "On pace" to Theme.GREEN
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
        else "resets ${Format.hhmm(resetMs, zone)} · ${limitCountdown(resetMs, nowMs)}",
        projectedPercent = if (canProject) o.projected?.coerceIn(0.0, 100.0) else null,
        pacePercent = l.elapsedPercent?.coerceIn(0.0, 100.0),
        captionLeft = l.elapsedPercent?.let { "even pace ${it.roundToInt()}%" } ?: "",
        captionRight = when {
            !canProject -> ""
            o.hitsLimit -> "limit hit before reset"
            else -> "~${Math.round(o.projected!!)}% at reset"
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
    val letters = listOf("S", "M", "T", "W", "T", "F", "S")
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
        updated = freshMs?.let { "updated ${Format.ago(it, nowMs)}" }.orEmpty(),
        updatedDim = dimUpdated,
        todayText = costAmt(p.totals.today.costUsd),
        sevenText = costAmt(p.totals.sevenDay.costUsd),
        avgLine = avgLineText(avg, today),
        bars = BarsFields(
            dayCosts = p.totals.dayCosts.orEmpty(),
            accent = Theme.providerAccent(p.id),
            labels = dayLetters(nowMs),
            avgText = avg?.let { "avg ${costAmt(it)}" } ?: "",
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

/** Footer text for the keep-screen-on toggle, e.g. "Screen on: charging ›". */
fun keepScreenOnLabel(mode: KeepScreenOn): String = "Screen on: ${mode.key} ›"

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

    /**
     * "Keep screen on" footer: one tappable line under the dots. Tapping it
     * cycles the mode (charging -> always -> never); the owner saves the
     * setting and re-applies the window flag via [onKeepScreenOnTap].
     */
    val keepScreenOnRow = TextView(context).apply {
        textSize = 12f
        setTextColor(Theme.TEXT_DIM)
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dpf(12f), dpf(6f), dpf(12f), dpf(6f))
        isClickable = true
        isFocusable = true
        setOnClickListener { onKeepScreenOnTap?.invoke() }
    }

    /** Called on a footer tap; the owner cycles and persists the mode. */
    var onKeepScreenOnTap: (() -> Unit)? = null

    /** Show the current keep-screen-on mode in the footer. */
    fun setKeepScreenOn(mode: KeepScreenOn) {
        keepScreenOnRow.text = keepScreenOnLabel(mode)
    }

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
        addView(
            keepScreenOnRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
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
            spendCol("Today", todayText),
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        pair.addView(
            spendCol("Last 7 days", sevenText),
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
