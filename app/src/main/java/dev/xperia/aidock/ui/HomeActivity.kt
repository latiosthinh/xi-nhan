package dev.xperia.aidock.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.xperia.aidock.R
import dev.xperia.aidock.data.ApiClient
import dev.xperia.aidock.data.BgKind
import dev.xperia.aidock.data.ConnState
import dev.xperia.aidock.data.DebugThreads
import dev.xperia.aidock.data.HostInfo
import dev.xperia.aidock.data.NotificationItem
import dev.xperia.aidock.data.Provider
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.data.Settings
import dev.xperia.aidock.data.Snapshot
import dev.xperia.aidock.data.Transport
import dev.xperia.aidock.kiosk.CameraTorch
import dev.xperia.aidock.kiosk.ChargingKeepAlive
import dev.xperia.aidock.kiosk.DockSensors
import dev.xperia.aidock.kiosk.FlashBlinker
import dev.xperia.aidock.kiosk.HandlerScheduler
import dev.xperia.aidock.kiosk.HiddenExit
import dev.xperia.aidock.kiosk.LockTaskController
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Pure presentation helpers for the v2 home screen (JVM-testable, no Android
 * imports): strip summary composition, host-name fallback, the agent-time
 * anchor (cache-age preservation), tile capacity from the measured main area,
 * and selection resolution.
 */
object HomePresentation {

    /**
     * Agent-time anchor. `observedAtMs` is the agent clock at observation;
     * `ageAtAnchorMs` preserves how old the observation already was at anchor
     * time (cache loads — never rebased to 0); `anchorElapsedMs` is
     * `SystemClock.elapsedRealtime()` at anchor time.
     */
    data class AgentTime(
        val observedAtMs: Long,
        val ageAtAnchorMs: Long,
        val anchorElapsedMs: Long,
    )

    /**
     * Agent clock now: the anchor's observation instant, aged by the preserved
     * cache age plus the monotonic elapsed time since anchoring. Phone wall
     * clock never enters, so clock skew cannot corrupt ages.
     */
    fun agentNowMs(a: AgentTime, elapsedNowMs: Long): Long =
        a.observedAtMs + a.ageAtAnchorMs + (elapsedNowMs - a.anchorElapsedMs)

    /**
     * Age of a cache-loaded snapshot at load time. Retains the ORIGINAL
     * observation age (do not rebase cache loads to now); unknown write time
     * (<= 0 marker) or a backward clock jump falls back to 0.
     */
    fun cacheAgeMs(nowMs: Long, writtenAtMs: Long): Long =
        if (writtenAtMs <= 0L) 0L else (nowMs - writtenAtMs).coerceAtLeast(0L)

    fun hostLabel(hostName: String?): String =
        hostName?.trim()?.takeIf { it.isNotEmpty() } ?: "DESK-PC"

    /**
     * Link dot (U1): green = live, amber = intermediate (connecting /
     * reconnecting, i.e. not live but trying), red = offline/disconnected.
     */
    fun linkDotColor(state: ConnState): Int = when (state) {
        ConnState.LIVE_USB, ConnState.LIVE_LAN -> Theme.GREEN
        ConnState.CONNECTING, ConnState.RECONNECTING -> Theme.AMBER
        ConnState.OFFLINE, ConnState.AUTH_ERROR -> Theme.RED
    }

    /**
     * Top-bar link icon: the glyph drawable, its tint and the TalkBack
     * description (the top bar shows no words for connection state).
     */
    data class LinkIcon(val res: Int, val tint: Int, val description: String)

    /**
     * Link icon for the top bar. Live shows the transport glyph (USB or
     * Wi-Fi) in TEXT2. Connecting and reconnecting show the sync glyph in
     * amber; offline (and auth error) shows the broken-link glyph in red,
     * the same colours as the link dot. [dataFromHhmm] is the "HH:mm" time
     * the last good data is from, or empty when unknown; the description adds
     * ", data from HH:mm" for reconnecting and offline.
     */
    fun linkIconFor(
        connState: ConnState,
        transport: Transport,
        live: Boolean,
        dataFromHhmm: String = "",
    ): LinkIcon {
        val since = if (dataFromHhmm.isEmpty()) "" else ", data from $dataFromHhmm"
        return when {
            live && transport == Transport.USB ->
                LinkIcon(R.drawable.ic_transport_usb, Theme.TEXT2, "Connected over USB")
            live ->
                LinkIcon(R.drawable.ic_transport_wifi, Theme.TEXT2, "Connected over Wi-Fi")
            connState == ConnState.CONNECTING ->
                LinkIcon(R.drawable.ic_link_connecting, Theme.AMBER, "Connecting")
            connState == ConnState.RECONNECTING ->
                LinkIcon(R.drawable.ic_link_connecting, Theme.AMBER, "Reconnecting$since")
            else ->
                LinkIcon(R.drawable.ic_link_offline, Theme.RED, "Offline$since")
        }
    }

    /**
     * Header summary segments (U2): icon + COUNT for working/background/idle
     * (`done` folds into the idle count) and the needs-you glyph + word group
     * "N needs you" when > 0. Zero-count groups drop out; when EVERYTHING is
     * zero the three icon groups show at 0 (`✻ 0 · >_ 0 · ☾ 0`). Counts use
     * the decayed states (C5.2), so a stale WORKING session never claims
     * "working".
     */
    data class SummaryGroup(val icon: StateIcon?, val text: String, val desc: String)

    fun stripSummary(sessions: List<Session>, nowMs: Long): List<SummaryGroup> {
        var needsYou = 0
        var working = 0
        var background = 0
        var idle = 0
        var done = 0
        for (s in sessions) {
            when (SessionPresentation.effectiveState(s, nowMs)) {
                SessionState.WAITING -> needsYou++
                SessionState.WORKING -> working++
                SessionState.BACKGROUND -> background++
                SessionState.IDLE -> idle++
                SessionState.DONE -> done++
            }
        }
        val groups = ArrayList<SummaryGroup>(4)
        if (needsYou > 0) {
            groups.add(SummaryGroup(StateIcon.NEEDS_YOU, "$needsYou needs you", "$needsYou needs you"))
        }
        if (working > 0) groups.add(SummaryGroup(StateIcon.WORKING, "$working", "$working working"))
        if (background > 0) groups.add(SummaryGroup(StateIcon.BACKGROUND, "$background", "$background background"))
        val idleTotal = idle + done
        if (idleTotal > 0) groups.add(SummaryGroup(StateIcon.IDLE, "$idleTotal", "$idleTotal idle"))
        if (groups.isEmpty()) return listOf(
            SummaryGroup(StateIcon.WORKING, "0", "0 working"),
            SummaryGroup(StateIcon.BACKGROUND, "0", "0 background"),
            SummaryGroup(StateIcon.IDLE, "0", "0 idle"),
        )
        return groups
    }

    /**
     * Default rail selection = first tile in sort order; the user's explicit
     * pick survives updates (and grid cutoff) while that session exists.
     */
    fun resolveSelection(explicitId: String?, sessions: List<Session>, nowMs: Long): Session? {
        if (explicitId != null) {
            val picked = sessions.firstOrNull { it.opaqueId == explicitId }
            if (picked != null) return picked
        }
        return SessionPresentation.sorted(sessions, nowMs).firstOrNull()
    }

    /**
     * G8 home-level selection: the explicit pick while its project tile still
     * exists, else the first project. "‹ Projects" keeps the project selected.
     */
    fun resolveProjectSelection(explicit: String?, names: List<String>): String? =
        explicit?.takeIf { it in names } ?: names.firstOrNull()

    /**
     * G19 "Show on PC" from the action row: the project's top session - the
     * exact target the panel's Show on PC opens (first of the project's group
     * in sort order).
     */
    fun topSessionOf(sessions: List<Session>, projectName: String, nowMs: Long): Session? =
        SessionPresentation.sorted(sessions, nowMs)
            .firstOrNull { SessionPresentation.projectKey(it) == projectName }

    /** The Claude provider when present, else the first provider. */
    fun primaryProvider(providers: List<Provider>): Provider? =
        providers.firstOrNull { it.id == "claude" } ?: providers.firstOrNull()

    /** Burn-in shift for one tick: content x/y within +/-[rangeDp] (capped at 2 dp); corner target never moves. */
    data class BurnInShift(val xDp: Int, val yDp: Int, val cornerDp: Int)

    fun burnInShift(tick: Int, rangeDp: Int = BURN_IN_MAX_DP): BurnInShift {
        val r = rangeDp.coerceIn(0, BURN_IN_MAX_DP)
        fun wander(t: Int): Int =
            if (r == 0) 0 else Math.floorMod(t * 73 + 19, 2 * r + 1) - r
        return BurnInShift(wander(tick), wander(tick + 31), 0)
    }

    /**
     * F6: summary-segment reconcile. Stable icon shape -> count text and icon
     * desc writes only (the icons/labels are never recreated); anything else
     * rebuilds the segments.
     */
    data class SummaryPlan(val rebuild: Boolean, val textWrites: Set<Int>, val descWrites: Set<Int>)

    fun summaryPlan(prev: List<SummaryGroup>?, next: List<SummaryGroup>): SummaryPlan {
        if (prev == null || prev.size != next.size || prev.map { it.icon } != next.map { it.icon }) {
            return SummaryPlan(true, emptySet(), emptySet())
        }
        return SummaryPlan(
            rebuild = false,
            textWrites = next.indices.filterTo(HashSet()) { prev[it].text != next[it].text },
            descWrites = next.indices.filterTo(HashSet()) { prev[it].desc != next[it].desc },
        )
    }

    const val BURN_IN_MAX_DP = 2
}

/**
 * F6: render coalescer — at most ONE data render is ever pending; a burst of
 * snapshots/connection callbacks schedules a single runnable. A gesture
 * render ([flush]) runs at once and drops the pending one.
 */
class RenderCoalescer {
    private var pending = false

    /** True when the caller must post the render runnable. */
    fun request(): Boolean {
        if (pending) return false
        pending = true
        return true
    }

    /** The pending render ran. */
    fun fired() {
        pending = false
    }

    /** Gesture render: drop the pending one. True when its post must be cancelled. */
    fun flush(): Boolean {
        val was = pending
        pending = false
        return was
    }
}

/**
 * F11: bounded "prepared or in flight" retry state for the deferred
 * home-frame/data waits. [post] arms one cycle (the caller posts the runnable
 * once); every not-ready wait asks [retry], which allows at most [maxWaits]
 * delayed re-posts and then gives up cleanly — clearing [posted] so a later
 * trigger may [post] again. A completed cycle simply leaves [posted] set
 * (prepared — never re-posted).
 */
class BoundedRetry(private val maxWaits: Int) {
    private var waits = 0

    /** Prepared or in flight — callers skip posting while true. */
    var posted = false
        private set

    /** Arm a cycle; true when the caller must post the runnable. */
    fun post(): Boolean {
        if (posted) return false
        posted = true
        waits = 0
        return true
    }

    /** One not-ready wait; true → delayed re-post, false → gave up (re-armable). */
    fun retry(): Boolean {
        if (!posted) return false
        if (waits >= maxWaits) {
            posted = false
            return false
        }
        waits++
        return true
    }
}

/**
 * F2: the [minGapMs] coalesce gate. DATA binds (the snapshot storm) may be
 * coalesced away inside the gap; NAVIGATION binds (tile tap, pager nav,
 * swipe, back, drill-in) NEVER are — they consume the latest state at once
 * and re-arm the gap.
 */
class BindGate(private val minGapMs: Long) {
    private var lastBindMs = 0L

    /** Data-driven bind: false inside the gap. */
    fun allowData(nowMs: Long): Boolean {
        if (nowMs - lastBindMs < minGapMs) return false
        lastBindMs = nowMs
        return true
    }

    /** Interaction-driven bind: always passes and re-arms the gap. */
    fun allowNav(nowMs: Long): Boolean {
        lastBindMs = nowMs
        return true
    }
}

/**
 * F11: window/lifecycle visibility gate. A hidden screen never takes view
 * writes (render requests just mark [dirty] — an expiry mid-hide writes
 * nothing) and every hidden -> visible transition fires exactly ONE catch-up
 * render. The very first activation has no missed work to catch up.
 */
class VisibilityGate {
    private var visible = false
    private var dirty = false
    private var hasBeenVisible = false

    /** Raw visibility — a "hidden" answer here never marks dirty. */
    val isVisible: Boolean
        get() = visible

    /** True when view writes are allowed; hidden requests only mark dirty. */
    fun allowRender(): Boolean {
        if (!visible) {
            dirty = true
            return false
        }
        return true
    }

    /**
     * Visibility edge. True exactly once per hidden -> visible transition
     * (the single catch-up render); a repeated "visible" call is a no-op.
     */
    fun setVisible(v: Boolean): Boolean {
        if (v == visible) return false
        visible = v
        if (!v) return false
        val catchUp = dirty || hasBeenVisible
        dirty = false
        hasBeenVisible = true
        return catchUp
    }
}

/**
 * Wall clock for the header clock and its tick. Defaults to the system clock;
 * tests replace it to step across a minute boundary.
 */
internal var homeWallNowMs: () -> Long = System::currentTimeMillis

// R12: the header/grid gap rides on the header row's bottom margin (a GONE
// header takes no margin space), so the grid top lines up with the pane — and
// the rail — top on projects home and the session list keeps its 6 dp gap.
const val HEADER_ROW_HEIGHT_DP = 22
const val HEADER_GRID_GAP_DP = 6

/** R12: grid top inset inside `gridPane`, dp — 0 with the header row gone. */
fun gridTopInsetDp(headerVisible: Boolean): Int =
    if (headerVisible) HEADER_ROW_HEIGHT_DP + HEADER_GRID_GAP_DP else 0

/**
 * v2 home screen (ui-spec-v2, 640x360 landscape): top link strip, main area
 * (session grid + rail, or the limits table behind the bottom-bar toggle),
 * and the limits bar. Time-based labels (ages, turn duration, reset
 * countdowns) derive from the [HomePresentation.AgentTime] anchor so phone
 * clock skew never corrupts them; a 1 s tick keeps the clock and labels
 * moving without rebinding the limits tables.
 */
class HomeActivity : Activity(), ApiClient.Listener {

    private lateinit var settings: Settings
    private lateinit var api: ApiClient
    private lateinit var contentFrame: FrameLayout
    private lateinit var root: LinearLayout
    private lateinit var linkDot: View
    private lateinit var linkDotFill: GradientDrawable
    private lateinit var hostText: TextView
    /** Multi-PC strip label ("2 PCs" / "1 of 2 PCs online"); GONE on one PC. */
    private lateinit var pcsText: TextView
    private lateinit var linkIcon: ImageView
    private lateinit var keepScreenToggle: KeepScreenOnToggle
    private lateinit var summaryStrip: LinearLayout
    private lateinit var clockText: TextView
    private lateinit var mainRow: LinearLayout
    private lateinit var sessionsPane: LinearLayout
    private lateinit var gridPane: LinearLayout
    private lateinit var headerRow: LinearLayout
    private lateinit var backPill: LinearLayout
    private lateinit var backPillText: TextView
    private lateinit var headerName: TextView
    private lateinit var headerSummary: TextView
    private lateinit var headerHost: TextView
    private lateinit var headerPcs: TextView
    private lateinit var grid: SessionGridView
    private lateinit var rail: SessionRailView
    private lateinit var emptyView: LinearLayout
    private lateinit var emptyTitle: TextView
    private lateinit var emptyHint: TextView
    private lateinit var limitsView: LimitsView
    private lateinit var limitsBar: LimitsBarView
    private lateinit var banner: Banner
    private lateinit var toast: ToastView
    private lateinit var openOnPc: OpenOnPc
    private lateinit var endOnPc: EndOnPc
    private lateinit var endDialogView: EndDialogView
    private lateinit var newOnPc: NewOnPc
    private lateinit var newSessionDialogView: EndDialogView
    private lateinit var burnIn: Theme.BurnInGuard
    private lateinit var hiddenExit: HiddenExit
    private lateinit var keepAlive: ChargingKeepAlive
    private lateinit var torch: CameraTorch
    private lateinit var flash: FlashBlinker
    private lateinit var sensors: DockSensors

    /** Hidden exit (C10): corner hold pops the grid level before any exit. */
    private var exitArmed = false
    private val exitFire = Runnable {
        exitArmed = false
        // F2: back is navigation — never coalesced away.
        if (gridState.back()) renderNow()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val clockFmt: DateTimeFormatter =
        DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

    private var time: HomePresentation.AgentTime? = null
    private var showLimits = false
    private var lastBurnInTick = Int.MIN_VALUE

    /** U1: the link glyph currently on [linkIcon] (skip re-inflate). */
    private var boundLinkIconRes = 0

    /** U2: the bound summary groups + retained segments (F6: keyed rebinds). */
    private var summaryGroups: List<HomePresentation.SummaryGroup> = emptyList()
    private val summarySegs = ArrayList<SummarySeg>(4)

    /** F6: one retained summary segment (icon + count). */
    private class SummarySeg(val icon: StateIconView?, val count: TextView)

    /** C10/C8 grid level (projects home = root) + page + G8 selection. */
    private val gridState = SessionPresentation.GridState()

    /** Last bound sessions (tile taps need them for project drill-in). */
    private var boundSessions: List<Session> = emptyList()
    private var boundCount = 0

    /** G8 panel targets: "Show on PC" opens the project's top session or the selected one. */
    private var boundOpenTarget: Session? = null

    /** G8 End target: the selected session (project level has no End). */
    private var boundEndTarget: Session? = null
    private var boundHostName: String? = null

    /** Strip label for a multi-PC view: "N PCs", or "M of N PCs online" when one is offline. */
    private fun bindPcCount(hosts: List<HostInfo>?) {
        val all = hosts.orEmpty()
        if (all.size < 2) {
            pcsText.visibility = View.GONE
            return
        }
        val online = all.count { it.online }
        Theme.setText(pcsText, if (online == all.size) "${all.size} PCs" else "$online of ${all.size} PCs online")
        pcsText.setTextColor(if (online == all.size) Theme.TEXT2 else Theme.TEXT3)
        pcsText.visibility = View.VISIBLE
    }

    /**
     * Multi-PC header: "on <HOST>" for the open project's PC and a "N PCs"
     * label; an offline PC dims the label to "M of N PCs online". Single PC
     * (no hosts, or one entry): both views stay GONE.
     */
    private fun bindHeaderHosts(projectHost: String?, hosts: List<HostInfo>?) {
        val multi = (hosts?.size ?: 0) > 1
        if (projectHost == null || !multi) {
            headerHost.visibility = View.GONE
            headerPcs.visibility = View.GONE
            return
        }
        val all = hosts.orEmpty()
        val online = all.count { it.online }
        Theme.setText(headerHost, "on $projectHost")
        headerHost.visibility = View.VISIBLE
        val text = if (online == all.size) "${all.size} PCs" else "$online of ${all.size} PCs online"
        Theme.setText(headerPcs, text)
        headerPcs.setTextColor(if (online == all.size) Theme.TEXT2 else Theme.TEXT3)
        headerPcs.tooltipText = "$online of ${all.size} PCs online"
        headerPcs.visibility = View.VISIBLE
    }

    /** G8 modal end dialog (view + pure state machine). */
    private val endDialog = EndDialog()

    /** "Start a new session?" dialog, offered when a Show on PC finds no process. */
    private val newSessionDialog = NewSessionDialog()

    /** Perf (U7): the grid/rail rebind coalescing gap (data binds only). */
    private val bindGate = BindGate(MIN_BIND_GAP_MS)

    /** F11: window visibility gate — hidden screens never take view writes. */
    private val visibilityGate = VisibilityGate()

    /** F2: ordering/grouping computed once per data change or state transition. */
    private val orderingCache = SessionPresentation.OrderingCache()

    /** F2: the structural key of the last bind (tick compares before rebinding). */
    private var boundKey: List<List<Any>>? = null

    /** F2: the last ordering pass (tick label refresh reads the groups from it). */
    private var boundOrdering: SessionPresentation.Ordering? = null

    /** C7: sessions ended from the rail, dropped at once (the wire follows). */
    private val endedIds = HashSet<String>()

    /** Wall time of the last fresh snapshot (= cache write moment). */
    private var lastFreshWallMs = 0L

    /**
     * F12: the persisted write moment loads OFF the main thread; cache-age
     * anchors wait for it (see [onSnapshot]) so the pairing and the anchor
     * semantics are unchanged.
     */
    private var freshWallReady = false

    /** F12: prefs I/O never on the UI thread (single daemon worker). */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aidock-home-io").apply { isDaemon = true }
    }

    /** F12: atlas prewarm runs ONCE, after the first home frame. */
    private val atlasPrewarmPosted = BoundedRetry(MAX_RETRY_WAITS)
    private val prewarmAtlases = object : Runnable {
        override fun run() {
            // F11: never warm into a hidden window; wait for the first frame
            // with bounded delayed re-posts (~10 s), then give up cleanly —
            // a later bind (resume) may re-post it.
            if (!visibilityGate.isVisible || contentFrame.height == 0) {
                if (atlasPrewarmPosted.retry()) handler.postDelayed(this, RETRY_MS)
                return
            }
            // The tiles' setAnimation calls at the first bind already queued
            // the CURRENT screen's sprites (they win the decode pool); this is
            // the rest of the working rotation, after the first home frame.
            for (stem in WORKING_STEMS) {
                ClawdFrameCache.get(this@HomeActivity, stem) { e -> e?.bitmap?.prepareToDraw() }
            }
        }
    }

    /** F6: data renders coalesce — one pending render per burst. */
    private val coalescer = RenderCoalescer()
    private val renderRunnable = Runnable {
        coalescer.fired()
        render(nav = false)
    }

    /** F1: limits slides are prepared AFTER the first home frame + first data. */
    private val limitsPrepPosted = BoundedRetry(MAX_RETRY_WAITS)
    private val prepareLimits = object : Runnable {
        override fun run() {
            // F11: never write a hidden window — wait for the first visible frame.
            if (!visibilityGate.isVisible) {
                if (limitsPrepPosted.retry()) handler.postDelayed(this, RETRY_MS)
                return
            }
            val snap = api.snapshot
            if (snap == null || contentFrame.height == 0) {
                // Wait for the first full home frame and data (bounded delayed
                // re-posts, ~10 s; a give-up clears "in flight" so the next
                // snapshot re-arms the preparation).
                if (limitsPrepPosted.retry()) handler.postDelayed(this, RETRY_MS)
                return
            }
            limitsView.bind(snap.providers.orEmpty(), agentNowMs(), !isLive())
        }
    }

    /** G19: the long-press opened the action row during the current gesture. */
    private var lpGesture = false
    private var touchDownX = 0f
    private var touchDownY = 0f
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    /** U4: the gesture started inside the hidden-exit corner square. */
    private var cornerDown = false
    private var cornerDownMs = 0L

    /**
     * F11: the old blanket 1 Hz tick is gone — the tick wakes at the display
     * boundaries (minute clock, "updated" ages, reset countdowns, session-age
     * thresholds, burn-in shifts, per-second age labels) computed by
     * [nextTickDelayMs], and a wake does label-only work ([refreshTimeLabels])
     * unless the structural key changed (then one full bind). Hidden windows
     * never get here at all — see [onPause].
     */
    private val tickRunnable = object : Runnable {
        override fun run() {
            Theme.setText(clockText, clockFmt.format(Instant.ofEpochMilli(homeWallNowMs())))
            // The night-dim window starts and ends while the dock stays in
            // front; before this, it only applied on resume.
            Theme.applyNightDim(window, settings, roomDark = sensors.roomDark)
            applyBurnInShift()
            val snap = api.snapshot
            if (snap != null) {
                val nowMs = agentNowMs()
                limitsBar.tick(nowMs)
                limitsView.tick(nowMs)
                if (sessionsPane.visibility == View.VISIBLE) {
                    // F2: structural work only on a data/state transition; a
                    // plain tick refreshes the visible time labels alone.
                    if (SessionPresentation.structuralKey(liveSessions(snap), nowMs) != boundKey) {
                        renderNow()
                    } else {
                        refreshTimeLabels(nowMs)
                    }
                }
            }
            handler.postDelayed(this, nextTickDelayMs())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // F12: permanent debug instrumentation (BuildConfig.DEBUG-gated).
        DebugThreads.installStrictMode()
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        LockTaskController.applyImmersive(this)
        // F12: initial persisted state loads OFF the main thread — the first
        // prefs get blocks on the disk read + XML parse. Pairing unchanged
        // (same files/keys); a fresh snapshot arriving first supersedes the
        // loaded value (see onFreshWallLoaded) so the cache-age anchor keeps
        // its semantics.
        io.execute {
            runCatching { settings.warm() }
            val fresh = runCatching { timePrefs.getLong(KEY_FRESH_WALL_MS, 0L) }.getOrDefault(0L)
            handler.post { onFreshWallLoaded(fresh) }
        }

        contentFrame = FrameLayout(this).apply { setBackgroundColor(Theme.BG) }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Perf (U7): no own background — [contentFrame]'s identical Theme.BG
            // shows through (including at the burn-in-shifted edges); saves one
            // full-screen fill per frame.
            // v3 prototype / ui-spec-v2 root: 8 top/bottom, 12 sides.
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }

        // ---- top strip (20 dp, v6): link dot + host + link label, link sub,
        // then session summary + clock. All sizes DIP (TEXT RULE: the phone's
        // font_scale 1.15 must not enlarge the approved design).
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        linkDotFill = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Theme.GREEN)
        }
        linkDot = View(this).apply { background = linkDotFill }
        strip.addView(linkDot, LinearLayout.LayoutParams(dp(7), dp(7)))

        hostText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTextColor(Theme.TEXT)
            typeface = Type.w500()
            letterSpacing = Type.LS_NAME
            maxLines = 1
            fontFeatureSettings = "tnum"
        }
        strip.addView(hostText, itemParams(dp(6)))
        pcsText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTextColor(Theme.TEXT3)
            maxLines = 1
            fontFeatureSettings = "tnum"
            visibility = View.GONE
        }
        strip.addView(pcsText, itemParams(dp(6)))

        // Connection state is icons only (no words): the transport glyph when
        // live, the sync glyph while connecting / reconnecting, the broken-link
        // glyph when offline. See [HomePresentation.linkIconFor]; the words
        // live in the TalkBack description.
        linkIcon = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            imageTintList = ColorStateList.valueOf(Theme.TEXT2)
        }
        strip.addView(
            linkIcon,
            LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginStart = dp(6) },
        )

        // U2: icon + count segments ("✻ 2 · >_ 1 · ☾ 12"), rebuilt only on a
        // group change; the "·" separators are plain 11 dp text.
        summaryStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        strip.addView(
            summaryStrip,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )

        clockText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTextColor(Theme.TEXT)
            typeface = Type.w400()
            maxLines = 1
            gravity = Gravity.END
            fontFeatureSettings = "tnum"
        }
        strip.addView(clockText, itemParams(dp(12)))
        // Perf: the clock's "HH:mm" is constant-width — freeze its measured box
        // after the first REAL layout so the ticking text takes TextView's
        // bounds-identical swap path (fixed width + unchanged height, no
        // requestLayout). Freezing from a post() that ran before layout pinned
        // width 0 and hid the clock for good, so wait for a non-empty layout.
        clockText.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                if (right - left <= 0 || bottom - top <= 0) return
                v.removeOnLayoutChangeListener(this)
                val lp = v.layoutParams
                if (lp != null && lp.width == LinearLayout.LayoutParams.WRAP_CONTENT) {
                    lp.width = right - left
                    lp.height = bottom - top
                    v.layoutParams = lp
                }
            }
        })
        // Keep-screen-on toggle, centred over the whole bar. It is a sibling of
        // the strip (not a strip child), so it takes no space in the row and
        // the counts stay where they are. Hit box is 48 dp wide and the bar's
        // 20 dp tall (a taller box would fall outside the bar and get no
        // touches); the 14 dp glyph is centred in it. Lit = always, dim =
        // charging or never. Added last, so it sits on top of the strip.
        val bar = FrameLayout(this).apply {
            // The label sits past the toggle's 48 dp box; do not clip it.
            clipChildren = false
            clipToPadding = false
        }
        bar.addView(strip, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        keepScreenToggle = KeepScreenOnToggle(this).apply {
            mode = settings.keepScreenOn
            onToggle = { next ->
                settings.keepScreenOn = next
                ChargingKeepAlive.applyState(window)
            }
        }
        bar.addView(
            keepScreenToggle,
            FrameLayout.LayoutParams(dp(48), dp(20), Gravity.CENTER),
        )
        root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(20)))

        // ---- main area: grid + rail / empty state / limits table
        mainRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        grid = SessionGridView(this)
        rail = SessionRailView(this)

        // ---- G14/v6 project-level header row (22 dp): "< Projects" button
        // (radius 4, 1 dp #2A2F37 border, #131519 fill, 13 dp chevron + 11 dp
        // "Projects" in #C9CED4) + project name 13 dp/600 + count summary.
        backPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(4).toFloat()
                setColor(Theme.SURFACE)
                setStroke(dp(1), Theme.SECTION_RULE)
            }
            setPadding(dp(5), 0, dp(9), 0)
            contentDescription = "Back to all projects"
            addView(
                View(context).apply {
                    background = ChevronDrawable(
                        left = true,
                        strokeDp = 2.2f,
                        color = BACK_PILL_TEXT,
                        density = resources.displayMetrics.density,
                    )
                },
                LinearLayout.LayoutParams(dp(13), dp(13)),
            )
            addView(
                TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTextColor(BACK_PILL_TEXT)
                    maxLines = 1
                    text = "Projects"
                }.also { backPillText = it },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(3) },
            )
            setOnClickListener {
                // F2: back is navigation — never coalesced away.
                if (gridState.back()) renderNow()
            }
        }
        headerName = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Theme.TEXT)
            typeface = Type.w500()
            letterSpacing = Type.LS_NAME
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        headerSummary = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTextColor(Theme.TEXT2)
            maxLines = 1
            fontFeatureSettings = "tnum"
        }
        // Multi-PC only (GONE on one PC, so the header is unchanged there).
        headerHost = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTextColor(Theme.TEXT3)
            maxLines = 1
            visibility = View.GONE
        }
        headerPcs = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTextColor(Theme.TEXT2)
            maxLines = 1
            fontFeatureSettings = "tnum"
            visibility = View.GONE
        }
        headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(backPill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(22),
            ))
            addView(headerName, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            })
            addView(headerHost, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) })
            addView(headerPcs, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) })
            addView(headerSummary, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) })
        }

        gridPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // R12: the gap lives on the header's bottom margin, never on the
            // grid's top margin — a GONE header (projects home) then leaves
            // the grid top at the pane/rail top. See gridTopInsetDp.
            addView(headerRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(HEADER_ROW_HEIGHT_DP),
            ).apply { bottomMargin = dp(HEADER_GRID_GAP_DP) })
            addView(grid, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            ))
        }
        sessionsPane = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(gridPane, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            addView(
                rail,
                LinearLayout.LayoutParams(dp(RAIL_WIDTH_DP), LinearLayout.LayoutParams.MATCH_PARENT)
                    .apply { marginStart = dp(8) },
            )
        }

        emptyTitle = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Theme.TEXT)
            typeface = Type.w500()
            letterSpacing = Type.LS_NAME
            maxLines = 1
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        emptyHint = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTextColor(Theme.TEXT2)
            maxLines = 1
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        emptyView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(emptyTitle, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(emptyHint, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) })
        }

        limitsView = LimitsView(this)

        val paneParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        mainRow.addView(sessionsPane, paneParams)
        mainRow.addView(limitsView, paneParams)
        mainRow.addView(emptyView, paneParams)
        root.addView(mainRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
        ).apply { topMargin = dp(8) })

        // ---- bottom limits bar (34 dp via its own measure)
        limitsBar = LimitsBarView(this)
        root.addView(limitsBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) })

        // Perf (U7): hardware-layer the static regions (1 Hz text refresh at
        // most) so the 20 fps clawd redraws issue layer blits instead of the
        // whole tree's draw commands. Measured on the Mali-T720 dock: layers
        // that must re-record at 20 fps (anything containing a clawd) cost
        // more FBO work than they save, so the rail's animating header stays
        // unlayered and only its static children are layered. U2: the strip
        // now holds the animated summary icons — a layer around them would
        // re-record EVERY frame, so it stays unlayered like the clawd case.
        for (v in listOf(headerRow, limitsBar)) {
            v.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }
        // SessionRailView children: [header, tabStrip, contentWrap, actionRow]
        // (header has no clawd since G26; contentWrap holds details/agents/
        // tasks). Layer the rarely-changing ones (1 tabStrip, 3 actionRow) —
        // measured best for tool-rotation bursts; the ticking contentWrap stays
        // un-layered (its values refresh every second and would re-record the
        // layer each tick).
        for (i in listOf(1, 3)) {
            rail.getChildAt(i).setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }

        contentFrame.addView(root)
        setContentView(contentFrame)

        toast = ToastView(this)
        contentFrame.addView(
            toast,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        banner = Banner(this, contentFrame) { n -> openBannerSession(n.sessionId) }
        endDialogView = EndDialogView(this).apply {
            onCancel = {
                endDialog.onCancel()
                hide()
            }
            onConfirm = { onEndConfirmed() }
        }
        contentFrame.addView(
            endDialogView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        newSessionDialogView = EndDialogView(this).apply {
            onCancel = {
                newSessionDialog.onCancel()
                hide()
            }
            onConfirm = { onNewSessionConfirmed() }
        }
        contentFrame.addView(
            newSessionDialogView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        api = ApiClient.get(this, settings)
        openOnPc = OpenOnPc(api, toast)
        newOnPc = NewOnPc(api, toast)
        endOnPc = EndOnPc(this, settings, toast) { s -> onSessionEnded(s) }

        // ---- wiring
        grid.onTileTap = { tile -> onTileTap(tile) }
        grid.onTileLongPress = { tile -> onTileLongPress(tile) }
        grid.onActionsBack = {
            gridState.backFromActions()
            renderNow()
        }
        grid.onActionsPin = { tile ->
            settings.pins.toggle(tile.key) // tile glyph + pinned-first sort rebind below
            gridState.closeActions()
            renderNow()
        }
        grid.onActionsShow = { tile ->
            gridState.closeActions()
            renderNow()
            // G19: the same call the panel's Show on PC uses (top session).
            HomePresentation.topSessionOf(boundSessions, tile.key, agentNowMs())?.let { top ->
                openOnPc.open(top, boundHostName, !isLive()) { showNewSessionDialog(top) }
            }
        }
        grid.onActionsSessions = { tile ->
            showLimits = false
            gridState.openProject(tile.key) // closes the row, opens the level
            renderNow()
        }
        grid.onPagerNav = { next ->
            if (next) gridState.nextPage(boundCount) else gridState.prevPage(boundCount)
            renderNow()
        }
        grid.onSwipe = { next ->
            gridState.swipe(next, boundCount)
            renderNow()
        }
        limitsBar.setOnToggle {
            showLimits = toggleLimits(showLimits)
            // F2: the toggle is interaction-driven — land the destination at
            // once (the home presentation behind the limits page is retained).
            renderNow()
        }
        rail.setOnOpenClick {
            boundOpenTarget?.let { s ->
                openOnPc.open(s, boundHostName, !isLive()) { showNewSessionDialog(s) }
            }
        }
        rail.setOnSessionsClick {
            val name = gridState.selectedProject
            if (name != null) {
                gridState.openProject(name)
                // F2: the project drill-in is navigation — never coalesced away.
                renderNow()
            }
        }
        rail.setOnEndClick { onEndTapped() }

        burnIn = Theme.BurnInGuard()
        burnIn.attach(hostText)
        burnIn.attach(summaryStrip)
        burnIn.attach(clockText)

        api.addListener(this)
        api.start()
        SoundPlayer.preload(this)
        // F12: pre-decode the app-logo bitmaps off-main so the first bind is
        // served from cache (the 128x128 source is never decoded on the UI
        // thread).
        prewarmLogo(this)
        // F12: the working-state clawd atlas prewarm moved AFTER the first
        // home frame (see [prewarmAtlases] — queued from the first bind).
        // The startup loop used to queue all seven atlas decodes ahead of the
        // current screen's sprites; those now load on demand at the first
        // bind and win ClawdFrameCache's decode pool. The prewarm covers the
        // rest of the rotation with the same off-main decode + pre-upload
        // contract (the "Slow bitmap uploads" jank spikes); state stems still
        // load on demand.
        // F11: the tick starts in onResume (visibility-gated), never here.

        // Kiosk: immersive + lock task (owner) / fullscreen (launcher mode),
        // hidden corner exit -> PIN -> Settings, screen-on while charging.
        LockTaskController.enter(this)
        hiddenExit = HiddenExit(this).also { it.attach(contentFrame) }
        keepAlive = ChargingKeepAlive(this).also { it.attach() }

        // Turn-signal flash for "needs you" and the room-light / face-down
        // sensors. The camera lookup is an IPC: warm it off the main thread.
        torch = CameraTorch(this)
        io.execute { torch.warm() }
        flash = FlashBlinker(torch, HandlerScheduler(handler))
        sensors = DockSensors(this) { onSensorsChanged() }
    }

    override fun onResume() {
        super.onResume()
        BannerHost.register(this, banner)
        sensors.start(settings.lightDimEnabled, settings.faceDownSnooze)
        Theme.applyNightDim(window, settings, roomDark = sensors.roomDark)
        // Re-assert immersive + lock task after returning from Settings/Home.
        LockTaskController.applyImmersive(this)
        LockTaskController.enter(this)
        // F11: gate rendering by real visibility — exactly ONE catch-up render
        // on return (the latest snapshot is kept while hidden), then the tick
        // restarts at the next display boundary.
        if (visibilityGate.setVisible(true)) renderNow()
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
        SharedAnimClock.clock.resume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) LockTaskController.applyImmersive(this)
    }

    /** System back: cancel the end dialog first (G8), then pop the grid level. */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (endDialog.isOpen()) {
            endDialog.onCancel()
            endDialogView.hide()
            return
        }
        if (newSessionDialog.isOpen()) {
            newSessionDialog.onCancel()
            newSessionDialogView.hide()
            return
        }
        // F2: back is navigation — never coalesced away.
        if (gridState.back()) renderNow() else super.onBackPressed()
    }

    /**
     * The hidden exit gesture also pops the grid level first (C10); the PIN ->
     * Settings exit (HiddenExit) then only fires at the projects root. Corner
     * touches are consumed at the project level so plain navigation needs no
     * PIN; at the root they fall through to HiddenExit untouched. G19: the
     * long-press release and outside-tap dismissal of the action row are
     * routed here (see [dismissActionsIfOutside]).
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Any touch means you have seen it: stop the turn signal.
                if (flash.isBlinking) flash.stop()
                touchDownX = ev.x
                touchDownY = ev.y
                lpGesture = false
                cornerDown = inExitCorner(ev.x, ev.y)
                cornerDownMs = SystemClock.uptimeMillis()
            }
            MotionEvent.ACTION_UP -> {
                if (lpGesture) {
                    // G19: the finger lifting from the long-press is never a
                    // tap - it must not close the row nor select a tile.
                    lpGesture = false
                    gridState.releaseAfterLongPress()
                } else {
                    dismissActionsIfOutside(ev)
                    // U4: a gesture that STARTED in the hidden-exit corner is
                    // eaten by its owner (HiddenExit's overlay at the root,
                    // the corner block below at a project level) so the 5 s
                    // hold can be tracked - nothing under the finger ever
                    // sees the tap. Forward plain taps to the UI underneath
                    // (the limits bar's "Details ›" label lives in that
                    // corner); the hold itself is untouched.
                    if (cornerDown && cornerTap(ev)) forwardCornerTap(ev)
                }
                cornerDown = false
            }
            MotionEvent.ACTION_CANCEL -> {
                lpGesture = false
                cornerDown = false
            }
        }
        if (gridState.level != SessionPresentation.GridLevel.Projects) {
            val v = window.decorView
            val left = v.width - dp(HIDDEN_EXIT_CORNER_DP)
            val top = v.height - dp(HIDDEN_EXIT_CORNER_DP)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (ev.x >= left && ev.y >= top) {
                    exitArmed = true
                    handler.postDelayed(exitFire, HIDDEN_EXIT_HOLD_MS)
                    return true
                }
                MotionEvent.ACTION_MOVE -> if (exitArmed) {
                    if (ev.x < left || ev.y < top) cancelExitGesture()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (exitArmed) {
                    cancelExitGesture()
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * G19: a tap outside the open action row closes it (another tile, the
     * right panel, the header strip, the limits bar). Swipes are not taps and
     * taps on the row itself never reach here (the row consumes them). The
     * 400 ms release guard lives in [SessionPresentation.GridState.outsideTap].
     */
    private fun dismissActionsIfOutside(ev: MotionEvent) {
        if (gridState.actionsFor == null) return
        if (abs(ev.x - touchDownX) > touchSlop || abs(ev.y - touchDownY) > touchSlop) return
        val row = grid.actionsRect()
        if (row != null && row.contains(ev.rawX, ev.rawY)) return
        if (gridState.outsideTap(agentNowMs())) renderNow()
    }

    private fun cancelExitGesture() {
        handler.removeCallbacks(exitFire)
        exitArmed = false
    }

    /** U4: the hidden-exit corner square (bottom-right, [HIDDEN_EXIT_CORNER_DP]). */
    private fun inExitCorner(x: Float, y: Float): Boolean {
        val v = window.decorView
        return x >= v.width - dp(HIDDEN_EXIT_CORNER_DP) &&
            y >= v.height - dp(HIDDEN_EXIT_CORNER_DP)
    }

    /** U4: a tap = no movement past the slop, released before the 5 s hold fires. */
    private fun cornerTap(ev: MotionEvent): Boolean =
        abs(ev.x - touchDownX) <= touchSlop &&
            abs(ev.y - touchDownY) <= touchSlop &&
            SystemClock.uptimeMillis() - cornerDownMs < HIDDEN_EXIT_HOLD_MS

    /**
     * U4: click the topmost clickable view under the finger. The gesture owner
     * consumed the whole sequence, so this single performClick is the tap's
     * only fire (never a double).
     */
    private fun forwardCornerTap(ev: MotionEvent) {
        tapTargetAt(window.decorView, ev.rawX, ev.rawY)?.performClick()
    }

    private fun tapTargetAt(v: View, x: Float, y: Float): View? {
        if (v.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        if (x < loc[0] || x >= loc[0] + v.width || y < loc[1] || y >= loc[1] + v.height) {
            return null
        }
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                tapTargetAt(v.getChildAt(i), x, y)?.let { return it }
            }
        }
        return if (v.isClickable && v.isEnabled) v else null
    }

    override fun onPause() {
        // F11: a paused home stops the tick — no clock text, no pane binds and
        // no listener-driven renders touch hidden views until the one catch-up.
        visibilityGate.setVisible(false)
        handler.removeCallbacks(tickRunnable)
        SharedAnimClock.clock.pause()
        BannerHost.unregister(this)
        sensors.stop()
        super.onPause()
    }

    override fun onDestroy() {
        flash.stop()
        sensors.stop()
        handler.removeCallbacksAndMessages(null)
        io.shutdown()
        burnIn.detachAll()
        banner.destroy()
        keepAlive.detach()
        hiddenExit.detach()
        api.removeListener(this)
        api.stop()
        super.onDestroy()
    }

    // ------------------------------------------------------- ApiClient.Listener

    override fun onSnapshot(snapshot: Snapshot, fromCache: Boolean) {
        // F12: the cache-age anchor needs the persisted write moment; the
        // initial off-main load may still be in flight — take the next loop
        // pass (it always completes, within milliseconds).
        if (fromCache && !freshWallReady) {
            handler.post { onSnapshot(snapshot, fromCache) }
            return
        }
        // Anchor agent time at fresh receipt; cache loads keep the ORIGINAL
        // observation age instead of rebasing to now.
        val observedMs = Format.parseRfc3339(snapshot.observedAt) ?: System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        time = if (fromCache) {
            HomePresentation.AgentTime(
                observedAtMs = observedMs,
                ageAtAnchorMs = HomePresentation.cacheAgeMs(System.currentTimeMillis(), lastFreshWallMs),
                anchorElapsedMs = elapsed,
            )
        } else {
            // F12: persist only when the write moment actually moved.
            val now = System.currentTimeMillis()
            if (now != lastFreshWallMs) {
                lastFreshWallMs = now
                timePrefs.edit().putLong(KEY_FRESH_WALL_MS, lastFreshWallMs).apply()
            }
            freshWallReady = true
            HomePresentation.AgentTime(observedMs, 0L, elapsed)
        }
        // F6: coalesce — a snapshot burst renders once.
        requestRender()
        // F1: build the limits slides AFTER the first full home frame and
        // first data, so a QuotaBar tap finds them ready (the tap path can
        // still build synchronously if it beats this). "Prepared or in
        // flight" — a bounded give-up re-arms on this very path.
        if (limitsPrepPosted.post()) {
            handler.post(prepareLimits)
        }
    }

    /** F12: the persisted write moment landed (never clobbers a fresh snapshot). */
    private fun onFreshWallLoaded(v: Long) {
        if (freshWallReady) return
        lastFreshWallMs = v
        freshWallReady = true
    }

    override fun onConnection(state: ConnState, transport: Transport) {
        // F6: coalesce — connection flaps never stack full renders.
        requestRender()
    }

    override fun onNotification(notification: NotificationItem) {
        // Routed through BannerHost: sound/wake only with a visible banner.
        // Face down snoozes the sound, the screen wake and the flash.
        val faceDown = sensors.faceDown
        BannerHost.show(
            this,
            notification,
            soundOn = AlertPolicy.sound(settings.soundOn, faceDown),
            wake = AlertPolicy.wake(faceDown),
        )
        // The flash blinks even with the screen off: that is when it helps.
        if (AlertPolicy.flash(notification.kind, settings.flashOnNeedsYou, faceDown, Theme.nightNow(settings))) {
            flash.start()
        }
    }

    /** Room went dark/bright, or the phone was turned over. */
    private fun onSensorsChanged() {
        Theme.applyNightDim(window, settings, roomDark = sensors.roomDark)
        if (sensors.faceDown) flash.stop()
    }

    // ------------------------------------------------------------- rendering

    /**
     * G8 tile tap: SELECT ONLY - a project tile never opens its level (the
     * Sessions button does), a session tile just moves the selection. G19: at
     * the home level a tap also closes the action row; the tap right after a
     * long-press is eaten by the release guard ([GridState.tapProject]).
     * The sleeping group tile opens its list. A tap never reaches the PC: the
     * panel's Show on PC and the row's Show do that.
     */
    private fun onTileTap(tile: SessionPresentation.Tile) {
        val level = gridState.level
        val project = SessionPresentation.sessionLevelProject(level)
        if (tile.key == SessionPresentation.SLEEPING_KEY) {
            if (project != null) gridState.openSleepingSessions(project)
            else gridState.openSleepingProjects()
        } else if (project != null) {
            gridState.selectSession(tile.key)
        } else {
            if (!gridState.tapProject(tile.key)) return
        }
        showLimits = false
        renderNow()
    }

    /** The session's Claude process is gone on the PC: offer to start a new one there. */
    private fun showNewSessionDialog(s: Session) {
        newSessionDialog.onTap(s.opaqueId)
        newSessionDialogView.show(
            NEW_DIALOG_TITLE,
            newDialogSub(SessionPresentation.projectFolder(s.project), boundHostName),
            body = null,
            confirm = NEW_DIALOG_CONFIRM,
            danger = false,
        )
    }

    /** "Start" in the new-session dialog: dispatch the new call (toasts cover the outcome). */
    private fun onNewSessionConfirmed() {
        val key = newSessionDialog.onConfirm()
        newSessionDialogView.hide()
        val s = key?.let { k -> boundSessions.firstOrNull { it.opaqueId == k } }
        if (s != null) newOnPc.start(s, boundHostName, !isLive())
    }

    /**
     * G19: a long-press (500 ms) on a home project tile swaps that tile's
     * content for the action row and selects the project (the lift is never a
     * tap and never closes the row - see [dispatchTouchEvent]).
     */
    private fun onTileLongPress(tile: SessionPresentation.Tile) {
        if (gridState.level != SessionPresentation.GridLevel.Projects) return
        if (tile.key == SessionPresentation.SLEEPING_KEY) return
        gridState.longPressProject(tile.key, agentNowMs())
        lpGesture = true
        showLimits = false
        renderNow()
    }

    /** G8 End tap: open the modal end dialog for the selected session. */
    private fun onEndTapped() {
        val s = boundEndTarget ?: return
        endDialog.onEndTap(s.opaqueId)
        endDialogView.show(
            endDialogTitle(boundHostName),
            endDialogSub(
                SessionPresentation.titleFor(s),
                SessionPresentation.projectFolder(s.project),
            ),
        )
    }

    /**
     * G8 "End session" in the dialog: dispatch the end call (the toast covers
     * "Ending …" and the outcome — a failure keeps all state and toasts the
     * reason; a success flows into [onSessionEnded]).
     */
    private fun onEndConfirmed() {
        val key = endDialog.onConfirm()
        endDialogView.hide()
        val s = key?.let { k -> boundSessions.firstOrNull { it.opaqueId == k } }
        if (s != null) endOnPc.end(s, boundHostName, !isLive())
    }

    /**
     * Banner tap (C10/C8): open that session's project level, jump to the page
     * that holds the session, and select it. The banner task wires its tap to
     * this method (via [Banner]'s session callback).
     */
    private fun openBannerSession(sessionId: String) {
        showLimits = false
        val target = SessionPresentation.bannerTarget(boundSessions, sessionId, agentNowMs())
        if (target == null) {
            gridState.selectSession(sessionId)
        } else {
            gridState.goTo(target)
        }
        // F2: a banner tap is navigation — never coalesced away.
        renderNow()
    }

    private fun isLive(): Boolean =
        api.connState == ConnState.LIVE_USB || api.connState == ConnState.LIVE_LAN

    /**
     * G8 end-success: the tile is removed at once and the selection moves to
     * the next session of the project in sort order. Ending the last session
     * of the open project returns to the projects home.
     */
    private fun onSessionEnded(s: Session) {
        endedIds.add(s.opaqueId)
        val outcome = endOutcome(boundSessions, s.opaqueId, agentNowMs())
        val level = gridState.level
        if (outcome.projectEmptied && level is SessionPresentation.GridLevel.Project &&
            level.name == SessionPresentation.projectKey(s)
        ) {
            gridState.back()
        } else {
            outcome.selectedId?.let { gridState.selectSession(it) }
        }
        // F2: end-success is interaction-driven — never coalesced away.
        renderNow()
    }

    private fun agentNowMs(): Long {
        val t = time ?: return System.currentTimeMillis()
        return HomePresentation.agentNowMs(t, SystemClock.elapsedRealtime())
    }

    /**
     * Gesture-driven render (G19 opens/closes must land at once): bypasses the
     * [MIN_BIND_GAP_MS] coalesce - that gap only tames the snapshot storm -
     * and drops any pending F6 data render (it would be a duplicate).
     */
    private fun renderNow() {
        if (coalescer.flush()) handler.removeCallbacks(renderRunnable)
        render(nav = true)
    }

    /** F6: post at most one data render per burst. */
    private fun requestRender() {
        if (coalescer.request()) handler.post(renderRunnable)
    }

    private fun render(nav: Boolean = false) {
        // F11: a hidden window takes no writes — the request is remembered and
        // exactly one catch-up render lands on return (see [onResume]).
        if (!visibilityGate.allowRender()) return
        val snap = api.snapshot
        val live = isLive()
        val offline = !live
        val nowMs = agentNowMs()

        // strip (U1): dot + "DESK-PC" (500) + link icon (transport glyph when
        // live; sync glyph while connecting / reconnecting; broken-link glyph
        // when offline), then sessionSummary and the clock. No words for the
        // link state: the dot and the icon carry it, and TalkBack gets the
        // full wording from the icon's description.
        Theme.setText(hostText, HomePresentation.hostLabel(snap?.hostName))
        bindPcCount(snap?.hosts)
        val anchor = time
        val linkSpec = HomePresentation.linkIconFor(
            connState = api.connState,
            transport = api.transport,
            live = live,
            dataFromHhmm = if (live || anchor == null) "" else Format.hhmm(anchor.observedAtMs),
        )
        if (boundLinkIconRes != linkSpec.res) {
            boundLinkIconRes = linkSpec.res
            linkIcon.setImageResource(linkSpec.res)
        }
        if (linkIcon.imageTintList?.defaultColor != linkSpec.tint) {
            linkIcon.imageTintList = ColorStateList.valueOf(linkSpec.tint)
        }
        if (linkIcon.contentDescription != linkSpec.description) {
            linkIcon.contentDescription = linkSpec.description
        }
        linkDotFill.setColor(HomePresentation.linkDotColor(api.connState))
        val primary = HomePresentation.primaryProvider(snap?.providers.orEmpty())
        bindSummary(
            if (primary == null) emptyList() else HomePresentation.stripSummary(primary.sessions, nowMs),
        )
        Theme.setText(clockText, clockFmt.format(Instant.ofEpochMilli(homeWallNowMs())))

        // limits bar (stays mounted in both modes)
        limitsBar.bind(snap?.providers.orEmpty(), nowMs)
        limitsBar.setLimitsMode(showLimits)

        // main area
        val empty = ScreenStates.emptyState(
            hasToken = settings.token.isNotBlank(),
            reachable = live,
            hasCache = snap != null,
            hasSessions = ScreenStates.hasSessions(primary?.sessions.orEmpty(), primary?.sessionTotal),
        )
        val showEmpty = !showLimits && empty != ScreenStates.EmptyState.NONE
        limitsView.visibility = if (limitsVisible(showLimits)) View.VISIBLE else View.GONE
        emptyView.visibility = if (showEmpty) View.VISIBLE else View.GONE
        sessionsPane.visibility =
            if (!showLimits && !showEmpty) View.VISIBLE else View.GONE
        if (showEmpty) {
            Theme.setText(emptyTitle, empty.title)
            Theme.setText(emptyHint, empty.hint)
        }
        if (showLimits) {
            // F2: the home presentation is RETAINED while the limits page is
            // open — its views are not rebound (and not torn down on return).
            limitsView.bind(snap?.providers.orEmpty(), nowMs, offline)
        } else if (snap != null && !showEmpty) {
            bindSessions(snap, nowMs, offline, nav)
        }
    }

    /**
     * U2/F6: rebuild the summary segments only when the ICON SHAPE changes —
     * a count change writes just the count text and the icon desc, never
     * recreating icons/labels.
     */
    private fun bindSummary(groups: List<HomePresentation.SummaryGroup>) {
        val plan = HomePresentation.summaryPlan(summaryGroups, groups)
        if (plan.rebuild) {
            summaryStrip.removeAllViews()
            summarySegs.clear()
            for ((i, g) in groups.withIndex()) {
                if (i > 0) {
                    summaryStrip.addView(
                        TextView(this).apply {
                            text = "·"
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                            setTextColor(Theme.TEXT2)
                            maxLines = 1
                            includeFontPadding = false
                            fontFeatureSettings = "tnum"
                        },
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            marginStart = dp(4)
                            marginEnd = dp(4)
                        },
                    )
                }
                val icon = g.icon
                if (icon != null) {
                    val iconView = StateIconView(this, icon, desc = g.desc, sizeDp = 12)
                    summaryStrip.addView(iconView, LinearLayout.LayoutParams(dp(12), dp(12)))
                    val count = summaryCount(g.text, stateIconColor(icon))
                    summaryStrip.addView(
                        count,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { marginStart = dp(3) },
                    )
                    summarySegs.add(SummarySeg(iconView, count))
                } else {
                    val count = summaryCount(g.text, Theme.TEXT2)
                    summaryStrip.addView(
                        count,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                    summarySegs.add(SummarySeg(null, count))
                }
            }
        } else {
            for (i in plan.textWrites) Theme.setText(summarySegs[i].count, groups[i].text)
            for (i in plan.descWrites) summarySegs[i].icon?.desc = groups[i].desc
        }
        summaryGroups = groups
    }

    private fun summaryCount(text: String, color: Int): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        setTextColor(color)
        maxLines = 1
        includeFontPadding = false
        typeface = Type.w500()
        fontFeatureSettings = "tnum"
    }

    /** C7: the wire sessions minus the locally ended ones (both bind paths). */
    private fun liveSessions(snap: Snapshot): List<Session> {
        val wire = HomePresentation.primaryProvider(snap.providers)?.sessions.orEmpty()
        // C7: locally ended ids drop at once; an id the wire brings back (new
        // transcript activity) is live again.
        endedIds.removeAll(wire.mapTo(HashSet()) { it.opaqueId })
        return wire.filter { it.opaqueId !in endedIds }
    }

    private fun bindSessions(snap: Snapshot, nowMs: Long, offline: Boolean, nav: Boolean) {
        // Perf (U7): DATA binds coalesce to at most one per [MIN_BIND_GAP_MS]
        // — a bind costs 20-40 ms of main thread on the dock and the demo's
        // snapshot stream can trigger 2-3 per second. Navigation binds
        // ([nav]) are NEVER suppressed: they consume the latest state at once
        // (F2). The time labels tick on their own path (F2/F11), so this gate
        // can no longer freeze an interaction.
        val now = android.os.SystemClock.elapsedRealtime()
        if (!(if (nav) bindGate.allowNav(now) else bindGate.allowData(now))) return
        val sessions = liveSessions(snap)
        // Multi-PC: pins saved before the hub view were for the hub's own PC.
        SessionPresentation.pinHostOf(sessions, snap.hosts)?.let { settings.pins.migrateToHost(it) }
        boundSessions = sessions
        boundHostName = HomePresentation.hostLabel(snap.hostName)
        // F2: ordering + grouping computed once per data change or effective-
        // state transition — the tick never repeats this work.
        val ordering = orderingCache.update(sessions, nowMs)
        boundOrdering = ordering
        boundKey = SessionPresentation.structuralKey(sessions, nowMs)

        // C10: the project level dies with its last session ("End" case).
        var projName: String? = SessionPresentation.sessionLevelProject(gridState.level)
        if (projName != null && sessions.none { SessionPresentation.projectKey(it) == projName }) {
            gridState.back()
            projName = null
        }
        val pinnedNow = settings.pins.snapshot()
        // A sleeping list whose sessions or projects all woke up pops back.
        when (val lvl = gridState.level) {
            SessionPresentation.GridLevel.SleepingProjects ->
                if (SessionPresentation.sleepingGroups(ordering.groups, pinnedNow, nowMs).isEmpty()) gridState.back()
            is SessionPresentation.GridLevel.SleepingSessions ->
                if (sessions.none { SessionPresentation.projectKey(it) == lvl.name && SessionPresentation.isSleeping(it, nowMs) }) {
                    gridState.back()
                }
            else -> Unit
        }
        if (projName != null) {
            // Session level: the selected session (G8 panel shows that session).
            val pool = sessions.filter { SessionPresentation.projectKey(it) == projName }
            val sel = HomePresentation.resolveSelection(gridState.selectedSessionId, pool, nowMs)
            boundCount = SessionPresentation.levelItems(gridState.level, ordering, pinnedNow, nowMs).count
            gridState.refresh(boundCount)
            val model = SessionPresentation.gridModel(
                sessions = sessions,
                level = gridState.level,
                page = gridState.page,
                selectedId = sel?.opaqueId,
                offline = offline,
                nowMs = nowMs,
                ordering = ordering,
            )
            grid.bind(model)
            headerRow.visibility = View.VISIBLE
            Theme.setText(headerName, model.projectLabel)
            Theme.setText(headerSummary, model.projectSummary)
            bindHeaderHosts(model.projectHost, snap.hosts)
            // The sleeping list's back goes to the project's Sessions level.
            Theme.setText(
                backPillText,
                if (gridState.level is SessionPresentation.GridLevel.SleepingSessions) model.projectLabel else "Projects",
            )
            rail.bindSession(sel, boundHostName, nowMs, offline)
            boundOpenTarget = sel
            boundEndTarget = sel
            openOnPc.bind(sel)
            endOnPc.bind(sel)
        } else {
            // Projects home (G8): the selected project, panel + Show on PC +
            // Sessions (no End).
            val groups = ordering.groups
            val selProject = HomePresentation.resolveProjectSelection(
                gridState.selectedProject,
                groups.map { it.name },
            )
            if (selProject != null) gridState.selectProject(selProject)
            boundCount = SessionPresentation.levelItems(gridState.level, ordering, pinnedNow, nowMs).count
            // G19: a row left on a project that vanished closes here.
            gridState.refresh(boundCount, groups.map { it.name })
            val model = SessionPresentation.gridModel(
                sessions = sessions,
                level = gridState.level,
                page = gridState.page,
                selectedId = selProject,
                offline = offline,
                pinned = settings.pins.snapshot(),
                actionsFor = gridState.actionsFor,
                nowMs = nowMs,
                ordering = ordering,
            )
            grid.bind(model)
            // The sleeping list gets the header row (back to Projects); the home grid has none.
            val sleepingList = gridState.level == SessionPresentation.GridLevel.SleepingProjects
            headerRow.visibility = if (sleepingList) View.VISIBLE else View.GONE
            if (sleepingList) {
                Theme.setText(headerName, model.projectLabel)
                Theme.setText(headerSummary, model.projectSummary)
                bindHeaderHosts(null, snap.hosts)
                Theme.setText(backPillText, "Projects")
            }
            val group = groups.firstOrNull { it.name == selProject }
            rail.bindProject(
                group?.let { projectPanel(it.label, it.sessions, nowMs) },
                boundHostName,
                offline,
            )
            val top = group?.sessions?.firstOrNull()
            boundOpenTarget = top
            boundEndTarget = null
            openOnPc.bind(top)
            endOnPc.bind(null)
        }
        // G8: the modal dialog survives rebinds of its own session only.
        endDialog.onBind(boundEndTarget?.opaqueId)
        if (!endDialog.isOpen()) endDialogView.hide()
        // The new-session dialog survives only while its session is still listed.
        val newTarget = newSessionDialog.target()
        newSessionDialog.onBind(newTarget?.takeIf { t -> boundSessions.any { it.opaqueId == t } })
        if (!newSessionDialog.isOpen()) newSessionDialogView.hide()
        // F12: the tiles' setAnimation calls above queued the current screen's
        // sprites first — the rest of the atlas prewarm waits for the first
        // home frame ([prewarmAtlases]); a bounded give-up re-arms here.
        if (atlasPrewarmPosted.post()) {
            handler.post(prewarmAtlases)
        }
    }

    /**
     * F2/F11: the tick's visible time-label pass — tile ages, the rail status
     * "ago", the Turn / Last active stat and the open tab's running-row times.
     * Ordering, grouping, chips, chrome and hidden views are never touched.
     */
    private fun refreshTimeLabels(nowMs: Long) {
        val agos = HashMap<String, String>(boundSessions.size)
        for (s in boundSessions) agos[s.opaqueId] = SessionPresentation.tileAgo(s, nowMs)
        grid.refreshAgo(agos)
        val projectLevel = SessionPresentation.isSessionLevel(gridState.level)
        val top = (if (projectLevel) boundEndTarget else boundOpenTarget) ?: return
        val m = SessionPresentation.sessionModel(top, nowMs)
        if (projectLevel) {
            rail.refreshTimes(
                statusAgo = m.agoText,
                statText = m.turnText,
                statIndex = TURN_STAT_INDEX,
                agents = bgRows(listOf(top), agents = true, nowMs = nowMs),
                tasks = bgRows(listOf(top), agents = false, nowMs = nowMs),
            )
        } else {
            val pool = boundOrdering?.groups
                ?.firstOrNull { it.name == gridState.selectedProject }
                ?.sessions.orEmpty()
            rail.refreshTimes(
                statusAgo = m.agoText,
                statText = m.agoText,
                statIndex = LAST_ACTIVE_STAT_INDEX,
                agents = bgRows(pool, agents = true, nowMs = nowMs),
                tasks = bgRows(pool, agents = false, nowMs = nowMs),
            )
        }
    }

    /**
     * F11: ms to the next display boundary — minute clock, "updated" ages,
     * reset countdowns + expiry flips, session-age thresholds (60 s work
     * lease / 60 min sleep), age and turn labels, background row times and
     * the burn-in shift. Over-approximated over every label source and capped
     * at [MAX_TICK_MS]; nothing sleeps past a label's own boundary.
     * A boundary already in the past (lease/sleep/reset crossed) is "due now,
     * already handled by this tick" and is dropped — see
     * [SessionPresentation.boundaryDelayMs]. The ONE clamp at the return
     * floors every re-arm at [SessionPresentation.MIN_TICK_MS], so a past
     * boundary can never busy-spin the main thread at 1 ms again.
     */
    private fun nextTickDelayMs(): Long {
        var delay = MAX_TICK_MS
        val wall = homeWallNowMs()
        delay = minOf(delay, 60_000L - wall % 60_000L) // minute clock
        val elapsed = SystemClock.elapsedRealtime()
        delay = minOf(delay, BURN_IN_INTERVAL_MS - elapsed % BURN_IN_INTERVAL_MS)
        val snap = api.snapshot
        if (snap != null) {
            val nowMs = agentNowMs()
            for (s in boundSessions) {
                val ts = Format.parseRfc3339(s.lastActivityAt) ?: Format.parseRfc3339(s.lastActivity)
                if (ts != null) {
                    delay = minOf(delay, SessionPresentation.tileAgoChangeMs(nowMs - ts))
                    if (s.state == SessionState.WORKING) {
                        // The 60 s work-lease crossing (effective state).
                        delay = minOf(delay, SessionPresentation.boundaryDelayMs(ts + SessionPresentation.WORK_LEASE_MS - nowMs))
                    }
                    if (s.state == SessionState.IDLE) {
                        // The 60 min idle-sleep crossing (animation stem).
                        delay = minOf(delay, SessionPresentation.boundaryDelayMs(ts + SessionPresentation.IDLE_SLEEP_MS - nowMs))
                    }
                }
                Format.parseRfc3339(s.turnStartedAt)?.let {
                    delay = minOf(delay, SessionPresentation.turnChangeMs(nowMs - it))
                }
                val bg = s.bg
                val obs = bg?.observedAtMs
                if (bg != null && obs != null) {
                    for (a in bg.agents) {
                        delay = minOf(delay, Format.compactDurationChangeMs(nowMs - (obs - a.elapsedS * 1000)))
                    }
                    for (t in bg.tasks) {
                        if (t.kind == BgKind.MONITOR) {
                            val endMs = obs + (t.expiresInS ?: 0L) * 1000
                            delay = minOf(delay, Format.compactRemainingChangeMs(endMs - nowMs))
                        } else {
                            delay = minOf(delay, Format.compactDurationChangeMs(nowMs - (obs - t.elapsedS * 1000)))
                        }
                    }
                }
            }
            for (p in snap.providers.orEmpty()) {
                for (l in p.limits) {
                    val resetMs = Format.parseRfc3339(l.resetsAt)
                    if (resetMs != null) delay = minOf(delay, Format.countdownChangeMs(resetMs - nowMs))
                    fullInSeconds(l.usedPercent, l.elapsedPercent, l.windowSeconds)?.let {
                        delay = minOf(delay, Format.countdownChangeMs((it * 1000).toLong()))
                    }
                }
                // "updated Xm ago" (slide marker) — see the report note on LimitsView.
                limitsSource(p.sources)?.freshness?.lastSuccessAt?.let(Format::parseRfc3339)?.let {
                    delay = minOf(delay, Format.agoChangeMs(nowMs - it))
                }
            }
        }
        return SessionPresentation.clampTickMs(delay)
    }

    private fun itemParams(marginStart: Int) =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { this.marginStart = marginStart }

    /**
     * Burn-in: drift the whole content root inside its reserved padding every
     * few minutes. The hidden-exit overlay lives outside [root], so its corner
     * hit target never moves.
     */
    private fun applyBurnInShift() {
        val tick = (SystemClock.elapsedRealtime() / BURN_IN_INTERVAL_MS).toInt()
        if (tick == lastBurnInTick) return
        lastBurnInTick = tick
        val s = HomePresentation.burnInShift(tick)
        root.translationX = dp(s.xDp).toFloat()
        root.translationY = dp(s.yDp).toFloat()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private val timePrefs by lazy {
        getSharedPreferences("aidock_home_time", Context.MODE_PRIVATE)
    }

    private companion object {
        const val KEY_FRESH_WALL_MS = "last_fresh_wall_ms"
        const val RAIL_WIDTH_DP = 214
        const val BURN_IN_INTERVAL_MS = 3 * 60_000L

        /** F11: the tick never sleeps past a minute whatever the labels say. */
        const val MAX_TICK_MS = 60_000L

        /** RAIL_STAT_LABELS "Turn" (session level time label). */
        const val TURN_STAT_INDEX = 2

        /** PROJECT_STAT_LABELS "Last active" (home level time label). */
        const val LAST_ACTIVE_STAT_INDEX = 1

        /**
         * Perf (U7): one grid/rail rebind per this gap for DATA binds — bounds
         * the storm frames (each bind is 20-40 ms of main thread on the dock).
         * Navigation binds never see this gap (F2, [BindGate]).
         */
        const val MIN_BIND_GAP_MS = 950L

        /**
         * F11: the bounded frame/data waits re-post at this modest gap (never
         * a busy spin) and give up after [MAX_RETRY_WAITS] waits (~10 s); a
         * later trigger re-arms them ([BoundedRetry]).
         */
        const val RETRY_MS = 50L

        const val MAX_RETRY_WAITS = 200

        /** The clawd stems a working session rotates through (perf U7 prewarm). */
        val WORKING_STEMS = listOf(
            "clawd-working-typing",
            "clawd-working-building",
            "clawd-working-conducting",
            "clawd-working-debugger",
            "clawd-working-wizard",
            "clawd-working-beacon",
            "clawd-working-thinking",
        )

        /** v3 prototype "‹ Projects" pill text (#C9CED4; not a v2 token). */
        val BACK_PILL_TEXT = 0xFFC9CED4.toInt()

        // Mirrors HiddenExit's corner/hold (private there): same gesture, popped
        // one level first. ponytail: ceiling is a HiddenExit back-hook; upgrade
        // when that file is next touched.
        const val HIDDEN_EXIT_CORNER_DP = 72
        const val HIDDEN_EXIT_HOLD_MS = 5_000L
    }
}
