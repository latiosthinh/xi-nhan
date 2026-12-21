package dev.xperia.aidock.ui

import dev.xperia.aidock.data.HostInfo
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import java.time.ZoneId

/**
 * Pure presentation logic (JVM-testable, no Android imports): session ->
 * animation key + activity text, C5.2 state decay, C6 offline mapping, C10
 * project grouping and tile models, C8 paging, level state, C5.3 titles and
 * C5.4 rail-ready values, "ago" durations, and limit-window outlook.
 */
object SessionPresentation {

    /**
     * C5.2: longer than the work lease without activity is never "working".
     * Same lease and same expiry as agent/state.py resolve_session_state
     * ("working" only while age < work_lease_seconds): at exactly 60 s of age
     * the session is no longer "working".
     */
    const val WORK_LEASE_MS = 60_000L

    /** G14/v6: 2x4 grid slots per level (7 tiles + pager when overflowing). */
    const val GRID_SLOTS = 8

    /** G19: outside taps are ignored this long after the action row opens. */
    const val ACTIONS_DISMISS_GUARD_MS = 400L

    const val IDLE_SLEEP_MS = 60L * 60_000L

    // ------------------------------------------------------------- C5.2 decay

    /**
     * Presentation-time state (never mutates the wire): WORKING whose
     * last-good activity is at least [WORK_LEASE_MS] old presents as IDLE —
     * the same lease expiry as the agent state machine (a lease of exactly
     * 60 s of age is already expired). Waiting/needs-you is never decayed
     * (the user must act). Unknown timestamps are never decayed.
     */
    fun effectiveState(s: Session, nowMs: Long): SessionState =
        if (isStaleWorking(s, nowMs)) SessionState.IDLE else s.state

    fun isStaleWorking(s: Session, nowMs: Long): Boolean {
        if (s.state != SessionState.WORKING) return false
        val ts = lastActivityMs(s) ?: return false
        return nowMs - ts >= WORK_LEASE_MS
    }

    // ----------------------------------------------------- C6 animation/text

    /**
     * Per-tile animation at all times: [offline] NEVER swaps the animation (the
     * old "offline = clawd-disconnected" rule is gone; offline is shown by the
     * strip and by dimming tiles). Stale WORKING decays per [effectiveState]:
     * idle-living vs sleeping at 60 min.
     */
    fun animationFor(s: Session, offline: Boolean, nowMs: Long): String =
        when (effectiveState(s, nowMs)) {
            SessionState.WAITING -> "clawd-notification"
            SessionState.DONE -> "clawd-happy"
            SessionState.BACKGROUND -> "clawd-working-beacon"
            SessionState.IDLE -> {
                val idleMs = lastActivityMs(s)?.let { nowMs - it }
                if (idleMs == null || idleMs >= IDLE_SLEEP_MS) "clawd-sleeping" else "clawd-idle-living"
            }
            SessionState.WORKING -> workingAnimation(s.tool)
        }

    /**
     * State-based activity text. [offline] is kept for rail call-site
     * compatibility and ignored (C6: offline shows only via the strip/dim);
     * stale WORKING reads as "Idle since HH:MM" (C5.2). R11: a wire `activity`
     * marked "Scheduled" (exactly, or "Scheduled · <rest>") keeps that prefix
     * on the composed line for every state.
     */
    fun activityTextFor(
        s: Session,
        offline: Boolean,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val sched = scheduledRest(s.activity)
        val body = when (effectiveState(s, nowMs)) {
            SessionState.WORKING -> toolTarget(s, sched)
            SessionState.WAITING -> I18n.t.needsApproval(toolTarget(s, sched))
            SessionState.DONE -> {
                val d = s.lastTurnDurationSeconds
                if (d == null) I18n.t.finished
                else {
                    val t = d.toLong()
                    I18n.t.finishedTurn("${t / 60}m ${t % 60}s")
                }
            }
            SessionState.IDLE -> {
                val ts = lastActivityMs(s)
                if (ts == null) I18n.t.idle else I18n.t.idleSince(Format.hhmm(ts, zone))
            }
            SessionState.BACKGROUND -> {
                // G27: "Turn ended HH:MM · N running" (N = tasks + agents);
                // unknown timestamp drops the time part.
                val running = (s.bg?.tasks?.size ?: 0) + (s.bg?.agents?.size ?: 0)
                val ts = lastActivityMs(s)
                val ended = if (ts == null) I18n.t.turnEnded else I18n.t.turnEndedAt(Format.hhmm(ts, zone))
                "$ended · ${I18n.t.running(running)}"
            }
        }
        return if (sched != null) I18n.t.scheduled(body) else body
    }

    /** R11: the agent's marker — wire `activity` "Scheduled" or "Scheduled · <rest>" -> <rest> ("" when bare). */
    private fun scheduledRest(activity: String?): String? {
        val a = activity?.trim() ?: return null
        return when {
            a == "Scheduled" -> ""
            a.startsWith("Scheduled · ") -> a.removePrefix("Scheduled · ").trim()
            else -> null
        }
    }

    /** Parsed `activity` (already "<Tool>: <target>") wins; else tool; else "Thinking". */
    private fun toolTarget(s: Session, scheduledRest: String? = null): String {
        val act = if (scheduledRest != null) scheduledRest else s.activity
        return act?.takeIf { it.isNotBlank() }
            ?: s.tool?.takeIf { it.isNotBlank() }
            ?: I18n.t.thinking
    }

    private fun workingAnimation(tool: String?): String {
        val t = tool?.trim()?.lowercase().orEmpty()
        return when (t) {
            "edit", "write", "notebookedit" -> "clawd-working-typing"
            "bash" -> "clawd-working-building"
            "agent", "task" -> "clawd-working-conducting"
            "read", "grep", "glob" -> "clawd-working-debugger"
            "webfetch", "websearch" -> "clawd-working-wizard"
            "" -> "clawd-working-thinking"
            else -> when {
                t.startsWith("mcp__") || t.startsWith("lsp") -> "clawd-working-beacon"
                else -> "clawd-working-typing"
            }
        }
    }

    /** lastActivityAt preferred over legacy lastActivity. */
    private fun lastActivityMs(s: Session): Long? =
        Format.parseRfc3339(s.lastActivityAt) ?: Format.parseRfc3339(s.lastActivity)

    // ------------------------------------------------------------- C5.3 titles

    /** Wire `title` wins; fallback "Session HH:MM" from startedAt. */
    fun titleFor(s: Session, zone: ZoneId = ZoneId.systemDefault()): String {
        s.title?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val started = Format.parseRfc3339(s.startedAt) ?: return I18n.t.session
        return I18n.t.sessionAt(Format.hhmm(started, zone))
    }

    /** Tile/rail state label (C10): Needs you / Working / Done / Idle. */
    fun stateLabel(state: SessionState): String = when (state) {
        SessionState.WAITING -> I18n.t.needsYou
        SessionState.WORKING -> I18n.t.working
        SessionState.BACKGROUND -> I18n.t.background
        SessionState.DONE -> I18n.t.done
        SessionState.IDLE -> I18n.t.idle
    }

    // ------------------------------------------------------- C10 grouping

    /**
     * One project's sessions, most urgent first. [name] is the grouping key
     * ([projectKey]: `host/folder` on a multi-PC view, else the folder);
     * [label] is the folder shown to the user; [host] the PC (null = single PC).
     */
    data class ProjectGroup(
        val name: String,
        val sessions: List<Session>,
        val label: String = name,
        val host: String? = null,
    )

    /**
     * Group by project key (one tile per project per PC). Expects [sorted]
     * order in, so groups take the position of their most urgent session
     * (needs-you > working > done > idle, then most recent activity).
     */
    fun groupProjects(sorted: List<Session>): List<ProjectGroup> {
        val byKey = LinkedHashMap<String, ArrayList<Session>>()
        for (s in sorted) {
            byKey.getOrPut(projectKey(s)) { ArrayList() }.add(s)
        }
        return byKey.map { (key, list) ->
            val first = list.first()
            ProjectGroup(key, list, projectFolder(first.project), first.host)
        }
    }

    /**
     * Project grouping key: the folder alone on one PC; `host/folder` when the
     * session came from a hub that sees several PCs, so the same repo name on
     * two PCs gives two tiles. Single-PC snapshots carry no host: unchanged.
     */
    fun projectKey(s: Session): String {
        val folder = projectFolder(s.project)
        val host = s.host?.takeIf { it.isNotEmpty() } ?: return folder
        return "$host/$folder"
    }

    /** "project/path label" (contract v1) -> project folder name. */
    fun projectFolder(project: String): String =
        project.trim().trimEnd('\\', '/').substringAfterLast('/').substringAfterLast('\\')

    /**
     * Project summary line: "3 sessions · 2 working · 1 idle". The "N sessions
     * · " prefix is dropped for a single session; zero-count parts are dropped.
     * Counts use the decayed states (C5.2).
     */
    fun projectSummary(sessions: List<Session>, nowMs: Long, withCount: Boolean = true): String {
        var needsYou = 0
        var working = 0
        var background = 0
        var done = 0
        var idle = 0
        for (s in sessions) {
            when (effectiveState(s, nowMs)) {
                SessionState.WAITING -> needsYou++
                SessionState.WORKING -> working++
                SessionState.BACKGROUND -> background++
                SessionState.DONE -> done++
                SessionState.IDLE -> idle++
            }
        }
        val parts = ArrayList<String>(4)
        val t = I18n.t
        if (needsYou > 0) parts.add(t.summaryNeedsYou(needsYou))
        if (working > 0) parts.add(t.summaryWorking(working))
        if (background > 0) parts.add(t.summaryBackground(background))
        if (done > 0) parts.add(t.summaryDone(done))
        if (idle > 0) parts.add(t.summaryIdle(idle))
        val body = parts.joinToString(" · ")
        return if (withCount && sessions.size > 1) "${t.sessionsPrefix(sessions.size)}$body" else body
    }

    // ------------------------------------------------------------ C8 paging

    /** One pager page dot (v6 isPager): 4 dp tall, radius 2 dp. */
    data class PagerDot(val widthDp: Int, val color: Int)

    /**
     * Pager cell model (G23 v45): the page count "2/3", the page dots and the
     * TalkBack labels - [label] is the whole card's group sentence,
     * [prevLabel]/[nextLabel] name the two halves. Both halves are always
     * enabled (wrap-around), so no direction state lives here.
     */
    data class Pager(
        val count: String,
        val pageIndex: Int,
        val pageCount: Int,
        val label: String,
        val prevLabel: String,
        val nextLabel: String,
        val dots: List<PagerDot>,
    )

    /** One grid page: item slice plus the pager tile in the last slot. */
    data class PagePlan(
        val from: Int,
        val count: Int,
        val index: Int,
        val pageCount: Int,
        val pager: Pager?,
    )

    /** 7 + pager when the items overflow [slots], else every slot (G14). */
    fun perPage(itemCount: Int, slots: Int = GRID_SLOTS): Int =
        if (itemCount > slots) slots - 1 else slots

    fun pageCount(itemCount: Int, slots: Int = GRID_SLOTS): Int {
        val n = maxOf(0, itemCount)
        val per = perPage(n, slots)
        return maxOf(1, (n + per - 1) / per)
    }

    /** [page] is clamped into range; both pager halves wrap around. */
    fun pagePlan(
        itemCount: Int,
        page: Int,
        slots: Int = GRID_SLOTS,
        noun: String = I18n.t.nounSessions,
    ): PagePlan {
        val n = maxOf(0, itemCount)
        val per = perPage(n, slots)
        val pages = pageCount(n, slots)
        val index = page.coerceIn(0, pages - 1)
        val from = index * per
        val count = (n - from).coerceIn(0, per)
        val pager = if (pages <= 1) {
            null
        } else {
            Pager(
                count = "${index + 1}/$pages",
                pageIndex = index,
                pageCount = pages,
                label = I18n.t.pagerLabel(noun, index + 1, pages),
                prevLabel = I18n.t.pagerPrev(noun),
                nextLabel = I18n.t.pagerNext(noun),
                dots = (0 until pages).map { i ->
                    PagerDot(
                        widthDp = if (i == index) PAGER_DOT_CURRENT_DP else PAGER_DOT_DP,
                        color = if (i == index) Theme.ORANGE else Theme.BORDER_SOFT,
                    )
                },
            )
        }
        return PagePlan(from, count, index, pages, pager)
    }

    /** v6 pager dots: 6 dp inactive, 16 dp current. */
    const val PAGER_DOT_DP = 6
    const val PAGER_DOT_CURRENT_DP = 16

    /** G23 v45: a horizontal drag of 24 dp fires a page swipe (was touchSlop). */
    const val SWIPE_THRESHOLD_DP = 24

    /** One 2x4 grid cell's content (G23): tile, blank pad, or the pager. */
    enum class Slot { TILE, EMPTY, PAGER }

    /**
     * G23 v45 slot plan: the pager is pinned to the bottom-right cell (slot
     * 8) and a short last page pads the cells BEFORE it with blanks. Without
     * a pager the plan is just the tiles.
     */
    fun slotPlan(tiles: Int, hasPager: Boolean, slots: Int = GRID_SLOTS): List<Slot> {
        if (!hasPager) return List(maxOf(0, tiles)) { Slot.TILE }
        val n = tiles.coerceIn(0, slots - 1)
        return List(slots) { i ->
            when {
                i < n -> Slot.TILE
                i == slots - 1 -> Slot.PAGER
                else -> Slot.EMPTY
            }
        }
    }

    // ------------------------------------------------------- sleeping groups

    /** Key of the group tile that folds sleeping items (never a project or session key). */
    const val SLEEPING_KEY = "\u0000sleeping"

    /** A session sleeps by the creature's own rule: idle >= [IDLE_SLEEP_MS] or no activity time. */
    fun isSleeping(s: Session, nowMs: Long): Boolean =
        animationFor(s, false, nowMs) == "clawd-sleeping"

    /** A project sleeps when ALL its sessions sleep. */
    fun isSleepingGroup(g: ProjectGroup, nowMs: Long): Boolean =
        g.sessions.all { isSleeping(it, nowMs) }

    /** Sleeping projects that are not pinned (pinned projects are never folded). */
    fun sleepingGroups(groups: List<ProjectGroup>, pinned: Set<String>, nowMs: Long): List<ProjectGroup> =
        groups.filter { it.name !in pinned && isSleepingGroup(it, nowMs) }

    /**
     * The PC that qualifies legacy plain pins ([ProjectPins.migrateToHost]), so
     * they match the live `host/folder` group keys. A session's own [Session.host]
     * decides (its key carries the host even when the hub lists a single PC);
     * else the hub's first PC when it is a hub view. Null = keys stay plain.
     */
    fun pinHostOf(sessions: List<Session>, hosts: List<HostInfo>?): String? =
        sessions.firstNotNullOfOrNull { s -> s.host?.takeIf { it.isNotEmpty() } }
            ?: hosts?.takeIf { it.size > 1 }?.firstOrNull()?.name?.takeIf { it.isNotEmpty() }

    // --------------------------------------------------------- level + state

    /**
     * C10 level: projects home is the root. [SleepingProjects] lists the folded
     * projects of the home level; [SleepingSessions] lists a project's folded
     * sessions. Both are reached only by the group tile.
     */
    sealed class GridLevel {
        object Projects : GridLevel()
        data class Project(val name: String) : GridLevel()
        object SleepingProjects : GridLevel()
        data class SleepingSessions(val name: String) : GridLevel()
    }

    /** True for the levels that list sessions (the project's Sessions level and its sleeping list). */
    fun isSessionLevel(level: GridLevel): Boolean =
        level is GridLevel.Project || level is GridLevel.SleepingSessions

    /** The project a session level belongs to, or null on the home levels. */
    fun sessionLevelProject(level: GridLevel): String? = when (level) {
        is GridLevel.Project -> level.name
        is GridLevel.SleepingSessions -> level.name
        else -> null
    }

    /**
     * What one level lists. [groups] (home levels) or [sessions] (session
     * levels) are the tiles before the group tile; [groupTile] adds the
     * sleeping group tile at the end with [groupCount] folded items.
     * [projectSessions] is the whole project (session levels), for the header.
     */
    data class LevelItems(
        val sessionItems: Boolean,
        val groups: List<ProjectGroup>,
        val sessions: List<Session>,
        val groupTile: Boolean,
        val groupCount: Int,
        val projectSessions: List<Session>,
    ) {
        /** Tiles before the group tile. */
        val rawCount: Int get() = if (sessionItems) sessions.size else groups.size

        /** Every item the pager counts, the group tile included. */
        val count: Int get() = rawCount + if (groupTile) 1 else 0
    }

    /**
     * The items of [level]: Projects shows the awake projects (pinned ones
     * included) and the group tile when a project sleeps; SleepingProjects
     * lists the folded projects; a project shows its awake sessions and the
     * group tile when one sleeps; SleepingSessions lists the folded sessions.
     */
    fun levelItems(level: GridLevel, ord: Ordering, pinned: Set<String>, nowMs: Long): LevelItems {
        val sleepingCount: (List<ProjectGroup>) -> Int = { sleepingGroups(it, pinned, nowMs).size }
        return when (level) {
            GridLevel.Projects -> {
                val awake = ord.groups.filter { it.name in pinned || !isSleepingGroup(it, nowMs) }
                LevelItems(
                    sessionItems = false,
                    groups = pinFirst(awake, pinned),
                    sessions = emptyList(),
                    groupTile = sleepingCount(ord.groups) > 0,
                    groupCount = sleepingCount(ord.groups),
                    projectSessions = emptyList(),
                )
            }
            GridLevel.SleepingProjects -> {
                val folded = sleepingGroups(ord.groups, pinned, nowMs)
                LevelItems(false, folded, emptyList(), false, folded.size, emptyList())
            }
            is GridLevel.Project, is GridLevel.SleepingSessions -> {
                val name = sessionLevelProject(level).orEmpty()
                val all = ord.sorted.filter { projectKey(it) == name }
                val folded = all.filter { isSleeping(it, nowMs) }
                if (level is GridLevel.SleepingSessions) {
                    LevelItems(true, emptyList(), folded, false, 0, all)
                } else {
                    val awake = all.filter { !isSleeping(it, nowMs) }
                    LevelItems(true, emptyList(), awake, folded.isNotEmpty(), folded.size, all)
                }
            }
        }
    }

    /**
     * Level + page + selection state (C10/C8 + G8): the page resets when the
     * level changes, survives data refreshes and clamps when items shrink.
     * G8: the home level selects a PROJECT (a tile tap never changes level);
     * the project level selects a session. "‹ Projects" keeps the project
     * selected.
     */
    class GridState {
        var level: GridLevel = GridLevel.Projects
            private set
        var page: Int = 0
            private set

        /** Home-level selection (project name). */
        var selectedProject: String? = null
            private set

        /** Project-level selection (session opaqueId). */
        var selectedSessionId: String? = null
            private set

        /** G8 project tile tap: select only, never change level. */
        fun selectProject(name: String) {
            selectedProject = name
        }

        /** G8 session tile tap: select the session. */
        fun selectSession(id: String) {
            selectedSessionId = id
        }

        // ------------------------------------------------- G19 action row

        /** The project tile currently swapped for the G19 action row. */
        var actionsFor: String? = null
            private set

        private var actionsOpenedAtMs = 0L
        private var lpFired = false

        /**
         * G19: long-press (500 ms) on a home project tile selects the project
         * and swaps THAT tile's content for the action row. [nowMs] opens the
         * 400 ms outside-tap guard ([ACTIONS_DISMISS_GUARD_MS]).
         */
        fun longPressProject(name: String, nowMs: Long) {
            selectedProject = name
            actionsFor = name
            actionsOpenedAtMs = nowMs
            lpFired = true
        }

        /**
         * G19 project tile tap: the tap right after a long-press is eaten
         * ([lpFired], the prototype's "next tap"); otherwise it selects and
         * closes the row. Returns false when consumed (nothing must happen).
         */
        fun tapProject(name: String): Boolean {
            if (lpFired) {
                lpFired = false
                return false
            }
            selectedProject = name
            closeActions()
            return true
        }

        /**
         * The lift from the long-press: never a tap and never a close (the
         * release guard). Android folds the prototype's phantom up-click into
         * the lift itself, so the flag is consumed here.
         */
        fun releaseAfterLongPress() {
            lpFired = false
        }

        /** Tap on the row itself ("keep"): clears the release guard only. */
        fun keepActions() {
            lpFired = false
        }

        /** Back button in the row: closes it, the project stays selected. */
        fun backFromActions(): Boolean = closeActions()

        /**
         * A tap anywhere outside the row. The prototype's `dismissMenu` ignores
         * taps for 400 ms after the row opens (the lifting finger must not
         * close it). Returns true when the tap closed the row.
         */
        fun outsideTap(nowMs: Long): Boolean {
            if (actionsFor == null) return false
            if (nowMs - actionsOpenedAtMs < ACTIONS_DISMISS_GUARD_MS) return false
            return closeActions()
        }

        /** Every row action (pin / show / sessions) closes the row. */
        fun closeActions(): Boolean {
            val open = actionsFor != null
            actionsFor = null
            lpFired = false
            return open
        }

        /** Sessions button: open the selected project's session level. */
        fun openProject(name: String) {
            closeActions()
            selectedProject = name
            level = GridLevel.Project(name)
            page = 0
        }

        /** "‹ Projects" / system back / hidden exit: true when a level was popped. */
        fun back(): Boolean {
            val target = when (val l = level) {
                GridLevel.Projects -> return false
                GridLevel.SleepingProjects -> GridLevel.Projects
                is GridLevel.SleepingSessions -> GridLevel.Project(l.name)
                is GridLevel.Project -> GridLevel.Projects
            }
            closeActions()
            level = target
            page = 0
            return true
        }

        /** The sleeping group tile on Projects: the folded projects list. */
        fun openSleepingProjects() {
            closeActions()
            level = GridLevel.SleepingProjects
            page = 0
        }

        /** The sleeping group tile on a project: that project's folded sessions. */
        fun openSleepingSessions(name: String) {
            closeActions()
            selectedProject = name
            level = GridLevel.SleepingSessions(name)
            page = 0
        }

        /**
         * Data refresh: keep the page, clamp when items shrink. [remainingKeys]
         * lists the item keys still present (null = unchanged); a row left on
         * a vanished item closes.
         */
        fun refresh(itemCount: Int, remainingKeys: List<String>? = null): Int {
            page = page.coerceIn(0, pageCount(itemCount) - 1)
            val row = actionsFor
            if (row != null && remainingKeys != null && row !in remainingKeys) closeActions()
            return page
        }

        /** Next pager half: wraps from the last page to the first (G23 v45). */
        fun nextPage(itemCount: Int): Int {
            closeActions() // the row's tile left the page
            page = (page + 1).mod(pageCount(itemCount))
            return page
        }

        /** Previous pager half: wraps from the first page to the last (G23 v45). */
        fun prevPage(itemCount: Int): Int {
            closeActions() // the row's tile left the page
            page = (page - 1).mod(pageCount(itemCount))
            return page
        }

        /** Horizontal swipe: wraps like the halves; [next] = right swipe. */
        fun swipe(next: Boolean, itemCount: Int): Int =
            if (next) nextPage(itemCount) else prevPage(itemCount)

        /** Banner tap (C10/C8): open the session's project level on its page. */
        fun goTo(target: BannerTarget) {
            closeActions()
            selectedProject = target.projectName
            selectedSessionId = target.selectedId
            level = GridLevel.Project(target.projectName)
            page = target.page
        }
    }

    /** Where a banner tap must land (C10/C8). */
    data class BannerTarget(val projectName: String, val page: Int, val selectedId: String)

    /**
     * Banner tap: the session's project level, the page that holds the
     * session, and the selection.
     */
    fun bannerTarget(sessions: List<Session>, opaqueId: String, nowMs: Long): BannerTarget? {
        val sorted = sorted(sessions, nowMs)
        val s = sorted.firstOrNull { it.opaqueId == opaqueId } ?: return null
        val name = projectKey(s)
        val group = sorted.filter { projectKey(it) == name }
        val index = group.indexOfFirst { it.opaqueId == opaqueId }
        if (index < 0) return null
        return BannerTarget(name, index / perPage(group.size), opaqueId)
    }

    // ----------------------------------------------------------- tile models

    /**
     * G13/v6 selection chrome for one tile (both levels): 1.5 dp #D97757
     * border, #211C1B fill, 3 dp #D97757 at 22% outer glow, a soft drop
     * shadow (0 6dp 18dp rgba(0,0,0,.45)) and the 3 dp orange left bar inset
     * 14 dp top/bottom with 0 2 2 0 dp corners. Unselected: 1 dp #1F232A
     * border, #131519 fill, no glow/shadow/bar.
     */
    data class TileChrome(
        val borderWidthDp: Float,
        val borderColor: Int,
        val fillColor: Int,
        val glowDp: Int,
        val glowColor: Int,
        val glowAlpha: Float,
        val shadow: Boolean,
        val bar: Boolean,
    )

    fun tileChrome(selected: Boolean): TileChrome =
        if (selected) {
            TileChrome(
                borderWidthDp = 1.5f,
                borderColor = Theme.BORDER_SELECTED,
                fillColor = Theme.SURFACE_SELECTED,
                glowDp = SELECTED_GLOW_DP,
                glowColor = Theme.ORANGE,
                glowAlpha = SELECTED_GLOW_ALPHA,
                shadow = true,
                bar = true,
            )
        } else {
            TileChrome(
                borderWidthDp = 1f,
                borderColor = Theme.BORDER,
                fillColor = Theme.SURFACE,
                glowDp = 0,
                glowColor = Theme.ORANGE,
                glowAlpha = 0f,
                shadow = false,
                bar = false,
            )
        }

    const val SELECTED_GLOW_DP = 3
    const val SELECTED_GLOW_ALPHA = 0.22f

    /** G13 left accent bar geometry (dp): 3 wide, inset 14, corners 0 2 2 0. */
    const val SELECTED_BAR_DP = 3
    const val SELECTED_BAR_INSET_DP = 14
    const val SELECTED_BAR_RADIUS_DP = 2

    /** Tile corner radius (G17: 12 -> 6 dp). */
    const val TILE_RADIUS_DP = 6

    /**
     * G19 action row (v6 isActions): the tile content swapped in place for
     * Back + Pin/Unpin + Show on PC + Sessions. TalkBack labels are part of
     * the model. [pinFilled] follows the prototype: UNPINNED projects draw
     * the solid pin icon and the label "Pin"; PINNED draw the outline and
     * "Unpin".
     */
    data class ActionRow(
        val backLabel: String,
        val pinLabel: String,
        val pinFilled: Boolean,
        val showLabel: String,
        val sessionsLabel: String,
    )

    /**
     * One grid tile (v6): project tiles are two lines (name + count chips),
     * session tiles add a right-aligned ago and an activity line. Exactly one
     * state chip on session tiles; one count chip per non-zero state on
     * project tiles. [actions] is the G19 row on the one open project tile.
     */
    data class Tile(
        val key: String,
        val title: String,
        val chips: List<RailChip>,
        val anim: String,
        val selected: Boolean,
        /** Pinned project tiles draw the pin glyph (G13). */
        val pinned: Boolean,
        val label: String,
        /** Session tiles only (project tiles never show an ago, G13). */
        val ago: String = "",
        val showAgo: Boolean = false,
        /** Session tiles only (project tiles are two lines, G14). */
        val activity: String = "",
        /** G19: non-null on the project tile currently showing the action row. */
        val actions: ActionRow? = null,
        /** Session tiles on a multi-PC view: the PC name caption (TEXT3); "" = none. */
        val host: String = "",
    )

    data class GridModel(
        val level: GridLevel,
        val tiles: List<Tile>,
        val pager: Pager?,
        /** Grouping key of the open project ([projectKey]); "" at home. */
        val projectName: String,
        val projectSummary: String,
        val itemCount: Int,
        /** C6: offline dims the tiles (~60%); it never swaps animations. */
        val dimmed: Boolean,
        /** Folder shown in the panel header (the key minus its PC prefix). */
        val projectLabel: String = projectName,
        /** PC of the open project; null = single PC (no "on HOST" line). */
        val projectHost: String? = null,
    )

    /** F2: one ordering + grouping pass over the wire sessions. */
    data class Ordering(val sorted: List<Session>, val groups: List<ProjectGroup>)

    /**
     * F2: [sorted] + [groupProjects] are computed ONCE per data change or
     * effective-state/animation transition (see [structuralKey]) — a tick
     * with unchanged [structuralKey] reuses the previous pass. [computes]
     * counts the real passes (tests pin it).
     */
    class OrderingCache {
        var computes: Int = 0
            private set

        private var key: List<List<Any>>? = null
        private var value: Ordering? = null

        fun update(sessions: List<Session>, nowMs: Long): Ordering {
            val k = structuralKey(sessions, nowMs)
            val cached = value
            if (cached != null && k == key) return cached
            val sorted = sorted(sessions, nowMs)
            val o = Ordering(sorted, groupProjects(sorted))
            key = k
            value = o
            computes++
            return o
        }
    }

    /**
     * F2: everything of the presentation that is structural — the data, the
     * decayed state and the animation stem (which flips at the 60 min idle
     * sleep). Equal keys mean identical ordering/grouping/tile structure, so
     * only the ticking time labels can differ.
     */
    fun structuralKey(sessions: List<Session>, nowMs: Long): List<List<Any>> =
        sessions.map { listOf(it, effectiveState(it, nowMs), animationFor(it, false, nowMs)) }

    /**
     * Tiles for one level/page plus the pager tile (G14). [pinned] pins
     * project tiles to the FRONT of the home grid (G12/G13), each group's own
     * urgency/recency order preserved inside the pinned and unpinned groups.
     * [actionsFor] is the home-level project tile currently showing the G19
     * action row (null = none). F2: the page is sliced BEFORE the tiles are
     * formatted — only the visible slice pays title/ago/chips/text work — and
     * a cached [ordering] (F2) skips the repeat sort/group pass.
     */
    fun gridModel(
        sessions: List<Session>,
        level: GridLevel,
        page: Int,
        selectedId: String? = null,
        offline: Boolean = false,
        pinned: Set<String> = emptySet(),
        actionsFor: String? = null,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        ordering: Ordering? = null,
    ): GridModel {
        val ord = ordering ?: run {
            val s = sorted(sessions, nowMs)
            Ordering(s, groupProjects(s))
        }
        val items = levelItems(level, ord, pinned, nowMs)
        val sessionItems = items.sessionItems
        val plan = pagePlan(
            items.count,
            page,
            GRID_SLOTS,
            if (sessionItems) I18n.t.nounSessions else I18n.t.nounProjects,
        )
        // F2: format ONLY the visible slice (was: every tile, then subList).
        val tiles: List<Tile> = (plan.from until plan.from + plan.count).map { i ->
            when {
                i >= items.rawCount -> sleepingTile(items)
                // G8: [selectedId] is the selected PROJECT name at the home level
                // (a project tile tap selects only; it never opens the level).
                sessionItems -> sessionTile(items.sessions[i], selectedId, nowMs, zone)
                else -> projectTile(items.groups[i], selectedId, pinned, actionsFor, nowMs, zone)
            }
        }
        val project = items.projectSessions
        val header = when (level) {
            GridLevel.SleepingProjects -> I18n.t.sleepingProjects
            else -> project.firstOrNull()?.let { projectFolder(it.project) }.orEmpty()
        }
        return GridModel(
            level = level,
            tiles = tiles,
            pager = plan.pager,
            projectName = sessionLevelProject(level) ?: "",
            projectSummary = when (level) {
                GridLevel.SleepingProjects -> I18n.t.projects(items.groupCount)
                else -> if (sessionItems) projectSummary(project, nowMs, withCount = false) else ""
            },
            itemCount = items.count,
            dimmed = offline,
            projectLabel = header,
            projectHost = if (sessionItems) project.firstOrNull()?.host else null,
        )
    }

    /**
     * The sleeping group tile: moon glyph (the idle chip), "Sleeping", the
     * count line, and the sleeping creature. Never selected, never a PC action.
     */
    private fun sleepingTile(items: LevelItems): Tile {
        val n = items.groupCount
        val line = if (items.sessionItems) I18n.t.sessions(n) else I18n.t.projects(n)
        return Tile(
            key = SLEEPING_KEY,
            title = I18n.t.sleeping,
            chips = listOf(stateChip(SessionState.IDLE)),
            anim = "clawd-sleeping",
            selected = false,
            pinned = false,
            label = I18n.t.showSleeping(if (items.sessionItems) I18n.t.nounSessions else I18n.t.nounProjects, line),
            activity = line,
        )
    }

    /** G12/G13: pinned projects first, stable (urgency/recency order kept in both halves). */
    fun pinFirst(groups: List<ProjectGroup>, pinned: Set<String>): List<ProjectGroup> =
        if (pinned.isEmpty()) groups
        else groups.sortedByDescending { it.name in pinned }

    /**
     * Session tile chip: exactly one state chip (G15 colours). U2: the
     * working/background/idle states show the animated glyph ALONE (word in
     * [RailChip.desc]); Waiting shows the needs-you glyph + its word; Done
     * keeps its dot + word chip.
     */
    fun stateChip(state: SessionState): RailChip = when (state) {
        SessionState.WAITING -> RailChip(I18n.t.needsYou, CHIP_NEEDS_YOU, 500, StateIcon.NEEDS_YOU, I18n.t.needsYou)
        SessionState.WORKING -> RailChip("", CHIP_WORKING, 400, StateIcon.WORKING, I18n.t.working)
        SessionState.BACKGROUND -> RailChip("", CHIP_BACKGROUND, 400, StateIcon.BACKGROUND, I18n.t.background)
        SessionState.DONE -> RailChip(I18n.t.done, CHIP_DONE, 400)
        SessionState.IDLE -> RailChip("", CHIP_IDLE, 400, StateIcon.IDLE, I18n.t.idle)
    }

    private fun sessionTile(s: Session, selectedId: String?, nowMs: Long, zone: ZoneId): Tile {
        val state = effectiveState(s, nowMs)
        val title = titleFor(s, zone)
        return Tile(
            key = s.opaqueId,
            title = title,
            chips = listOf(stateChip(state)),
            anim = animationFor(s, false, nowMs),
            selected = s.opaqueId == selectedId,
            pinned = false,
            label = I18n.t.showSession(title),
            ago = tileAgo(s, nowMs),
            showAgo = true,
            activity = activityTextFor(s, false, nowMs, zone),
            host = s.host.orEmpty(),
        )
    }

    private fun projectTile(
        g: ProjectGroup,
        selectedName: String?,
        pinned: Set<String>,
        actionsFor: String?,
        nowMs: Long,
        zone: ZoneId,
    ): Tile {
        val top = g.sessions.first()
        val isPinned = g.name in pinned
        return Tile(
            key = g.name,
            title = g.label,
            chips = sessionChips(g.sessions, nowMs),
            anim = animationFor(top, false, nowMs),
            selected = g.name == selectedName,
            pinned = isPinned,
            label = I18n.t.showInPanel(g.label),
            actions = if (g.name == actionsFor) {
                ActionRow(
                    backLabel = I18n.t.backTo(g.label),
                    pinLabel = if (isPinned) I18n.t.unpin else I18n.t.pin,
                    pinFilled = !isPinned,
                    showLabel = I18n.t.showOnPc(g.label),
                    sessionsLabel = I18n.t.showSessionsOf(g.label),
                )
            } else {
                null
            },
        )
    }

    private fun strongState(state: SessionState): Boolean =
        state == SessionState.WAITING || state == SessionState.WORKING

    /**
     * Tile "ago" (v6): the compact existing format, with "just now" instead of
     * "now" for a sub-second age. Unknown age renders empty.
     */
    fun tileAgo(s: Session, nowMs: Long): String {
        val ts = lastActivityMs(s) ?: return ""
        val seconds = ((nowMs - ts) / 1000.0).coerceAtLeast(0.0)
        return if (seconds < 1.0) I18n.t.justNow else ago(seconds)
    }

    /**
     * F11: ms until [tileAgo]/[ago] would render a different string — second
     * marks while the age shows seconds ("12s"/"just now"), minute marks after.
     * Past boundary (negative age, clock skew) is clamped to age 0 and returns
     * 1 s — at least one normal tick step (>= [MIN_TICK_MS]), never 0/1; the
     * caller clamps the composed delay anyway. Visible labels are unaffected.
     */
    fun tileAgoChangeMs(ageMs: Long): Long {
        val a = ageMs.coerceAtLeast(0L)
        return if (a < 60_000L) {
            if (a < 1_000L) 1_000L - a else 1_000L - a % 1_000L
        } else {
            60_000L - a % 60_000L
        }
    }

    /**
     * F11: ms until the rail Turn duration ("12s" / "2m 3s" / "1h 4m") would
     * render a different string — second marks below an hour, minute marks above.
     * Past boundary (negative turn, clock skew) is clamped to 0 and returns
     * 1 s — at least one normal tick step (>= [MIN_TICK_MS]), never 0/1; the
     * caller clamps the composed delay anyway. Visible labels are unaffected.
     */
    fun turnChangeMs(turnMs: Long): Long {
        val t = turnMs.coerceAtLeast(0L)
        return if (t < 3_600_000L) 1_000L - t % 1_000L else 60_000L - t % 60_000L
    }

    // --------------------------------------- F11 perf: tick re-arm floor

    /**
     * F11 perf floor: no tick ever re-arms below one normal step. The single
     * clamp at the return of [dev.xperia.aidock.ui.HomeActivity.nextTickDelayMs]
     * keeps a past boundary or sub-frame remainder from busy-spinning the main
     * thread at 1 ms (measured: 9.3% -> 62% idle CPU).
     */
    const val MIN_TICK_MS = 250L

    /**
     * F11 perf: the min-term for one display boundary [boundaryInMs] away.
     * A boundary in the past (<= 0) is "due now, already handled by this
     * tick" (the tick renders before re-arming) and is dropped — it must
     * never force a sub-frame re-arm; the old `.coerceAtLeast(1L)` sites
     * busy-spun at 1 ms. A future boundary schedules exactly up to itself.
     * Composed delays are floored at [MIN_TICK_MS] by [clampTickMs].
     */
    fun boundaryDelayMs(boundaryInMs: Long): Long =
        if (boundaryInMs > 0) boundaryInMs else Long.MAX_VALUE

    /**
     * F11 perf: the one clamp — every delay the tick scheduler returns is at
     * least [MIN_TICK_MS], whatever past boundary or tiny remainder fed it.
     */
    fun clampTickMs(delayMs: Long): Long = delayMs.coerceAtLeast(MIN_TICK_MS)

    // ------------------------------------------------ C5.4 rail-ready values

    /**
     * Rail-ready session values (C5.4). "—" is shown ONLY where the wire value
     * is null (turn also reads "—" for idle/done, per the rail spec).
     */
    data class SessionModel(
        val opaqueId: String,
        val project: String,
        val title: String,
        val state: SessionState,
        val label: String,
        val stateStrong: Boolean,
        val activity: String,
        val ago: String,
        val agoText: String,
        val anim: String,
        val model: String?,
        val modelText: String,
        val startedAt: String?,
        val startedText: String,
        val turnText: String,
        val tokens: Long?,
        val tokensText: String,
        val contextUsedTokens: Long?,
        val contextSizeTokens: Long?,
        val contextText: String,
        val costUsd: Double?,
        val costText: String,
    )

    fun sessionModel(s: Session, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): SessionModel {
        val state = effectiveState(s, nowMs)
        val seconds = lastActivityMs(s)?.let { ((nowMs - it) / 1000.0).coerceAtLeast(0.0) }
        val turnStarted = Format.parseRfc3339(s.turnStartedAt)
        return SessionModel(
            opaqueId = s.opaqueId,
            project = s.project,
            title = titleFor(s, zone),
            state = state,
            label = stateLabel(state),
            stateStrong = strongState(state),
            activity = activityTextFor(s, false, nowMs, zone),
            ago = seconds?.let { ago(it) } ?: "",
            agoText = when {
                seconds == null -> "—"
                seconds < 1 -> I18n.t.justNow
                else -> I18n.t.ago(ago(seconds))
            },
            anim = animationFor(s, false, nowMs),
            model = s.model,
            modelText = s.model?.trim()?.takeIf { it.isNotEmpty() }?.removePrefix("claude-") ?: "—",
            startedAt = s.startedAt,
            startedText = Format.parseRfc3339(s.startedAt)?.let { Format.hhmm(it, zone) } ?: "—",
            turnText = when {
                state == SessionState.IDLE || state == SessionState.DONE ||
                    state == SessionState.BACKGROUND -> "—"
                turnStarted == null -> "—"
                else -> durationText(((nowMs - turnStarted) / 1000L).coerceAtLeast(0L))
            },
            tokens = s.tokens,
            tokensText = s.tokens?.let { Format.tokens(it) } ?: "—",
            contextUsedTokens = s.contextUsedTokens,
            contextSizeTokens = s.contextSizeTokens,
            contextText = contextText(s),
            costUsd = s.costUsd,
            costText = Format.cost(s.costUsd),
        )
    }

    private fun contextText(s: Session): String {
        val used = s.contextUsedTokens
        val size = s.contextSizeTokens
        if (used == null && size == null) return "—"
        fun side(v: Long?): String = v?.let { Format.tokens(it) } ?: "—"
        return "${side(used)} / ${side(size)}"
    }

    private fun durationText(seconds: Long): String = when {
        seconds < 60 -> "${seconds}s"
        seconds < 3600 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    }

    // --------------------------------------------------------------- shared

    /** needs-you (working decayed down), working, background, done, idle; recent first. */
    fun sorted(sessions: List<Session>, nowMs: Long): List<Session> =
        sessions.sortedWith(
            compareBy({ rank(effectiveState(it, nowMs)) }, { -(lastActivityMs(it) ?: 0L) }),
        )

    private fun rank(s: SessionState): Int = when (s) {
        SessionState.WAITING -> 0
        SessionState.WORKING -> 1
        SessionState.BACKGROUND -> 2
        SessionState.DONE -> 3
        SessionState.IDLE -> 4
    }

    /**
     * "now" / "12s" / "4m" / "1h14m" (seconds/minutes/hours). The hour form
     * is compact (see [Format.hm], G5 deviation from ui-spec examples) so a
     * full project name still fits beside the ago in a tile.
     */
    fun ago(seconds: Double): String = when {
        seconds < 1 -> I18n.t.now
        seconds < 60 -> "${seconds.toLong()}s"
        seconds < 3600 -> "${(seconds / 60).toLong()}m"
        else -> {
            val h = (seconds / 3600).toLong()
            val m = ((seconds % 3600) / 60).toLong()
            Format.hm(h, m)
        }
    }

    /**
     * Limit-window outlook. Projections only while the window is active
     * (0 < w < 100); unknown/expired/zero-elapsed windows fall to the pace rules.
     */
    fun outlook(
        usedPercent: Double,
        elapsedPercent: Double?,
        windowSeconds: Double?,
        secondsUntilReset: Double?,
    ): String {
        val u = usedPercent
        val w = elapsedPercent
        if (w != null && w > 0 && w < 100 && u > 0) {
            if (u >= 100) return I18n.t.fullInNow
            if (windowSeconds != null && secondsUntilReset != null) {
                val fullIn = (windowSeconds * w / 100.0) * (100.0 - u) / u
                if (fullIn < secondsUntilReset) return I18n.t.fullIn(ago(fullIn))
            }
        }
        if (w == null) return I18n.t.onPace
        return when {
            u > w + 12 -> I18n.t.burningFast
            u < w - 10 -> I18n.t.plentyLeft
            else -> I18n.t.onPace
        }
    }

    /** Red threshold for the limits table. */
    fun isRed(usedPercent: Double): Boolean = usedPercent >= 90
}
