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

data class LimitsBarItem(
    val key: String,
    val value: String,
    val countdown: String?,
    val red: Boolean,
    /** Parsed `resetsAt`; ticking zeroes the item once it passes. */
    val resetMs: Long? = null,
)

data class LimitsBarGroup(
    val name: String,
    val items: List<LimitsBarItem>,
    val unavailable: Boolean,
    /** "rate limited, retry 4m" / "network error" / wire `error` text / "limits unavailable". */
    val reasonText: String? = null,
    /** "as of 19:31" marker; shown only for data older than [AS_OF_MIN_AGE_MS]. */
    val asOfText: String? = null,
    val dimmed: Boolean = false,
)

/** G18 app icon: the Claude spark (code-drawn) or the official Codex PNG. */
enum class AppIcon { SPARK, PNG_LOGO }

fun appIconFor(name: String): AppIcon = when (name) {
    "Codex" -> AppIcon.PNG_LOGO
    else -> AppIcon.SPARK
}

/** v6 star: 24 points, alternating radius 3.2/11.5 around (12,12), 24x24 box. */
fun claudeSparkPoints(): List<Pair<Float, Float>> = (0 until 24).map { i ->
    val a = Math.PI * i / 12 - Math.PI / 2
    val r = if (i % 2 == 1) 3.2 else 11.5
    (12 + r * Math.cos(a)).toFloat() to (12 + r * Math.sin(a)).toFloat()
}

/** Bar TalkBack label naming BOTH apps (G18): "... plan limits, <action>". */
fun barTalkLabel(appNames: List<String>, inLimits: Boolean): String {
    val names = appNames.filter { it.isNotBlank() }
    val joined = when {
        names.isEmpty() -> I18n.t.plan
        names.size == 1 -> names[0]
        else -> names.dropLast(1).joinToString(", ") + " ${I18n.t.andWord} " + names.last()
    }
    val action = if (inLimits) I18n.t.barBackToSessions else I18n.t.barShowDetails
    return I18n.t.planLimits(joined, action)
}

/** Bar/table value colour: red at >= 90% (G7/G18), normal text otherwise. */
fun barValueColor(red: Boolean): Int = if (red) Theme.RED else Theme.TEXT

// ------------------------------------------------------------ U4 (limits toggle)

/** U4: the bar toggle's pure flip (JVM-tested). */
fun toggleLimits(current: Boolean): Boolean = !current

/** U4: pure visibility mapping for the limits page (JVM-tested). */
fun limitsVisible(showLimits: Boolean): Boolean = showLimits

// ------------------------------------------------------------ C4 (limits reason + last-good)

/** Why a provider's limits are unavailable (C4). G21: sign-in reasons are gone. */
enum class LimitsReason { RATE_LIMITED, NETWORK, UNAVAILABLE }

/** C4 display state for one provider's limits. */
enum class LimitsDisplay { OK, LAST_GOOD, UNAVAILABLE }

data class LimitsStatus(
    val display: LimitsDisplay,
    val reason: LimitsReason,
    val retryAfterSeconds: Long?,
    val asOfMs: Long?,
    /** Wire `error` text; rendered verbatim for [LimitsReason.UNAVAILABLE]. */
    val errorText: String? = null,
)

/** G21: the bar's "as of HH:MM" marker shows only for data older than this. */
const val AS_OF_MIN_AGE_MS = 30 * 60_000L

/** One consistent phrase for a window whose reset time has passed. */
val RESET_NOTE: String get() = I18n.t.resetNote

/** G21: wire labels ("5h"/"7d"/"5-hour"/"Weekly") are ignored; display maps from kind. */
fun limitLabel(kind: LimitKind): String = when (kind) {
    LimitKind.FIVE_HOUR -> "5h"
    LimitKind.WEEKLY -> I18n.t.week
    LimitKind.MODEL_WEEKLY -> I18n.t.week // unreachable: displayLimits() drops model_weekly windows
}

/** G21 choke point: model_weekly (per-model, Fable) windows are not rendered in the bar. */
fun displayLimits(limits: List<LimitWindow>): List<LimitWindow> =
    limits.filter { it.kind != LimitKind.MODEL_WEEKLY }

/**
 * G21 reason mapping: the wire `errorKind` when present (`rate_limited` ->
 * rate limited; `network` -> network error; `unknown`/unrecognized incl. the
 * retired `sign_in_expired` -> generic). Text inference from `error` keywords
 * (429/rate -> rate limited; network/timeout/connect -> network error) is the
 * fallback only when `errorKind` is absent (old agents).
 */
fun limitsReason(errorKind: String?, error: String?): LimitsReason = when (errorKind) {
    "rate_limited" -> LimitsReason.RATE_LIMITED
    "network" -> LimitsReason.NETWORK
    null -> {
        val e = error?.lowercase().orEmpty()
        when {
            e.contains("429") || e.contains("rate") -> LimitsReason.RATE_LIMITED
            e.contains("network") || e.contains("timeout") || e.contains("connect") ->
                LimitsReason.NETWORK
            else -> LimitsReason.UNAVAILABLE
        }
    }
    else -> LimitsReason.UNAVAILABLE
}

/** "4m" from retryAfterSeconds: rounded to minutes, at least 1m. */
fun retryMinutesText(retryAfterSeconds: Long): String =
    "${((retryAfterSeconds + 30) / 60).coerceAtLeast(1)}m"

/**
 * The one reason-text mapping. `rate_limited`/`network` keep their explicit
 * texts; anything generic with a wire `error` text renders that text verbatim
 * ("unknown" + text -> the text), else "limits unavailable".
 */
fun limitsReasonText(
    reason: LimitsReason,
    retryAfterSeconds: Long? = null,
    error: String? = null,
): String = when (reason) {
    LimitsReason.RATE_LIMITED ->
        if (retryAfterSeconds != null) {
            I18n.t.rateLimitedRetry(retryMinutesText(retryAfterSeconds))
        } else {
            I18n.t.rateLimited
        }
    LimitsReason.NETWORK -> I18n.t.networkError
    LimitsReason.UNAVAILABLE -> error?.takeIf { it.isNotBlank() } ?: I18n.t.limitsUnavailable
}

/**
 * G21 display state. Values are shown whenever they exist — dimmed on a
 * failed fetch (bar marks them "as of HH:MM" only past [AS_OF_MIN_AGE_MS]);
 * only a provider with no values at all is unavailable, showing the reason.
 */
fun limitsStatus(
    hasLimits: Boolean,
    nowMs: Long,
    error: String? = null,
    errorKind: String? = null,
    retryAfterSeconds: Long? = null,
    stale: Boolean = false,
    lastSuccessAtMs: Long? = null,
): LimitsStatus {
    val failed = error != null || errorKind != null || stale
    return when {
        hasLimits && failed ->
            LimitsStatus(LimitsDisplay.LAST_GOOD, LimitsReason.UNAVAILABLE, null, lastSuccessAtMs)
        hasLimits ->
            LimitsStatus(LimitsDisplay.OK, LimitsReason.UNAVAILABLE, null, lastSuccessAtMs)
        failed ->
            LimitsStatus(
                LimitsDisplay.UNAVAILABLE,
                limitsReason(errorKind, error),
                retryAfterSeconds,
                null,
                error,
            )
        else ->
            LimitsStatus(LimitsDisplay.UNAVAILABLE, LimitsReason.UNAVAILABLE, null, null)
    }
}

/**
 * The provider's limits source: the "usage" source (contract `usage_api`)
 * first, else the first source. Local-log freshness never drives the limits
 * display.
 */
fun limitsSource(sources: List<Source>): Source? =
    sources.firstOrNull { it.id.contains("usage", ignoreCase = true) } ?: sources.firstOrNull()

/**
 * C4 status from the wire: `errorKind`/`retryAfterSeconds` from the usage
 * source's freshness drive the reason; text inference kicks in only when
 * `errorKind` is absent (old agents).
 */
fun providerLimitsStatus(p: Provider, nowMs: Long): LimitsStatus {
    val f = limitsSource(p.sources)?.freshness
    return limitsStatus(
        hasLimits = p.limits.isNotEmpty(),
        nowMs = nowMs,
        error = f?.error,
        errorKind = f?.errorKind,
        retryAfterSeconds = f?.retryAfterSeconds?.toLong(),
        stale = f?.stale ?: false,
        lastSuccessAtMs = f?.lastSuccessAt?.let { Format.parseRfc3339(it) },
    )
}

/**
 * Countdown at displayed precision: "2d 4h" / "1h 23m" / "4m 12s" / "45s" /
 * [RESET_NOTE] (past) / "—" (unknown). Integer math only — java.time.Duration
 * .toHoursPart() and friends are Java 9+ and throw NoSuchMethodError on API
 * 26 runtimes (and Format.countdown is JVM-test-only for the same reason).
 */
fun limitCountdown(targetMs: Long?, nowMs: Long): String {
    if (targetMs == null) return "—"
    val remaining = targetMs - nowMs
    if (remaining <= 0) return RESET_NOTE
    val totalSec = remaining / 1000
    val days = totalSec / 86_400
    val hours = (totalSec % 86_400) / 3_600
    val minutes = (totalSec % 3_600) / 60
    val seconds = totalSec % 60
    return when {
        days > 0 -> if (hours > 0) "${days}d ${hours}h" else "${days}d"
        hours > 0 -> if (minutes > 0) "${hours}h ${minutes}m" else "${hours}h"
        minutes > 0 -> if (seconds > 0) "${minutes}m ${seconds}s" else "${minutes}m"
        else -> "${seconds}s"
    }
}

/** G21: a past `resetsAt` renders 0% + [RESET_NOTE]; never a stale high %. */
fun barItem(l: LimitWindow, nowMs: Long): LimitsBarItem {
    val resetMs = Format.parseRfc3339(l.resetsAt)
    val past = resetMs != null && resetMs <= nowMs
    return LimitsBarItem(
        key = limitLabel(l.kind),
        value = Format.percent(if (past) 0.0 else l.usedPercent),
        countdown = if (past) RESET_NOTE else resetMs?.let { limitCountdown(it, nowMs) },
        red = !past && SessionPresentation.isRed(l.usedPercent),
        resetMs = resetMs,
    )
}

fun barGroup(
    name: String,
    limits: List<LimitWindow>,
    nowMs: Long,
    status: LimitsStatus = limitsStatus(hasLimits = limits.isNotEmpty(), nowMs = nowMs),
    zone: ZoneId = ZoneId.systemDefault(),
): LimitsBarGroup {
    val items = displayLimits(limits).map { barItem(it, nowMs) }
    // G21: the bar's "as of HH:MM" only for data OLDER than 30 min — never
    // for fresh-but-failed data.
    val asOf = status.asOfMs
        ?.takeIf { nowMs - it > AS_OF_MIN_AGE_MS }
        ?.let { asOfText(it, zone) }
    return when (status.display) {
        LimitsDisplay.UNAVAILABLE -> LimitsBarGroup(
            name = name,
            items = emptyList(),
            unavailable = true,
            reasonText = limitsReasonText(status.reason, status.retryAfterSeconds, status.errorText),
        )
        LimitsDisplay.LAST_GOOD -> LimitsBarGroup(
            name = name,
            items = items,
            unavailable = false,
            asOfText = asOf,
            dimmed = true,
        )
        LimitsDisplay.OK -> LimitsBarGroup(
            name = name,
            items = items,
            unavailable = false,
            asOfText = asOf,
        )
    }
}

fun barItemText(i: LimitsBarItem): String =
    if (i.countdown == null) "${i.key} ${i.value}" else "${i.key} ${i.value} ${i.countdown}"

/**
 * One bar segment's VISIBLE text (G18): the app icon replaces the name, so
 * the name is never rendered; TalkBack names both apps via [barTalkLabel].
 */
fun barGroupText(g: LimitsBarGroup): String = when {
    g.unavailable -> g.reasonText ?: I18n.t.limitsUnavailable
    else -> (g.items.map(::barItemText) + listOfNotNull(g.asOfText)).joinToString("  ")
}

fun barLineText(groups: List<LimitsBarGroup>): String =
    groups.joinToString("  |  ") { barGroupText(it) }

// ---------------------------- F6: bar bind planning (pure, JVM-tested)
// The view applies EXACTLY the writes these plans return: an empty plan means
// zero view writes, and unchanged provider keys mean zero structure changes.

/** Everything one bar cell displays. */
data class BarCellFields(
    val key: String,
    val value: String,
    val red: Boolean,
    /** null = no countdown cell shown. */
    val countdown: String?,
    /** Parsed `resetsAt` — tick state, never a view write. */
    val resetMs: Long? = null,
)

/** Everything one bar group row displays. */
data class BarGroupFields(
    val name: String,
    val icon: AppIcon,
    val desc: String,
    val dimmed: Boolean,
    /** "· reason" when unavailable, "" otherwise. */
    val reason: String,
    val cells: List<BarCellFields>,
    /** "as of 19:31" marker text, "" when hidden. */
    val asOf: String,
)

/** [LimitsBarGroup] -> displayed fields (displayed strings only, never raw wire). */
fun barGroupFields(g: LimitsBarGroup): BarGroupFields = BarGroupFields(
    name = g.name,
    icon = appIconFor(g.name),
    desc = "${g.name} ${barGroupText(g)}",
    dimmed = g.dimmed,
    reason = if (g.unavailable) "· ${g.reasonText ?: I18n.t.limitsUnavailable}" else "",
    cells = if (g.unavailable) emptyList() else g.items.map {
        BarCellFields(it.key, it.value, it.red, it.countdown, it.resetMs)
    },
    asOf = if (g.unavailable) "" else g.asOfText.orEmpty(),
)

/** Row-level writes (values taken from the next fields). */
enum class BarWrite { DESC, DIM, REASON, AS_OF }

/** Cell-level writes (values taken from the next fields). */
enum class BarCellWrite { KEY, VALUE, RED, COUNTDOWN }

/**
 * F6: per-field diff for one group row. `rebuild` = recreate the row's icon +
 * cells (icon change or cell-count change) — everything is written then.
 */
data class BarGroupDelta(
    val rebuild: Boolean,
    val row: Set<BarWrite>,
    /** Per-cell writes, index-aligned with the next fields. */
    val cells: List<Set<BarCellWrite>>,
) {
    val quiet: Boolean
        get() = !rebuild && row.isEmpty() && cells.all { it.isEmpty() }
}

/** Writes to go from [prev] to [next]; quiet = zero view writes. */
fun barGroupWrites(prev: BarGroupFields?, next: BarGroupFields): BarGroupDelta {
    if (prev == null || prev.icon != next.icon || prev.cells.size != next.cells.size) {
        return BarGroupDelta(rebuild = true, row = emptySet(), cells = emptyList())
    }
    val row = EnumSet.noneOf(BarWrite::class.java)
    if (prev.desc != next.desc) row.add(BarWrite.DESC)
    if (prev.dimmed != next.dimmed) row.add(BarWrite.DIM)
    if (prev.reason != next.reason) row.add(BarWrite.REASON)
    if (prev.asOf != next.asOf) row.add(BarWrite.AS_OF)
    val cells = prev.cells.zip(next.cells).map { (a, b) ->
        val w = EnumSet.noneOf(BarCellWrite::class.java)
        if (a.key != b.key) w.add(BarCellWrite.KEY)
        if (a.value != b.value) w.add(BarCellWrite.VALUE)
        if (a.red != b.red) w.add(BarCellWrite.RED)
        if (a.countdown != b.countdown) w.add(BarCellWrite.COUNTDOWN)
        w
    }
    return BarGroupDelta(rebuild = false, row = row, cells = cells)
}

/** One tick's writes for a countdown cell (F6: expiry styling applies ONCE). */
data class BarTickPlan(
    /** Freeze the cell: 0% + [RESET_NOTE] + neutral colour — exactly once. */
    val expire: Boolean,
    /** New countdown text; null = no write. */
    val countdown: String?,
)

fun barTickPlan(
    alreadyExpired: Boolean,
    lastCountdown: String?,
    resetMs: Long?,
    nowMs: Long,
): BarTickPlan {
    if (resetMs == null) return BarTickPlan(expire = false, countdown = null)
    if (resetMs <= nowMs) return BarTickPlan(expire = !alreadyExpired, countdown = null)
    val c = limitCountdown(resetMs, nowMs)
    return BarTickPlan(expire = false, countdown = if (c == lastCountdown) null else c)
}

