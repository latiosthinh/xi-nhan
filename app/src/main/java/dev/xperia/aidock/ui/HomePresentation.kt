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
        val since = if (dataFromHhmm.isEmpty()) "" else I18n.t.linkSince(dataFromHhmm)
        return when {
            live && transport == Transport.USB ->
                LinkIcon(R.drawable.ic_transport_usb, Theme.TEXT2, I18n.t.linkUsb)
            live ->
                LinkIcon(R.drawable.ic_transport_wifi, Theme.TEXT2, I18n.t.linkWifi)
            connState == ConnState.CONNECTING ->
                LinkIcon(R.drawable.ic_link_connecting, Theme.AMBER, I18n.t.linkConnecting)
            connState == ConnState.RECONNECTING ->
                LinkIcon(R.drawable.ic_link_connecting, Theme.AMBER, I18n.t.linkReconnecting + since)
            else ->
                LinkIcon(R.drawable.ic_link_offline, Theme.RED, I18n.t.offline + since)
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
            val t = I18n.t.summaryNeedsYou(needsYou)
            groups.add(SummaryGroup(StateIcon.NEEDS_YOU, t, t))
        }
        if (working > 0) groups.add(SummaryGroup(StateIcon.WORKING, "$working", I18n.t.summaryWorking(working)))
        if (background > 0) groups.add(SummaryGroup(StateIcon.BACKGROUND, "$background", I18n.t.summaryBackground(background)))
        val idleTotal = idle + done
        if (idleTotal > 0) groups.add(SummaryGroup(StateIcon.IDLE, "$idleTotal", I18n.t.summaryIdle(idleTotal)))
        if (groups.isEmpty()) return listOf(
            SummaryGroup(StateIcon.WORKING, "0", I18n.t.summaryWorking(0)),
            SummaryGroup(StateIcon.BACKGROUND, "0", I18n.t.summaryBackground(0)),
            SummaryGroup(StateIcon.IDLE, "0", I18n.t.summaryIdle(0)),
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

