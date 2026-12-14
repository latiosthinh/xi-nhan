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

/*
 * Pure presentation logic for the C7 session rail (JVM-testable, no Android
 * imports): stat-cell order, header status line, the end-confirm row state
 * machine, and the post-end selection move. The views live in
 * SessionRailView.kt, RailGlyphViews.kt and EndDialogView.kt.
 */

/** One stat cell of the C7 2x3 grid: 9 sp uppercase label over a 12 sp value. */
data class RailStat(val label: String, val value: String, val chips: List<RailChip> = emptyList())

/** C7 stat-cell labels in grid order (row-major, 2 columns). */
val RAIL_STAT_LABELS: List<String> get() = I18n.t.railStatLabels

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
val RAIL_EYEBROW_PROJECT: String get() = I18n.t.eyebrowProject
val RAIL_EYEBROW_SESSION: String get() = I18n.t.eyebrowSession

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
        chips.add(RailChip("$needsYou", CHIP_NEEDS_YOU, 500, StateIcon.NEEDS_YOU, I18n.t.summaryNeedsYou(needsYou)))
    }
    if (working > 0) chips.add(RailChip("$working", CHIP_WORKING, 400, StateIcon.WORKING, I18n.t.summaryWorking(working)))
    if (background > 0) {
        chips.add(RailChip("$background", CHIP_BACKGROUND, 400, StateIcon.BACKGROUND, I18n.t.summaryBackground(background)))
    }
    if (done > 0) chips.add(RailChip(I18n.t.summaryDone(done), CHIP_DONE, 400))
    if (idle > 0) chips.add(RailChip("$idle", CHIP_IDLE, 400, StateIcon.IDLE, I18n.t.summaryIdle(idle)))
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
            contentDescription = if (enabled) aria else I18n.t.disabled(aria),
        )
    }
    return RailTabsModel(
        listOf(
            one(RailTab.DETAILS, I18n.t.tabDetails, 0, I18n.t.tabDetails),
            one(RailTab.AGENTS, I18n.t.tabAgents, agentsCount, I18n.t.agentsRunning(agentsCount)),
            one(RailTab.TASKS, I18n.t.tabTasks, tasksCount, I18n.t.tasksRunning(tasksCount)),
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
                            I18n.t.stopsIn(
                                Format.compactRemaining(bgRemainingS(t.expiresInS, bg.observedAtMs, nowMs)),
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
    return BgRowsModel(shown, total, if (more > 0) I18n.t.moreRunning(more) else null)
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
val PROJECT_STAT_LABELS: List<String> get() = I18n.t.projectStatLabels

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
    if (p.count > 1) I18n.t.sessionsPrefix(p.count) else ""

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

val NEW_DIALOG_TITLE: String get() = I18n.t.newDialogTitle
val NEW_DIALOG_CONFIRM: String get() = I18n.t.newDialogConfirm

/** Sub-line: "<project> on <host>: opens Claude Code there and says hi." */
fun newDialogSub(project: String, hostName: String?): String =
    I18n.t.newDialogSub(project, HomePresentation.hostLabel(hostName))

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
    I18n.t.endDialogTitle(HomePresentation.hostLabel(hostName))

/** Sub-line: "<session title> · <project>". */
fun endDialogSub(title: String, project: String): String = "$title · $project"

val END_DIALOG_BODY: String get() = I18n.t.endDialogBody
val END_DIALOG_CONFIRM: String get() = I18n.t.endDialogConfirm
val END_DIALOG_CANCEL: String get() = I18n.t.endDialogCancel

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

