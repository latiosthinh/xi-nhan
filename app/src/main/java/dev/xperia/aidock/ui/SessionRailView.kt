package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.data.BgKind
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import android.view.ViewGroup

/**
 * Pure presentation logic for the C7 session rail (JVM-testable, no Android
 * imports): stat-cell order, header status line, the end-confirm row state
 * machine, and the post-end selection move.
 */

/** One stat cell of the C7 2x3 grid: 9 sp uppercase label over a 12 sp value. */
data class RailStat(val label: String, val value: String, val chips: List<RailChip> = emptyList())

/** C7 stat-cell labels in grid order (row-major, 2 columns). */
val RAIL_STAT_LABELS = listOf("Model", "Started", "Turn", "Tokens", "Context", "Cost")

/**
 * Stat cells in C7 order — Model (no "claude-" prefix), Started, Turn,
 * Tokens, Context, Cost. Values come from [SessionPresentation.sessionModel]:
 * "—" ONLY where the wire value is null.
 */
fun railStats(m: SessionPresentation.SessionModel): List<RailStat> = listOf(
    RailStat(RAIL_STAT_LABELS[0], m.modelText),
    RailStat(RAIL_STAT_LABELS[1], m.startedText),
    RailStat(RAIL_STAT_LABELS[2], m.turnText),
    RailStat(RAIL_STAT_LABELS[3], m.tokensText),
    RailStat(RAIL_STAT_LABELS[4], m.contextText),
    RailStat(RAIL_STAT_LABELS[5], m.costText),
)

/** Header status line: "<project> · <State> · <ago>" (C10). */
/** G26 panel header config (v46): no Clawd; 17 dp bold title clamped to 2 lines. */
data class RailHeaderSpec(
    val hasClawd: Boolean,
    val titleSp: Float,
    val titleMaxLines: Int,
    val titleLineHeight: Float,
    val statusSp: Float,
)

val RAIL_HEADER = RailHeaderSpec(
    hasClawd = false,
    titleSp = 17f,
    titleMaxLines = 2,
    titleLineHeight = 1.2f,
    statusSp = 11f,
)

// ------------------------------------------------------- G26 panel look (v46)

/** v46 gradient mid stop (piecewise-linear ramp breakpoint). */
const val PANEL_GRADIENT_MID_STOP = 0.34f

/** v46 panel chrome: 8 dp corners (tiles keep 6), 2 dp top accent, 12 dp top pad. */
const val RAIL_PANEL_RADIUS_DP = 8
const val RAIL_ACCENT_HEIGHT_DP = 2
const val RAIL_PANEL_TOP_PADDING_DP = 12

/** G27: the stats grid starts this far under the tab strip; row 0's centering band starts up there (above the cell box) and ends at the first rule. */
const val RAIL_STATS_TOP_MARGIN_DP = 6

/** G27: Agents/Tasks rows start this far below the tab underline — matching the Details first-row label tops (measured on the 480 dpi phone: "Sessions" 34 px, "Last active" 32 px below the underline; token 11 dp = 33 px, within 1 px of both). */
const val RAIL_TABS_CONTENT_TOP_GAP_DP = 11

/** G26 eyebrow (9 sp bold uppercase, 0.12 em tracking, orange, 3 dp to the title). */
const val RAIL_EYEBROW_SP = 9f
const val RAIL_EYEBROW_PROJECT = "PROJECT"
const val RAIL_EYEBROW_SESSION = "SESSION"

/** G26: the whole panel dims like the tiles when the link is down. */
const val OFFLINE_PANEL_ALPHA = 0.6f

/**
 * Piecewise-linear sample of the v46 ramp ([Theme.PANEL_GRADIENT_TOP] →
 * [Theme.PANEL_GRADIENT_MID] at [PANEL_GRADIENT_MID_STOP] →
 * [Theme.PANEL_GRADIENT_BOTTOM]) for a static GradientDrawable.setColors —
 * setColors distributes stops evenly, so the 101-entry default lands the mid
 * stop exactly on index 34. Pure JVM maths (no android.*): tested in
 * SessionRailTest.
 */
fun panelRampColors(steps: Int = 101): IntArray {
    require(steps >= 3) { "need at least 3 stops" }
    val out = IntArray(steps)
    for (i in 0 until steps) {
        val t = i / (steps - 1).toFloat()
        out[i] = if (t <= PANEL_GRADIENT_MID_STOP) {
            lerpRgb(
                Theme.PANEL_GRADIENT_TOP, Theme.PANEL_GRADIENT_MID,
                t / PANEL_GRADIENT_MID_STOP,
            )
        } else {
            lerpRgb(
                Theme.PANEL_GRADIENT_MID, Theme.PANEL_GRADIENT_BOTTOM,
                (t - PANEL_GRADIENT_MID_STOP) / (1f - PANEL_GRADIENT_MID_STOP),
            )
        }
    }
    return out
}

/** Channel-wise lerp of two ARGB ints; f is clamped to the segment endpoints. */
private fun lerpRgb(a: Int, b: Int, f: Float): Int {
    fun ch(shift: Int): Int {
        val x = (a ushr shift) and 0xFF
        val y = (b ushr shift) and 0xFF
        return (x + (y - x) * f + 0.5f).toInt()
    }
    return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

/**
 * G15 count chip (Sessions row / tiles): dot + short count text. U2: [icon]
 * chips render the tinted state glyph instead of the dot — count chips are
 * icon + COUNT ([text] = the bare count) — and [desc] is the TalkBack label
 * ("2 working"). The Done chip stays dot + word (icon = null).
 */
data class RailChip(
    val text: String,
    val color: Int,
    val weight: Int,
    val icon: StateIcon? = null,
    val desc: String = text,
)

const val CHIP_NEEDS_YOU = 0xFFFFFFFF.toInt()
const val CHIP_WORKING = 0xFF7EE2A8.toInt()
/** G27 background chip/status word (#9CC2FF). */
const val CHIP_BACKGROUND = 0xFF9CC2FF.toInt()
const val CHIP_DONE = 0xFFC9CED4.toInt()
const val CHIP_IDLE = 0xFF98A1AC.toInt()

/** v6 STATE_COLOR: the status-line state word colour (white for live states). */
fun stateColor(state: SessionState): Int = when (state) {
    SessionState.WAITING, SessionState.WORKING -> Theme.TEXT
    SessionState.BACKGROUND -> CHIP_BACKGROUND
    SessionState.DONE, SessionState.IDLE -> Theme.TEXT2
}

/**
 * G12/G15 session-count chips in v6 order (needs you, working, background,
 * done, idle); zero-count states drop out. U2: needs-you/working/background/
 * idle are icon + COUNT chips (no word — the glyph carries it); "N done"
 * keeps the dot + word chip.
 */
fun sessionChips(sessions: List<Session>, nowMs: Long): List<RailChip> {
    var needsYou = 0
    var working = 0
    var background = 0
    var done = 0
    var idle = 0
    for (s in sessions) {
        when (SessionPresentation.effectiveState(s, nowMs)) {
            SessionState.WAITING -> needsYou++
            SessionState.WORKING -> working++
            SessionState.BACKGROUND -> background++
            SessionState.DONE -> done++
            SessionState.IDLE -> idle++
        }
    }
    val chips = ArrayList<RailChip>(5)
    if (needsYou > 0) {
        chips.add(RailChip("$needsYou", CHIP_NEEDS_YOU, 500, StateIcon.NEEDS_YOU, "$needsYou needs you"))
    }
    if (working > 0) chips.add(RailChip("$working", CHIP_WORKING, 400, StateIcon.WORKING, "$working working"))
    if (background > 0) {
        chips.add(RailChip("$background", CHIP_BACKGROUND, 400, StateIcon.BACKGROUND, "$background background"))
    }
    if (done > 0) chips.add(RailChip("$done done", CHIP_DONE, 400))
    if (idle > 0) chips.add(RailChip("$idle", CHIP_IDLE, 400, StateIcon.IDLE, "$idle idle"))
    return chips
}

// ----------------------------------------------------- G27 panel tab strip

/** G27 right-panel tab (panel-v51 `railTab`). */
enum class RailTab { DETAILS, AGENTS, TASKS }

/**
 * One tab's strip look: label, optional count pill (n > 0 only), selection
 * and enabled state. [contentDescription] is the TalkBack label - disabled
 * tabs say so (aria-disabled equivalent).
 */
data class RailTabModel(
    val tab: RailTab,
    val label: String,
    val count: Int,
    val selected: Boolean,
    val enabled: Boolean,
    val pillText: String?,
    val contentDescription: String,
)

/** The whole strip: three tabs plus the open one. */
data class RailTabsModel(val tabs: List<RailTabModel>, val open: RailTab) {
    fun tab(t: RailTab): RailTabModel = tabs.first { it.tab == t }
}

/**
 * Tab-strip model (Details | Agents [n] | Tasks [n]). The pill shows only
 * above zero; a zero-count tab is disabled (no pill, tap does nothing).
 */
fun railTabs(open: RailTab, agentsCount: Int, tasksCount: Int): RailTabsModel {
    fun one(tab: RailTab, label: String, count: Int, aria: String): RailTabModel {
        val enabled = tab == RailTab.DETAILS || count > 0
        return RailTabModel(
            tab = tab,
            label = label,
            count = count,
            selected = open == tab,
            enabled = enabled,
            pillText = if (tab == RailTab.DETAILS || count == 0) null else count.toString(),
            contentDescription = if (enabled) aria else "$aria (disabled)",
        )
    }
    return RailTabsModel(
        listOf(
            one(RailTab.DETAILS, "Details", 0, "Details"),
            one(RailTab.AGENTS, "Agents", agentsCount, "Subagents: $agentsCount running"),
            one(RailTab.TASKS, "Tasks", tasksCount, "Background tasks: $tasksCount running"),
        ),
        open,
    )
}

/**
 * G27 tab-strip state: the open tab lives across rebinds of the same panel
 * and falls back to Details when its count drops to 0 or the panel target
 * changes. Tapping a zero-count tab never switches (panel-v51).
 */
class RailTabState {
    var open: RailTab = RailTab.DETAILS
        private set

    private var target: String? = null

    /** Rebind to [targetKey] ("session:<id>" / "project:<name>"); returns the tab to show. */
    fun bind(targetKey: String, agentsCount: Int, tasksCount: Int): RailTab {
        if (targetKey != target) {
            target = targetKey
            open = RailTab.DETAILS
        }
        return fallback(agentsCount, tasksCount)
    }

    /** Tab tap: a zero-count tab is a no-op. Returns the tab to show. */
    fun tap(tab: RailTab, agentsCount: Int, tasksCount: Int): RailTab {
        if (tab != RailTab.DETAILS && countOf(tab, agentsCount, tasksCount) == 0) return open
        open = tab
        return open
    }

    private fun fallback(agentsCount: Int, tasksCount: Int): RailTab {
        if (open != RailTab.DETAILS && countOf(open, agentsCount, tasksCount) == 0) {
            open = RailTab.DETAILS
        }
        return open
    }

    private fun countOf(tab: RailTab, agentsCount: Int, tasksCount: Int): Int = when (tab) {
        RailTab.DETAILS -> 1
        RailTab.AGENTS -> agentsCount
        RailTab.TASKS -> tasksCount
    }
}

// ------------------------------------------------- G27 Agents/Tasks rows

/** Shown rows per tab before the "+N more running" line (panel-v51). */
const val MAX_BG_ROWS = 4

/** One running background row (Agents tab carries [model], Tasks does not). */
data class BgRowModel(
    val title: String,
    val model: String?,
    /** "2h 02m" elapsed, or "stops in 27m" on monitors. */
    val timeText: String,
    val timeColor: Int,
)

/** Rows for one tab: at most [MAX_BG_ROWS], plus the overflow text and total. */
data class BgRowsModel(val rows: List<BgRowModel>, val total: Int, val overflow: String?)

/**
 * G27 Agents ([agents] = true) or Tasks (false) rows for the panel, running
 * items only. [sessions] is the panel's pool (the whole project, or one
 * session); when it holds more than one session every title is prefixed
 * "<session title>: " (panel-v51). Times tick locally from the wire
 * elapsed/expiry anchored at the snapshot's publish instant (no clock sync).
 */
fun bgRows(sessions: List<Session>, agents: Boolean, nowMs: Long): BgRowsModel {
    val prefix = sessions.size > 1
    val out = ArrayList<BgRowModel>(sessions.size * 2)
    for (s in sessions) {
        val bg = s.bg ?: continue
        val head = if (prefix) "${SessionPresentation.titleFor(s)}: " else ""
        if (agents) {
            for (a in bg.agents) {
                out.add(
                    BgRowModel(
                        title = head + a.title,
                        model = a.model,
                        timeText = Format.compactDuration(
                            bgElapsedS(a.elapsedS, bg.observedAtMs, nowMs),
                        ),
                        timeColor = Theme.TEXT_X,
                    ),
                )
            }
        } else {
            for (t in bg.tasks) {
                val monitor = t.kind == BgKind.MONITOR
                out.add(
                    BgRowModel(
                        title = head + t.title,
                        model = null,
                        timeText = if (monitor) {
                            "stops in " + Format.compactRemaining(
                                bgRemainingS(t.expiresInS, bg.observedAtMs, nowMs),
                            )
                        } else {
                            Format.compactDuration(bgElapsedS(t.elapsedS, bg.observedAtMs, nowMs))
                        },
                        timeColor = if (monitor) Theme.TEXT2 else Theme.TEXT_X,
                    ),
                )
            }
        }
    }
    val total = out.size
    val shown = out.subList(0, minOf(total, MAX_BG_ROWS)).toList()
    val more = total - shown.size
    return BgRowsModel(shown, total, if (more > 0) "+$more more running" else null)
}

/**
 * Seconds since an item started: the wire value at publish, grown locally
 * from the anchor. Frozen when the anchor is unknown (never negative).
 */
private fun bgElapsedS(elapsedS: Long, observedAtMs: Long?, nowMs: Long): Long {
    if (observedAtMs == null) return elapsedS.coerceAtLeast(0L)
    return (elapsedS + (nowMs - observedAtMs) / 1000).coerceAtLeast(0L)
}

/** Seconds until a monitor expires; clamps at 0 ("stops in 0m" until dropped). */
private fun bgRemainingS(expiresInS: Long?, observedAtMs: Long?, nowMs: Long): Long {
    val exp = expiresInS ?: return 0L
    if (observedAtMs == null) return exp.coerceAtLeast(0L)
    return (exp - (nowMs - observedAtMs) / 1000).coerceAtLeast(0L)
}

/** G9 status line (v6 subPre/label/subPost): "<pre> · <State> · <ago>". */
data class RailStatus(
    val pre: String,
    val label: String,
    val labelColor: Int,
    val agoText: String,
    /** U2: animated state glyph before the word (Working/Background/Idle). */
    val icon: StateIcon? = null,
)

fun railStatus(m: SessionPresentation.SessionModel): RailStatus = RailStatus(
    pre = SessionPresentation.projectFolder(m.project),
    label = m.label,
    labelColor = stateColor(m.state),
    agoText = m.agoText,
    icon = stateIconFor(m.state),
)

fun railStatusText(r: RailStatus): String =
    if (r.pre.isEmpty()) "${r.label} · ${r.agoText}" else "${r.pre} · ${r.label} · ${r.agoText}"

/**
 * F7: the styled status span write gate — text AND colour. The span is
 * rewritten only when one of them changes: an identical pair writes nothing,
 * but the same text with a NEW colour must still update.
 */
data class StatusSpan(val text: String, val color: Int)

fun statusSpanWriteNeeded(prev: StatusSpan?, next: StatusSpan): Boolean = prev != next

// ------------------------------------------------------------- G8 project panel

/** G8 project-panel stat labels in grid order (row-major, 2 columns). */
val PROJECT_STAT_LABELS = listOf("Sessions", "Last active", "Tokens", "Cost", "Model", "Started")

/**
 * G8 project header status line: "N sessions · <State of top session> ·
 * <ago>". The "N sessions · " part is dropped for a single session; the state
 * label is strong (text colour) for Needs you/Working, weak (text-2) for
 * Done/Idle — same spanned style as [RailStatus].
 */
data class ProjectStatus(
    val count: Int,
    val label: String,
    val labelColor: Int,
    val agoText: String,
    /** U2: animated state glyph before the word (Working/Background/Idle). */
    val icon: StateIcon? = null,
)

fun projectStatusPre(p: ProjectStatus): String =
    if (p.count > 1) "${p.count} sessions · " else ""

fun projectStatusText(p: ProjectStatus): String =
    "${projectStatusPre(p)}${p.label} · ${p.agoText}"

/**
 * G8 right-panel model for the selected project: name + status, the activity line ("<top title>: <activity>", bare for a
 * single session) and the 2x3 stat grid (Session-count chips, Last active,
 * Tokens/Cost sums over the project's sessions, top Model, earliest Started).
 */
data class ProjectPanel(
    val name: String,
    val status: ProjectStatus,
    val activity: String,
    /** "Show on PC" opens/focuses the top session. */
    val topSessionId: String,
    val stats: List<RailStat>,
    /** G27 running rows over the whole project (title-prefixed when > 1 session). */
    val agents: BgRowsModel = BgRowsModel(emptyList(), 0, null),
    val tasks: BgRowsModel = BgRowsModel(emptyList(), 0, null),
)

/**
 * Project panel for [sessions] (any order; the most urgent session is the
 * top). Null when the project has no sessions.
 */
fun projectPanel(
    name: String,
    sessions: List<Session>,
    nowMs: Long,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
): ProjectPanel? {
    if (sessions.isEmpty()) return null
    val sorted = SessionPresentation.sorted(sessions, nowMs)
    val top = sorted.first()
    val m = SessionPresentation.sessionModel(top, nowMs, zone)
    return ProjectPanel(
        name = name,
        status = ProjectStatus(
            sorted.size,
            m.label,
            stateColor(m.state),
            m.agoText,
            icon = stateIconFor(m.state),
        ),
        activity = if (sorted.size == 1) m.activity else "${m.title}: ${m.activity}",
        topSessionId = top.opaqueId,
        stats = listOf(
            RailStat(PROJECT_STAT_LABELS[0], "", sessionChips(sorted, nowMs)),
            RailStat(PROJECT_STAT_LABELS[1], m.agoText),
            RailStat(PROJECT_STAT_LABELS[2], tokensSumText(sorted)),
            RailStat(PROJECT_STAT_LABELS[3], costSumText(sorted)),
            RailStat(PROJECT_STAT_LABELS[4], m.modelText),
            RailStat(PROJECT_STAT_LABELS[5], startedMinText(sorted, zone)),
        ),
        agents = bgRows(sorted, agents = true, nowMs = nowMs),
        tasks = bgRows(sorted, agents = false, nowMs = nowMs),
    )
}

/** Sum of the project's session tokens; "—" only when no session prices one. */
fun tokensSumText(sessions: List<Session>): String {
    val known = sessions.mapNotNull { it.tokens }
    return if (known.isEmpty()) "—" else Format.tokens(known.sum())
}

/** Sum of the project's session costs; "—" only when no session prices one. */
fun costSumText(sessions: List<Session>): String {
    val known = sessions.mapNotNull { it.costUsd }
    return if (known.isEmpty()) "—" else Format.cost(known.sum())
}

/** Earliest start among the project's sessions; "—" when none is known. */
fun startedMinText(sessions: List<Session>, zone: java.time.ZoneId): String {
    val starts = sessions.mapNotNull { Format.parseRfc3339(it.startedAt) }
    return if (starts.isEmpty()) "—" else Format.hhmm(starts.min(), zone)
}

// ------------------------------------------------------ new-session dialog

const val NEW_DIALOG_TITLE = "Start a new session?"
const val NEW_DIALOG_CONFIRM = "Start"

/** Sub-line: "<project> on <host>: opens Claude Code there and says hi." */
fun newDialogSub(project: String, hostName: String?): String =
    "$project on ${HomePresentation.hostLabel(hostName)}: opens Claude Code there and says hi."

/**
 * "Start a new session?" state machine: armed by a tap that found the session's
 * Claude process gone, cancelled like [EndDialog] (outside tap, back, Cancel,
 * or the rail binding another session). [onConfirm] closes it and returns the
 * target to start a session for.
 */
class NewSessionDialog {

    private var key: String? = null

    /** The open tap on [sessionKey] found no process: the dialog opens for it. */
    fun onTap(sessionKey: String) {
        key = sessionKey
    }

    /** Outside tap / system back / Cancel. */
    fun onCancel() {
        key = null
    }

    /** The rail now shows other sessions: the dialog survives only while its target is still listed. */
    fun onBind(sessionKey: String?) {
        if (sessionKey != key) onCancel()
    }

    fun isOpen(): Boolean = key != null

    fun target(): String? = key

    /** "Start" tapped: close and hand back the session to start. */
    fun onConfirm(): String? {
        val k = key
        key = null
        return k
    }
}

// ------------------------------------------------------------- G8 end dialog

/** Title: "End this session on DESK-PC?" with the real host name when known. */
fun endDialogTitle(hostName: String?): String =
    "End this session on ${HomePresentation.hostLabel(hostName)}?"

/** Sub-line: "<session title> · <project>". */
fun endDialogSub(title: String, project: String): String = "$title · $project"

const val END_DIALOG_BODY =
    "Claude Code stops for this session and it leaves the list. Unsaved work in the session is lost."
const val END_DIALOG_CONFIRM = "End session"
const val END_DIALOG_CANCEL = "Cancel"

/**
 * G8 modal end dialog state machine: armed by an End tap (holding the target
 * session), cancelled by a tap outside the dialog, by system back, by the
 * Cancel button, or when the rail binds another session. [onConfirm] ("End
 * session") closes the dialog and returns the target for the end dispatch;
 * a failed dispatch keeps all UI state (the caller toasts the reason).
 */
class EndDialog {

    private var key: String? = null

    /** End tapped on [sessionKey]: the modal dialog opens for it. */
    fun onEndTap(sessionKey: String) {
        key = sessionKey
    }

    /** Outside tap / system back / Cancel. */
    fun onCancel() {
        key = null
    }

    /** The rail now shows [sessionKey]; the dialog survives only the same session. */
    fun onBind(sessionKey: String?) {
        if (sessionKey != key) onCancel()
    }

    fun isOpen(): Boolean = key != null

    fun target(): String? = key

    /** "End session" tapped: close and hand back the session to dispatch. */
    fun onConfirm(): String? {
        val k = key
        key = null
        return k
    }
}

/** Where the selection lands after [endedId] drops off (G8 end-success). */
data class EndOutcome(val selectedId: String?, val projectEmptied: Boolean)

/**
 * End-success selection move (G8): the tile is removed at once and the
 * selection moves to the next session of the SAME project in sort order (the
 * previous one when the ended session was last). Ending the last session of
 * its project empties the project: [EndOutcome.selectedId] is null and the
 * caller returns to the projects home.
 */
fun endOutcome(sessions: List<Session>, endedId: String, nowMs: Long): EndOutcome {
    val sorted = SessionPresentation.sorted(sessions, nowMs)
    val ended = sorted.firstOrNull { it.opaqueId == endedId }
    val project = ended?.let { SessionPresentation.projectKey(it) }
    val pool = if (project != null) {
        sorted.filter { SessionPresentation.projectKey(it) == project }
    } else {
        sorted
    }
    val rest = pool.filter { it.opaqueId != endedId }
    if (rest.isEmpty()) return EndOutcome(null, projectEmptied = project != null)
    val index = pool.indexOfFirst { it.opaqueId == endedId }
    val at = (if (index >= 0) index else 0).coerceAtMost(rest.size - 1)
    return EndOutcome(rest[at].opaqueId, projectEmptied = false)
}

/**
 * Minimal monitor outline (screen + stand) drawn on a canvas, with an
 * optional filled play mark (the v3 "Show on PC" glyph). Also the toast icon.
 */
class MonitorIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var strokeColor: Int = Theme.TEXT2
        set(value) {
            field = value
            invalidate()
        }

    var playMark: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Theme.dp(1, this@MonitorIconView).toFloat()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tri = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val inset = paint.strokeWidth / 2f
        val stand = h * 0.24f
        val screenBottom = h - stand
        paint.color = strokeColor
        fill.color = strokeColor
        canvas.drawRoundRect(
            inset, inset, w - inset, screenBottom,
            w * 0.14f, w * 0.14f, paint,
        )
        canvas.drawLine(w / 2f, screenBottom, w / 2f, h - inset, paint)
        canvas.drawLine(w * 0.28f, h - inset, w * 0.72f, h - inset, paint)
        if (playMark) {
            val sw = w - 2 * inset
            val sh = screenBottom - inset
            tri.reset()
            tri.moveTo(inset + sw * 0.389f, inset + sh * 0.29f)
            tri.lineTo(inset + sw * 0.611f, inset + sh * 0.5f)
            tri.lineTo(inset + sw * 0.389f, inset + sh * 0.71f)
            tri.close()
            canvas.drawPath(tri, fill)
        }
    }
}

/** Power / X / check / list glyphs for the action buttons (24-box paths, scaled). */
class GlyphView @JvmOverloads constructor(
    context: Context,
    val glyph: Glyph,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class Glyph { POWER, CLOSE, CHECK, LIST }

    var strokeColor: Int = Theme.TEXT
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arc = RectF()
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        val k = s / 24f
        paint.color = strokeColor
        fill.color = strokeColor
        when (glyph) {
            Glyph.POWER -> {
                paint.strokeWidth = 2.2f * k
                canvas.drawLine(12f * k, 3f * k, 12f * k, 11f * k, paint)
                arc.set(4f * k, 4.5f * k, 20f * k, 20.5f * k)
                canvas.drawArc(arc, -47.5f, 275f, false, paint)
            }
            Glyph.CLOSE -> {
                paint.strokeWidth = 2.2f * k
                canvas.drawLine(6f * k, 6f * k, 18f * k, 18f * k, paint)
                canvas.drawLine(18f * k, 6f * k, 6f * k, 18f * k, paint)
            }
            Glyph.CHECK -> {
                paint.strokeWidth = 2.4f * k
                path.reset()
                path.moveTo(5f * k, 12.5f * k)
                path.lineTo(9.5f * k, 17f * k)
                path.lineTo(19f * k, 7.5f * k)
                canvas.drawPath(path, paint)
            }
            Glyph.LIST -> {
                // G8 Sessions button: 3 lines + 3 dots (v4 prototype list icon).
                paint.strokeWidth = 2.2f * k
                for (y in floatArrayOf(6f, 12f, 18f)) {
                    canvas.drawLine(9f * k, y * k, 20f * k, y * k, paint)
                    canvas.drawCircle(4.5f * k, y * k, 1.4f * k, fill)
                }
            }
        }
    }
}

/**
 * Right panel (214 dp) for the G8 interaction model: the selected PROJECT at
 * the projects home ("N sessions · <State> · <ago>", activity,
 * 2x3 project stat grid, Show on PC + Sessions) or the selected SESSION inside
 * a project (same header/stats as the C7 rail, Show on PC + End). The end
 * flow is the G8 modal dialog (see [EndDialogView]); this view has no inline
 * confirm row. Everything fits 1920x1080 with no scrolling and no clipping
 * (C5.1): the stat block absorbs slack via weight. Selection semantics stay
 * with the caller; button taps are reported through [setOnOpenClick] /
 * [setOnSessionsClick] / [setOnEndClick].
 */
/** Bind-cache sentinel: "never bound yet", distinct from a bound null. */
private val UNBOUND = Any()

/** G27 tab strip: the tab cell plus its three styled parts (F7: diffed fields). */
private class TabViews(
    val tab: RailTab,
    val cell: LinearLayout,
    val label: TextView,
    val pill: TextView,
    val underline: View,
) {
    // UNBOUND, not null: the first bind must always write, even a null pill.
    var boundLabel: Any? = UNBOUND
    var boundColor: Any? = UNBOUND
    var boundUnderline: Any? = UNBOUND
    var boundPill: Any? = UNBOUND
    var boundDesc: Any? = UNBOUND
    var boundEnabled: Any? = UNBOUND
}

/** G27 running row: the row plus the fields a rebind updates (F7: diffed). */
private class BgRowViews(
    val root: LinearLayout,
    val title: TextView,
    val model: TextView,
    val time: TextView,
) {
    var bound: BgRowModel? = null
}

/**
 * F7: one reused chip slot — icon (or dot) + text fields updated in place;
 * a chip group is never rebuilt.
 */
private class RailChipSlot(
    val root: LinearLayout,
    val icon: StateIconView,
    val dot: View,
    val text: TextView,
) {
    var dotColor: Int? = null
}

/**
 * One-line flow for the Sessions count chips (dot + 10.5 sp text, 8 dp
 * gaps). V12: NEVER wraps — with the 24 dp tab strip the ~90 dp stat cell
 * has no room for stacked chip lines (the second line clipped at the row
 * bottom). On overflow each chip shrinks to an equal width share: its dot
 * stays and the label ellipsizes (maxLines = 1).
 */
private class ChipFlow(context: Context) : ViewGroup(context) {
    private val hGap = Theme.dp(8, this)

    /** F7: reused chip slots (see [RailChipSlot]). */
    val chipSlots = ArrayList<RailChipSlot>()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = MeasureSpec.getSize(widthMeasureSpec)
        val n = childCount
        var total = hGap * maxOf(0, n - 1)
        var lineH = 0
        for (i in 0 until n) {
            val c = getChildAt(i)
            measureChild(c, widthMeasureSpec, heightMeasureSpec)
            total += c.measuredWidth
            lineH = maxOf(lineH, c.measuredHeight)
        }
        if (n > 0 && total > maxW) {
            // Single line: shrink every chip to an equal share so its label
            // ellipsizes instead of wrapping (or spilling past the cell).
            val share = (maxW - hGap * (n - 1)) / n
            total = maxW
            lineH = 0
            for (i in 0 until n) {
                val c = getChildAt(i)
                c.measure(
                    MeasureSpec.makeMeasureSpec(share, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
                lineH = maxOf(lineH, c.measuredHeight)
            }
        }
        setMeasuredDimension(
            resolveSize(total, widthMeasureSpec),
            resolveSize(lineH, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var x = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.layout(x, 0, x + c.measuredWidth, c.measuredHeight)
            x += c.measuredWidth + hGap
        }
    }
}

/**
 * G26 v46 panel surface in ONE static drawable (no per-frame shader, no extra
 * view layer): a [GradientDrawable] ramp fill ([panelRampColors] via
 * setColors, TOP_BOTTOM) with the 1 dp border, plus the 2 dp top accent drawn
 * as a rounded-rect∩top-strip path so it never sticks out of the corners.
 * The 1 dp inner top highlight from the design is deliberately omitted.
 */
private class PanelBackground(
    radiusPx: Int,
    strokePx: Int,
    strokeColor: Int,
    accentHeightPx: Int,
    accentColor: Int,
) : Drawable() {

    private val fill = GradientDrawable().apply {
        cornerRadius = radiusPx.toFloat()
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setColors(panelRampColors())
        setStroke(strokePx, strokeColor)
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentColor
    }
    private val accentPath = Path()
    private val stripPath = Path()
    private val roundRect = RectF()
    private val strip = RectF()
    private val radius = radiusPx.toFloat()
    private val accentH = accentHeightPx.toFloat()

    override fun onBoundsChange(bounds: Rect) {
        fill.bounds = bounds
    }

    override fun draw(canvas: Canvas) {
        fill.draw(canvas)
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        roundRect.set(0f, 0f, w, h)
        strip.set(0f, 0f, w, accentH)
        accentPath.reset()
        accentPath.addRoundRect(roundRect, radius, radius, Path.Direction.CW)
        stripPath.reset()
        stripPath.addRect(strip, Path.Direction.CW)
        if (accentPath.op(stripPath, Path.Op.INTERSECT)) {
            canvas.drawPath(accentPath, accentPaint)
        }
    }

    override fun setAlpha(alpha: Int) {
        accentPaint.alpha = alpha
        fill.alpha = alpha
    }

    override fun setColorFilter(cf: ColorFilter?) {
        accentPaint.colorFilter = cf
        fill.setColorFilter(cf)
    }

    @Deprecated("Deprecated in android.graphics.drawable.Drawable")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

class SessionRailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val eyebrowText = TextView(context)
    private val titleText = TextView(context)
    /** U2 status line row: "pre · " + icon + "<State> · <ago>". */
    private val statusRow = LinearLayout(context)
    private val statusPreText = TextView(context)
    private val statusIcon = StateIconView(context, StateIcon.IDLE)
    private val statusText = TextView(context)
    private val statLabels = ArrayList<TextView>(6)
    private val statValues = ArrayList<TextView>(6)
    private val statChipFlows = ArrayList<ChipFlow>(6)
    private val actionRow = LinearLayout(context)
    private val showButton = LinearLayout(context)
    private val sessionsButton = LinearLayout(context)
    private val endButton = LinearLayout(context)

    // G27 tab strip + tab content (Details | Agents | Tasks). One rail, one
    // strip: the open tab lives in [tabState] across rebinds.
    private val tabStrip = FrameLayout(context)
    private val contentWrap = FrameLayout(context)
    private val detailsWrap = LinearLayout(context).apply { orientation = VERTICAL }
    private val agentsWrap = LinearLayout(context).apply { orientation = VERTICAL }
    private val tasksWrap = LinearLayout(context).apply { orientation = VERTICAL }
    private val tabState = RailTabState()
    private val tabViews = ArrayList<TabViews>(3)
    private val agentSlots = ArrayList<BgRowViews>(MAX_BG_ROWS)
    private val taskSlots = ArrayList<BgRowViews>(MAX_BG_ROWS)
    private val agentsOverflow = TextView(context)
    private val tasksOverflow = TextView(context)
    private var boundAgents = BgRowsModel(emptyList(), 0, null)
    private var boundTasks = BgRowsModel(emptyList(), 0, null)
    /** F7: the tab whose pane visibility is already applied. */
    private var boundOpenTab: RailTab? = null

    private var openClick: (() -> Unit)? = null
    private var sessionsClick: (() -> Unit)? = null
    private var endClick: (() -> Unit)? = null

    /** "Show on PC" tapped (project level: opens/focuses the top session). */
    fun setOnOpenClick(l: (() -> Unit)?) {
        openClick = l
    }

    /** Sessions button (project level): opens the project's session list. */
    fun setOnSessionsClick(l: (() -> Unit)?) {
        sessionsClick = l
    }

    /** End button (session level): the host opens the modal end dialog. */
    fun setOnEndClick(l: (() -> Unit)?) {
        endClick = l
    }

    /** Session level: the selected session (G8: Show on PC + End). */
    fun bindSession(session: Session?, hostName: String?, nowMs: Long, offline: Boolean) {
        val project = session?.let { SessionPresentation.projectFolder(it.project) }.orEmpty()
        if (session == null) {
            eyebrowText.visibility = GONE
            Theme.setText(titleText, "—")
            Theme.setText(statusPreText, "")
            statusIcon.visibility = GONE
            resetStatus()
            statusText.text = "—"
            for (i in statValues.indices) {
                Theme.setText(statValues[i], "—")
                setChips(i, emptyList())
            }
        } else {
            eyebrowText.visibility = VISIBLE
            Theme.setText(eyebrowText, RAIL_EYEBROW_SESSION)
            val m = SessionPresentation.sessionModel(session, nowMs)
            Theme.setText(titleText, m.title)
            val r = railStatus(m)
            bindStatus(statusPre(r.pre), r.label, r.labelColor, r.agoText, r.icon)
            for ((i, cell) in railStats(m).withIndex()) {
                Theme.setText(statLabels[i], RAIL_STAT_LABELS[i])
                Theme.setText(statValues[i], cell.value)
                setChips(i, cell.chips)
            }
        }
        val enabled = session != null && !offline
        showButton.contentDescription = "Show $project on PC"
        endButton.contentDescription = "End $project on PC"
        showButton.isEnabled = enabled
        showButton.alpha = if (enabled) 1f else 0.4f
        endButton.visibility = VISIBLE
        endButton.isEnabled = enabled
        endButton.alpha = if (enabled) 1f else 0.4f
        sessionsButton.visibility = GONE
        // G26: the whole panel dims like the tiles when the link is down.
        alpha = if (offline) OFFLINE_PANEL_ALPHA else 1f
        // G27 tabs/rows for the session's own bg (running items only).
        boundAgents = if (session == null) BgRowsModel(emptyList(), 0, null)
        else bgRows(listOf(session), agents = true, nowMs = nowMs)
        boundTasks = if (session == null) BgRowsModel(emptyList(), 0, null)
        else bgRows(listOf(session), agents = false, nowMs = nowMs)
        tabState.bind("session:${session?.opaqueId.orEmpty()}", boundAgents.total, boundTasks.total)
        refreshTabs()
    }

    /** Project level: the selected project (G8: Show on PC + Sessions, no End). */
    fun bindProject(project: ProjectPanel?, hostName: String?, offline: Boolean) {
        if (project == null) {
            eyebrowText.visibility = GONE
            Theme.setText(titleText, "—")
            Theme.setText(statusPreText, "")
            statusIcon.visibility = GONE
            resetStatus()
            statusText.text = "—"
            for (i in statValues.indices) {
                Theme.setText(statValues[i], "—")
                setChips(i, emptyList())
            }
        } else {
            eyebrowText.visibility = VISIBLE
            Theme.setText(eyebrowText, RAIL_EYEBROW_PROJECT)
            Theme.setText(titleText, project.name)
            val p = project.status
            bindStatus(projectStatusPre(p), p.label, p.labelColor, p.agoText, p.icon)
            for ((i, cell) in project.stats.withIndex()) {
                Theme.setText(statLabels[i], cell.label)
                Theme.setText(statValues[i], cell.value)
                setChips(i, cell.chips)
            }
        }
        val enabled = project != null && !offline
        showButton.contentDescription = "Show ${project?.name.orEmpty()} on PC"
        sessionsButton.contentDescription = "Show the sessions of ${project?.name.orEmpty()}"
        showButton.isEnabled = enabled
        showButton.alpha = if (enabled) 1f else 0.4f
        endButton.visibility = GONE
        sessionsButton.visibility = VISIBLE
        sessionsButton.isEnabled = enabled
        sessionsButton.alpha = if (enabled) 1f else 0.4f
        // G26: the whole panel dims like the tiles when the link is down.
        alpha = if (offline) OFFLINE_PANEL_ALPHA else 1f
        // G27 tabs/rows: every session of the project (title-prefixed when
        // the project has more than one session), already built upstream.
        boundAgents = project?.agents ?: BgRowsModel(emptyList(), 0, null)
        boundTasks = project?.tasks ?: BgRowsModel(emptyList(), 0, null)
        tabState.bind("project:${project?.name.orEmpty()}", boundAgents.total, boundTasks.total)
        refreshTabs()
    }

    private fun statusPre(pre: String): String = if (pre.isEmpty()) "" else "$pre · "

    /** F7: the last written status span + its parts (tick re-renders the ago). */
    private var statusSpan: StatusSpan? = null
    private var statusLabel: String? = null
    private var statusColor: Int = 0

    private fun resetStatus() {
        statusSpan = null
        statusLabel = null
    }

    /**
     * U2 status row: [preText] is the ALREADY-suffixed prefix ("pre · " /
     * "N sessions · " — see [statusPre] and [projectStatusPre]), then the
     * optional state glyph and "<State> · <ago>". F7: the styled span is
     * rewritten only when its text or colour actually changes.
     */
    private fun bindStatus(
        preText: String,
        label: String,
        labelColor: Int,
        agoText: String,
        icon: StateIcon?,
    ) {
        Theme.setText(statusPreText, preText)
        if (icon == null) {
            statusIcon.visibility = GONE
        } else {
            statusIcon.visibility = VISIBLE
            statusIcon.icon = icon
        }
        applyStatusText(label, labelColor, agoText)
    }

    /** F7: the status span write gate — text AND colour, never a blind rewrite. */
    private fun applyStatusText(label: String, labelColor: Int, agoText: String) {
        val span = StatusSpan("$label · $agoText", labelColor)
        if (!statusSpanWriteNeeded(statusSpan, span)) return
        statusSpan = span
        statusLabel = label
        statusColor = labelColor
        statusText.text = spannedStatus(label, labelColor, agoText)
    }

    /**
     * F2: the tick's time-label pass — the status "ago", one stat value and
     * the OPEN tab's running-row times. Nothing structural is rebound and a
     * hidden tab's rows are never written.
     */
    fun refreshTimes(
        statusAgo: String,
        statText: String,
        statIndex: Int,
        agents: BgRowsModel,
        tasks: BgRowsModel,
    ) {
        statusLabel?.let { applyStatusText(it, statusColor, statusAgo) }
        if (statIndex in statValues.indices) Theme.setText(statValues[statIndex], statText)
        boundAgents = agents
        boundTasks = tasks
        when (tabState.open) {
            RailTab.AGENTS -> bindRows(agentSlots, agentsOverflow, boundAgents)
            RailTab.TASKS -> bindRows(taskSlots, tasksOverflow, boundTasks)
            RailTab.DETAILS -> Unit
        }
    }

    // ponytail: StyleSpan(Typeface) is API 28+; the state word renders bold 700
    // instead of the v6 weight 600 on this minSdk 26 build.
    private fun spannedStatus(label: String, labelColor: Int, agoText: String): CharSequence {
        val full = "$label · $agoText"
        val end = label.length
        val span = SpannableString(full)
        span.setSpan(StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(ForegroundColorSpan(labelColor), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return span
    }

    /**
     * G12 Sessions row: count chips replace the value text (v6). F7: the chip
     * group is never rebuilt — kept slots update their individual fields and
     * slots are only added/dropped at the tail (the signature keeps unchanged
     * groups to zero writes). U2: icon chips render state glyph + count (no
     * word, so nothing ever ellipsizes away); word chips keep the dot + text.
     */
    private fun setChips(index: Int, chips: List<RailChip>) {
        val flow = statChipFlows[index]
        val sig = chips.joinToString("|") { "${it.text}/${it.color}/${it.weight}/${it.icon}/${it.desc}" }
        if (flow.tag == sig) return
        flow.tag = sig
        val show = chips.isNotEmpty()
        if (statValues[index].visibility != (if (show) GONE else VISIBLE)) {
            statValues[index].visibility = if (show) GONE else VISIBLE
        }
        if (flow.visibility != (if (show) VISIBLE else GONE)) {
            flow.visibility = if (show) VISIBLE else GONE
        }
        syncChipSlots(flow, chips)
    }

    /** F7: reuse the flow's chip slots; update fields instead of replacing the group. */
    private fun syncChipSlots(flow: ChipFlow, chips: List<RailChip>) {
        val slots = flow.chipSlots
        while (slots.size > chips.size) {
            flow.removeView(slots.removeAt(slots.size - 1).root)
        }
        while (slots.size < chips.size) {
            val slot = railChipSlot()
            slots.add(slot)
            flow.addView(slot.root, ViewGroup.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        for ((i, c) in chips.withIndex()) updateChipSlot(slots[i], c)
    }

    /** One stat chip slot: 11 dp glyph / 6 dp dot / 10.5 dp text (4 dp gap). */
    private fun railChipSlot(): RailChipSlot {
        val icon = StateIconView(context, StateIcon.IDLE, sizeDp = 11)
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            }
        }
        val text = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        val root = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(icon, LayoutParams(dp(11), dp(11)))
            addView(dot, LayoutParams(dp(6), dp(6)))
            addView(
                text,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(4)
                },
            )
        }
        return RailChipSlot(root, icon, dot, text)
    }

    /** F7: per-field slot update — no view is recreated. */
    private fun updateChipSlot(slot: RailChipSlot, c: RailChip) {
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

    init {
        orientation = VERTICAL
        clipToPadding = false
        // G26 v46 surface: ramp fill + warm border + 2 dp top accent, one
        // static drawable (tiles keep their 6 dp radius).
        background = PanelBackground(
            radiusPx = dp(RAIL_PANEL_RADIUS_DP),
            strokePx = dp(1),
            strokeColor = Theme.PANEL_BORDER,
            accentHeightPx = dp(RAIL_ACCENT_HEIGHT_DP),
            accentColor = Theme.ORANGE,
        )
        // G26: 12 top (the eyebrow clears the accent bar), 12 sides, 8 bottom.
        setPadding(dp(12), dp(RAIL_PANEL_TOP_PADDING_DP), dp(12), dp(8))

        // G26 eyebrow (v46): 9 sp bold uppercase, 0.12 em tracking, orange.
        eyebrowText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, RAIL_EYEBROW_SP)
        eyebrowText.setTextColor(Theme.ORANGE)
        eyebrowText.typeface = Type.w400()
        eyebrowText.letterSpacing = 0.12f
        eyebrowText.maxLines = 1
        eyebrowText.includeFontPadding = false

        // G26: no Clawd in the panel header (RAIL_HEADER) - 17 sp bold title.
        titleText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, RAIL_HEADER.titleSp)
        titleText.setTextColor(Theme.TEXT)
        titleText.maxLines = RAIL_HEADER.titleMaxLines
        titleText.ellipsize = TextUtils.TruncateAt.END
        titleText.setLineSpacing(0f, RAIL_HEADER.titleLineHeight)
        titleText.includeFontPadding = false
        titleText.typeface = Type.w500()
        titleText.letterSpacing = Type.LS_NAME

        statusPreText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, RAIL_HEADER.statusSp)
        statusPreText.setTextColor(Theme.TEXT2)
        statusPreText.maxLines = 1
        statusPreText.ellipsize = TextUtils.TruncateAt.END
        statusPreText.includeFontPadding = false
        statusPreText.fontFeatureSettings = "tnum"

        statusText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, RAIL_HEADER.statusSp)
        statusText.setTextColor(Theme.TEXT2)
        statusText.maxLines = 1
        statusText.ellipsize = TextUtils.TruncateAt.END
        statusText.includeFontPadding = false
        statusText.fontFeatureSettings = "tnum"

        // U2: the animated state glyph sits between "pre · " and the state
        // word (Waiting/Done lines hide it and read exactly as before).
        statusRow.orientation = HORIZONTAL
        statusRow.gravity = Gravity.CENTER_VERTICAL
        statusRow.addView(statusPreText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        statusRow.addView(statusIcon, LayoutParams(dp(11), dp(11)).apply {
            marginStart = dp(3)
            marginEnd = dp(3)
        })
        statusRow.addView(statusText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        val texts = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(eyebrowText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(titleText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
            addView(statusRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            })
        }
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(texts, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // G27 tab strip (panel-v51): 24 dp under the title block, 14 dp
        // between tabs, 1 dp #33261F bottom rule with the selected tab's
        // 2 dp #D97757 underline flush on it.
        buildTabStrip()
        addView(tabStrip, LayoutParams(LayoutParams.MATCH_PARENT, dp(24)).apply {
            topMargin = dp(6)
        })

        // Stats: 2x3 grid. The block takes the slack
        // (weight) so the action row stays pinned and nothing clips at
        // 1920x1080 (C5.1).
        val stats = LinearLayout(context).apply {
            orientation = VERTICAL
            for (row in 0 until 3) {
                val rowView = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    for (col in 0 until 2) {
                        addView(
                            statCell(
                                RAIL_STAT_LABELS[row * 2 + col],
                                // Row 0's band reaches up to the tab underline (the grid's topMargin).
                                topBandDp = if (row == 0) RAIL_STATS_TOP_MARGIN_DP else 0,
                            ),
                            LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                                if (col > 0) marginStart = dp(10)
                            },
                        )
                    }
                }
                addView(rowView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        // G27 content area: Details (stats — the activity line is gone, the
        // grid takes the slack) / Agents rows / Tasks rows, one visible at a
        // time. The action row below stays put in all three tabs (panel-v51).
        detailsWrap.addView(stats, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(RAIL_STATS_TOP_MARGIN_DP)
        })
        buildBgRows(agentsWrap, agentSlots, agentsOverflow)
        buildBgRows(tasksWrap, taskSlots, tasksOverflow)
        contentWrap.addView(detailsWrap, FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
        ))
        contentWrap.addView(agentsWrap, FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(RAIL_TABS_CONTENT_TOP_GAP_DP) })
        contentWrap.addView(tasksWrap, FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(RAIL_TABS_CONTENT_TOP_GAP_DP) })
        addView(contentWrap, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- action row: Show on PC (flex 1) + Sessions (52) / End (52)
        val showIcon = MonitorIconView(context).apply {
            strokeColor = Theme.BG
            playMark = true
        }
        showButton.orientation = HORIZONTAL
        showButton.gravity = Gravity.CENTER
        showButton.background = GradientDrawable().apply {
            cornerRadius = dp(5).toFloat()
            setColor(Theme.TEXT)
        }
        showButton.addView(showIcon, LayoutParams(dp(20), dp(20)))
        showButton.setOnClickListener { openClick?.invoke() }

        // G8 project level: Sessions opens the project's session list.
        sessionsButton.orientation = HORIZONTAL
        sessionsButton.gravity = Gravity.CENTER
        sessionsButton.background = GradientDrawable().apply {
            cornerRadius = dp(5).toFloat()
            setColor(Theme.BTN_SURFACE)
            setStroke(dp(1), Theme.BORDER_SOFT)
        }
        sessionsButton.addView(
            GlyphView(context, GlyphView.Glyph.LIST).apply { strokeColor = Theme.TEXT },
            LayoutParams(dp(19), dp(19)),
        )
        sessionsButton.setOnClickListener { sessionsClick?.invoke() }

        endButton.orientation = HORIZONTAL
        endButton.gravity = Gravity.CENTER
        endButton.background = GradientDrawable().apply {
            cornerRadius = dp(5).toFloat()
            setColor(Theme.END_BG)
            setStroke(dp(1), Theme.END_BORDER)
        }
        endButton.addView(
            GlyphView(context, GlyphView.Glyph.POWER).apply { strokeColor = Theme.RED },
            LayoutParams(dp(18), dp(18)),
        )
        // G8: End opens the modal dialog (the host wires [setOnEndClick]).
        endButton.setOnClickListener { endClick?.invoke() }

        actionRow.orientation = HORIZONTAL
        actionRow.addView(showButton, LayoutParams(0, dp(36), 1f))
        actionRow.addView(sessionsButton, LayoutParams(dp(52), dp(36)).apply { marginStart = dp(8) })
        actionRow.addView(endButton, LayoutParams(dp(52), dp(36)).apply { marginStart = dp(8) })
        addView(actionRow, LayoutParams(LayoutParams.MATCH_PARENT, dp(36)).apply { topMargin = dp(6) })
        sessionsButton.visibility = GONE
    }

    // ------------------------------------------------------- G27 tab views

    /** Tab tap: a zero-count tab never switches; the strip just re-renders. */
    private fun onTabTap(tab: RailTab) {
        tabState.tap(tab, boundAgents.total, boundTasks.total)
        refreshTabs()
    }

    /**
     * Strip + row content for the open tab (every bind and every tap). F7:
     * tab colours/descriptions are diffed (identical tabs write nothing) and
     * only the OPEN tab's rows are rebound — counts and selection for every
     * tab are retained in [tabState]/[boundAgents]/[boundTasks] either way.
     */
    private fun refreshTabs() {
        val m = railTabs(tabState.open, boundAgents.total, boundTasks.total)
        for (tv in tabViews) {
            val t = m.tab(tv.tab)
            if (tv.boundLabel != t.label) {
                tv.boundLabel = t.label
                Theme.setText(tv.label, t.label)
            }
            val color = when {
                t.selected -> Theme.TEXT
                t.enabled -> Theme.TEXT2
                else -> Theme.TAB_DISABLED
            }
            if (tv.boundColor != color) {
                tv.boundColor = color
                tv.label.setTextColor(color)
            }
            if (tv.boundUnderline != t.selected) {
                tv.boundUnderline = t.selected
                tv.underline.visibility = if (t.selected) VISIBLE else INVISIBLE
            }
            val pill = t.pillText
            if (tv.boundPill != pill) {
                tv.boundPill = pill
                if (pill == null) {
                    tv.pill.visibility = GONE
                } else {
                    tv.pill.visibility = VISIBLE
                    Theme.setText(tv.pill, pill)
                }
            }
            if (tv.boundDesc != t.contentDescription) {
                tv.boundDesc = t.contentDescription
                tv.cell.contentDescription = t.contentDescription
            }
            if (tv.boundEnabled != t.enabled) {
                tv.boundEnabled = t.enabled
                tv.cell.isEnabled = t.enabled
            }
        }
        val open = tabState.open
        if (boundOpenTab != open) {
            boundOpenTab = open
            detailsWrap.visibility = if (open == RailTab.DETAILS) VISIBLE else GONE
            agentsWrap.visibility = if (open == RailTab.AGENTS) VISIBLE else GONE
            tasksWrap.visibility = if (open == RailTab.TASKS) VISIBLE else GONE
        }
        // F7: row contents only for the open tab (hidden rows rebind on open).
        when (open) {
            RailTab.AGENTS -> bindRows(agentSlots, agentsOverflow, boundAgents)
            RailTab.TASKS -> bindRows(taskSlots, tasksOverflow, boundTasks)
            RailTab.DETAILS -> Unit
        }
    }

    /** F7: an identical row model writes nothing (per-slot diff). */
    private fun bindRows(slots: List<BgRowViews>, overflow: TextView, m: BgRowsModel) {
        for (i in slots.indices) {
            val v = slots[i]
            val row = m.rows.getOrNull(i)
            if (row == null) {
                if (v.root.visibility != GONE) v.root.visibility = GONE
                v.bound = null
                continue
            }
            if (v.root.visibility != VISIBLE) v.root.visibility = VISIBLE
            if (v.bound == row) continue
            v.bound = row
            Theme.setText(v.title, row.title)
            if (row.model.isNullOrBlank()) {
                if (v.model.visibility != GONE) v.model.visibility = GONE
            } else {
                if (v.model.visibility != VISIBLE) v.model.visibility = VISIBLE
                Theme.setText(v.model, row.model.orEmpty())
            }
            Theme.setText(v.time, row.timeText)
            if (v.time.currentTextColor != row.timeColor) v.time.setTextColor(row.timeColor)
        }
        if (m.overflow == null) {
            if (overflow.visibility != GONE) overflow.visibility = GONE
        } else {
            if (overflow.visibility != VISIBLE) overflow.visibility = VISIBLE
            Theme.setText(overflow, m.overflow)
        }
    }

    /** Details | Agents | Tasks: labels + count pills + underlines. */
    private fun buildTabStrip() {
        tabStrip.addView(
            View(context).apply { setBackgroundColor(Theme.PANEL_TOP_RULE) },
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(1), Gravity.BOTTOM),
        )
        val row = LinearLayout(context).apply { orientation = HORIZONTAL }
        for (tab in RailTab.entries) {
            val label = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                maxLines = 1
                includeFontPadding = false
                typeface = Type.w500()
            }
            val pill = TextView(context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                setTextColor(Theme.BG)
                gravity = Gravity.CENTER
                includeFontPadding = false
                typeface = Type.w500()
                fontFeatureSettings = "tnum"
                minWidth = dp(15)
                setPadding(dp(4), 0, dp(4), 0)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Theme.ORANGE)
                }
            }
            val underline = View(context).apply {
                setBackgroundColor(Theme.ORANGE)
                visibility = INVISIBLE
            }
            val inner = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT, dp(15)).apply {
                    marginStart = dp(5)
                })
            }
            // Content-sized cell (vertical LinearLayout): a MATCH_PARENT-width
            // child in a WRAP_CONTENT FrameLayout measured at the full strip
            // width and pushed Agents/Tasks out. In a vertical LinearLayout the
            // MATCH_PARENT underline contributes only its margins to the wrap
            // width (matchWidthLocally), so the cell wraps to inner and the
            // underline stretches to exactly that width (forceUniformWidth).
            val cell = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(inner, LayoutParams(LayoutParams.WRAP_CONTENT, dp(22)))
                addView(underline, LayoutParams(LayoutParams.MATCH_PARENT, dp(2)))
                setOnClickListener { onTabTap(tab) }
            }
            tabViews.add(TabViews(tab, cell, label, pill, underline))
            row.addView(cell, LayoutParams(LayoutParams.WRAP_CONTENT, dp(24)).apply {
                if (tab != RailTab.DETAILS) marginStart = dp(14)
            })
        }
        tabStrip.addView(row, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(24)))
    }

    /** 4 fixed row slots + the "+N more running" line (no per-tick churn). */
    private fun buildBgRows(container: LinearLayout, slots: ArrayList<BgRowViews>, overflow: TextView) {
        for (i in 0 until MAX_BG_ROWS) {
            val v = bgRowViews()
            slots.add(v)
            container.addView(v.root, LayoutParams(LayoutParams.MATCH_PARENT, dp(26)).apply {
                bottomMargin = dp(4)
            })
        }
        overflow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
        overflow.setTextColor(Theme.TEXT2)
        overflow.maxLines = 1
        overflow.includeFontPadding = false
        overflow.typeface = Type.w400()
        overflow.fontFeatureSettings = "tnum"
        overflow.setPadding(dp(2), 0, 0, 0)
        container.addView(overflow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** One row (panel-v51): dot + title + optional model + right time. */
    private fun bgRowViews(): BgRowViews {
        val dotBox = FrameLayout(context).apply {
            // The glow ring overflows the 6 dp dot box (box-shadow in the design).
            clipChildren = false
            clipToPadding = false
            addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(android.graphics.Color.argb(38, 126, 226, 168)) // rgba(126,226,168,.15)
                    }
                },
                FrameLayout.LayoutParams(dp(12), dp(12), Gravity.CENTER),
            )
            addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Theme.BG_DOT)
                    }
                },
                FrameLayout.LayoutParams(dp(6), dp(6), Gravity.CENTER),
            )
        }
        val title = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTextColor(Theme.TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val model = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setTextColor(Theme.BG_MODEL)
            maxLines = 1
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        val time = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            maxLines = 1
            includeFontPadding = false
            fontFeatureSettings = "tnum"
        }
        val root = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(5).toFloat()
                setColor(Theme.BG_ROW)
                setStroke(dp(1), Theme.BG_ROW_BORDER)
            }
            setPadding(dp(8), 0, dp(8), 0)
            addView(dotBox, LayoutParams(dp(6), dp(6)))
            addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(7)
            })
            addView(model, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(7)
            })
            addView(time, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(7)
            })
        }
        return BgRowViews(root, title, model, time)
    }

    /**
     * One stat cell: label over value, bottom divider #221C19 (G26). G26
     * clip-fix at 480 dpi (2-line title + 3-line activity is the ceiling):
     * the 5 0 4 padding is dropped so the natural label/value boxes fit the
     * weight-shrunk rows — digits and labels stay whole; only value descender
     * tails (the "ago" g) may kiss the divider in the worst case.
     * ponytail: zero padding is the ceiling; restore 5 0 4 if the header
     * ever gets shorter (drop the eyebrow or a status line).
     *
     * The label+value(+chips) block is centered between the rules that bound
     * the row. [topBandDp] is extra band above the cell box (row 0 reaches
     * up to the tab underline — the grid's topMargin): centering in that
     * taller band equals CENTER_VERTICAL with a matching bottom padding.
     */
    private fun statCell(labelText: String, topBandDp: Int = 0): LinearLayout {
        val label = TextView(context).apply {
            text = labelText
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
            setTextColor(Theme.TEXT3)
            letterSpacing = 0.06f
            maxLines = 1
            includeFontPadding = false
            typeface = Type.w400()
            fontFeatureSettings = "tnum"
        }
        statLabels.add(label)
        val value = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Theme.TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            typeface = Type.w400()
            fontFeatureSettings = "tnum"
        }
        statValues.add(value)
        val chips = ChipFlow(context)
        statChipFlows.add(chips)
        val inner = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            if (topBandDp > 0) setPadding(0, 0, 0, dp(topBandDp))
            addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(value, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(1)
            })
            addView(chips, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(1)
            })
        }
        return LinearLayout(context).apply {
            orientation = VERTICAL
            // No hardware layer here on purpose: the Turn/Last-active values
            // tick every second and a changing text re-records + re-uploads its
            // layer FBO (the measured "Slow bitmap uploads" spikes). Un-layered
            // ticking text is one glyph-run redraw.
            addView(inner, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            addView(
                View(context).apply { setBackgroundColor(Theme.PANEL_ROW_DIVIDER) },
                LayoutParams(LayoutParams.MATCH_PARENT, dp(1)),
            )
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(dp(RAIL_WIDTH_DP), MeasureSpec.EXACTLY),
            heightMeasureSpec,
        )
    }

    private fun dp(v: Int): Int = Theme.dp(v, this)

    private companion object {
        const val RAIL_WIDTH_DP = 214
    }
}

/**
 * G8 modal end dialog (full-screen overlay): dims the whole screen (#050608
 * at 72%) and centres a 340 dp card — red power icon in a 40 dp circle, the
 * title "End this session on <host>?", the "<title> · <project>" sub-line,
 * the body sentence, and Cancel / End session buttons (38 dp, radius 10).
 * A tap on the dim layer (outside the card) or system back cancels via
 * [onCancel] — no end call; "End session" fires [onConfirm]. The host mirrors
 * every transition into the pure [EndDialog] state machine.
 */
class EndDialogView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val titleText = TextView(context)
    private val subText = TextView(context)
    private val bodyText = TextView(context)
    private val confirmText = TextView(context)
    private val iconCircle = FrameLayout(context)
    private val iconGlyph = GlyphView(context, GlyphView.Glyph.POWER)

    /** Cancel tap / tap outside the card (system back is handled by the host). */
    var onCancel: (() -> Unit)? = null

    /** "End session" tap. */
    var onConfirm: (() -> Unit)? = null

    init {
        setBackgroundColor(DIALOG_DIM_COLOR) // #050608 at 72% alpha
        setOnClickListener { onCancel?.invoke() }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true // taps on the card never cancel
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Theme.DIALOG_BG)
                setStroke(dp(1), Theme.BORDER_SOFT)
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        iconCircle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Theme.RED_BG)
        }
        iconCircle.addView(iconGlyph, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        titleText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        titleText.setTextColor(Theme.TEXT)
        // Fix round 3: wrap to 2 lines — a real host name like
        // "MY-PC" must not ellipsize the title.
        titleText.maxLines = 2
        titleText.ellipsize = TextUtils.TruncateAt.END
        titleText.typeface = Type.w500()
        titleText.letterSpacing = Type.LS_NAME
        subText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
        subText.setTextColor(Theme.TEXT2)
        subText.maxLines = 1
        subText.ellipsize = TextUtils.TruncateAt.END
        subText.fontFeatureSettings = "tnum"
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(iconCircle, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleText, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                    ))
                    addView(subText, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(3) })
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                },
            )
        }
        card.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))

        bodyText.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTextColor(Theme.TEXT_X)
            setLineSpacing(0f, 1.35f)
        }
        card.addView(bodyText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(12) })

        val cancel = TextView(context).apply {
            text = END_DIALOG_CANCEL
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Theme.TEXT)
            gravity = Gravity.CENTER
            typeface = Type.w500()
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Theme.BTN_SURFACE)
                setStroke(dp(1), Theme.BORDER_SOFT)
            }
            setOnClickListener { onCancel?.invoke() }
        }
        val confirm = confirmText.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Theme.BG)
            gravity = Gravity.CENTER
            typeface = Type.w500()
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Theme.RED)
            }
            setOnClickListener { onConfirm?.invoke() }
        }
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancel, LinearLayout.LayoutParams(0, dp(38), 1f))
            addView(confirm, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(8) })
        }
        card.addView(buttons, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(38),
        ).apply { topMargin = dp(12) })

        addView(card, FrameLayout.LayoutParams(dp(340), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        visibility = GONE
    }

    /**
     * Open for one session: title "End this session on <host>?", "<title> · <project>".
     * [body] null hides the body sentence; [danger] false uses the neutral accent
     * (the "Start a new session" variant) instead of the red End styling.
     */
    fun show(
        title: String,
        sub: String,
        body: String? = END_DIALOG_BODY,
        confirm: String = END_DIALOG_CONFIRM,
        danger: Boolean = true,
    ) {
        val accent = if (danger) Theme.RED else Theme.ACCENT
        Theme.setText(titleText, title)
        Theme.setText(subText, sub)
        bodyText.visibility = if (body == null) GONE else VISIBLE
        if (body != null) Theme.setText(bodyText, body)
        Theme.setText(confirmText, confirm)
        (confirmText.background as GradientDrawable).setColor(accent)
        (iconCircle.background as GradientDrawable)
            .setColor(if (danger) Theme.RED_BG else Theme.BTN_SURFACE)
        iconGlyph.strokeColor = accent
        visibility = VISIBLE
    }

    fun hide() {
        visibility = GONE
    }

    private fun dp(v: Int): Int = Theme.dp(v, this)

    private companion object {
        /** #050608 at 72% alpha. */
        val DIALOG_DIM_COLOR = android.graphics.Color.argb(184, 5, 6, 8)
    }
}
