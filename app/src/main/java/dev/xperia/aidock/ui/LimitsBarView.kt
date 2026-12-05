package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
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
import kotlin.math.abs

private val BORDER_LIMITS = 0xFF3A414B.toInt()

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
        names.isEmpty() -> "Plan"
        names.size == 1 -> names[0]
        else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
    }
    val action = if (inLimits) "back to sessions" else "show limit details"
    return "$joined plan limits, $action"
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
const val RESET_NOTE = "reset"

/** G21: wire labels ("5h"/"7d"/"5-hour"/"Weekly") are ignored; display maps from kind. */
fun limitLabel(kind: LimitKind): String = when (kind) {
    LimitKind.FIVE_HOUR -> "5h"
    LimitKind.WEEKLY -> "Week"
    LimitKind.MODEL_WEEKLY -> "Week" // unreachable: displayLimits() drops Opus windows
}

/** G21 choke point: Opus (model_weekly) windows are no longer rendered anywhere. */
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
            "rate limited, retry ${retryMinutesText(retryAfterSeconds)}"
        } else {
            "rate limited"
        }
    LimitsReason.NETWORK -> "network error"
    LimitsReason.UNAVAILABLE -> error?.takeIf { it.isNotBlank() } ?: "limits unavailable"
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
    g.unavailable -> g.reasonText ?: "limits unavailable"
    else -> (g.items.map(::barItemText) + listOfNotNull(g.asOfText)).joinToString("  ")
}

fun barLineText(groups: List<LimitsBarGroup>): String =
    groups.joinToString("  |  ") { barGroupText(it) }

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

/** G18 app icon view: Codex logo PNG (rounded) or the Claude spark. */
fun appIconView(context: Context, name: String, cornerDp: Int): View = when (appIconFor(name)) {
    AppIcon.PNG_LOGO -> ImageView(context).apply {
        setImageResource(R.drawable.codex_logo)
        scaleType = ImageView.ScaleType.FIT_CENTER
        roundCorners(this, cornerDp)
    }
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

    /** Ticking cell: past `resetMs` zeroes the value and freezes the note. */
    private class TickCell(val value: TextView, val countdown: TextView, val resetMs: Long?)

    private val countdowns = ArrayList<TickCell>(8)
    private var boundKey: String? = null
    private var toggle: (() -> Unit)? = null
    private var appNames: List<String> = emptyList()
    private var limitsMode = false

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

        detailsLabel.text = "Details ›"
        detailsLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        detailsLabel.setTextColor(Theme.TEXT2)
        detailsLabel.maxLines = 1
        detailsLabel.gravity = Gravity.CENTER_VERTICAL
        detailsLabel.typeface = weight600()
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

    fun bind(providers: List<Provider>, nowMs: Long) {
        // Rebuild only when the presented data changes (countdowns tick separately).
        val key = buildString {
            for (p in providers) {
                append(p.displayName)
                for (l in p.limits) {
                    append('\u0001').append(l.label).append('|')
                        .append(l.usedPercent).append('|').append(l.resetsAt)
                }
                val f = limitsSource(p.sources)?.freshness
                append('\u0002').append(f?.error).append('|').append(f?.errorKind).append('|')
                    .append(f?.retryAfterSeconds).append('|')
                    .append(f?.stale).append('|').append(f?.lastSuccessAt)
                append('\u0000')
            }
        }
        if (key == boundKey) return
        boundKey = key
        appNames = providers.map { it.displayName }
        updateTalkLabel()
        groupsContainer.removeAllViews()
        countdowns.clear()
        for ((idx, p) in providers.withIndex()) {
            if (idx > 0) {
                groupsContainer.addView(
                    View(context).apply { setBackgroundColor(Theme.SECTION_RULE) },
                    LayoutParams(dp(1), dp(16)).apply {
                        marginStart = dp(8)
                        marginEnd = dp(8)
                    },
                )
            }
            groupsContainer.addView(groupRow(p, nowMs))
        }
    }

    /** 1 s tick — countdown text, plus 0%/[RESET_NOTE] once a reset passes. */
    fun tick(nowMs: Long) {
        for (c in countdowns) {
            val resetMs = c.resetMs ?: continue
            if (resetMs <= nowMs) {
                Theme.setText(c.value, Format.percent(0.0))
                c.value.setTextColor(barValueColor(false))
                Theme.setText(c.countdown, RESET_NOTE)
            } else {
                Theme.setText(c.countdown, limitCountdown(resetMs, nowMs))
            }
        }
    }

    /** Limits mode swaps the pinned label and lights the border. */
    fun setLimitsMode(inLimits: Boolean) {
        limitsMode = inLimits
        detailsLabel.text = if (inLimits) "‹ Sessions" else "Details ›"
        shell.setStroke(dp(1), if (inLimits) BORDER_LIMITS else Theme.BORDER)
        updateTalkLabel()
    }

    /** G18: the bar's TalkBack label names BOTH apps, not the visible hint. */
    private fun updateTalkLabel() {
        contentDescription = barTalkLabel(appNames, limitsMode)
    }

    private fun groupRow(p: Provider, nowMs: Long): LinearLayout {
        val g = barGroup(p.displayName, p.limits, nowMs, providerLimitsStatus(p, nowMs))
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // G18: the app ICON replaces the words "Claude"/"Codex" in the bar.
        row.addView(appIconView(context, g.name, 3), LayoutParams(dp(14), dp(14)))
        row.contentDescription = "${g.name} ${barGroupText(g)}" 
        if (g.unavailable) {
            row.addView(
                text(10.5f, Theme.TEXT2, "· ${g.reasonText ?: "limits unavailable"}"),
                itemParams(),
            )
            return row
        }
        row.alpha = if (g.dimmed) LAST_GOOD_ALPHA else 1f
        for (item in g.items) {
            val cell = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            cell.addView(text(10.5f, Theme.TEXT2, item.key))
            val valueTv = text(10.5f, barValueColor(item.red), item.value, weight600())
            cell.addView(valueTv, subParams())
            if (item.countdown != null) {
                val cd = text(10.5f, Theme.TEXT3, item.countdown)
                countdowns.add(TickCell(valueTv, cd, item.resetMs))
                cell.addView(cd, subParams())
            }
            row.addView(cell, itemParams())
        }
        if (g.asOfText != null) row.addView(text(10.5f, Theme.TEXT3, g.asOfText), itemParams())
        return row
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

    // ponytail: weight 600 is exact on API 28+; API 26-27 renders bold 700 — drop fallback at minSdk 28.
    private fun weight600(): Typeface =
        if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, 600, false)
        else Typeface.DEFAULT_BOLD

    private companion object {
        const val BAR_HEIGHT_DP = 34

        /** C4: dimmed last-good values (about 50-60% opacity). */
        const val LAST_GOOD_ALPHA = 0.55f
    }
}
