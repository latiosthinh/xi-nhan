package dev.xperia.aidock

import dev.xperia.aidock.data.BgAgent
import dev.xperia.aidock.data.BgInfo
import dev.xperia.aidock.data.BgKind
import dev.xperia.aidock.data.BgTask
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.ui.Format
import dev.xperia.aidock.ui.SessionPresentation
import dev.xperia.aidock.ui.StateIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class SessionPresentationTest {

    private val nowMs = 1_800_000_000_000L

    private fun ts(deltaMs: Long): String = Instant.ofEpochMilli(nowMs - deltaMs).toString()

    private fun sess(
        state: SessionState,
        tool: String? = null,
        activity: String? = null,
        title: String? = null,
        startedAt: String? = null,
        turnStartedAt: String? = null,
        lastActivityAt: String? = null,
        lastActivity: String = "",
        lastTurnDurationSeconds: Double? = null,
        opaqueId: String = "s",
    ) = Session(
        opaqueId = opaqueId,
        project = "p",
        state = state,
        lastActivity = lastActivity,
        model = null,
        tokens = null,
        tool = tool,
        activity = activity,
        title = title,
        lastActivityAt = lastActivityAt,
        startedAt = startedAt,
        turnStartedAt = turnStartedAt,
        lastTurnDurationSeconds = lastTurnDurationSeconds,
    )

    private fun anim(s: Session, offline: Boolean = false) =
        SessionPresentation.animationFor(s, offline, nowMs)

    private fun text(s: Session, offline: Boolean = false, zone: ZoneId = ZoneOffset.UTC) =
        SessionPresentation.activityTextFor(s, offline, nowMs, zone)

    // ------------------------------------------------------ animation mapping

    @Test
    fun workingToolToAnimationTable() {
        val cases = listOf(
            "Edit" to "clawd-working-typing",
            "Write" to "clawd-working-typing",
            "NotebookEdit" to "clawd-working-typing",
            "Bash" to "clawd-working-building",
            "Agent" to "clawd-working-conducting",
            "Task" to "clawd-working-conducting",
            "Read" to "clawd-working-debugger",
            "Grep" to "clawd-working-debugger",
            "Glob" to "clawd-working-debugger",
            "WebFetch" to "clawd-working-wizard",
            "WebSearch" to "clawd-working-wizard",
            "mcp__ide__diagnostics" to "clawd-working-beacon",
            "mcp__github__search_code" to "clawd-working-beacon",
            "LSP" to "clawd-working-beacon",
            "TodoWrite" to "clawd-working-typing",
        )
        for ((tool, expected) in cases) {
            assertEquals(
                "tool $tool",
                expected,
                anim(sess(SessionState.WORKING, tool = tool, lastActivityAt = ts(0))),
            )
        }
    }

    @Test
    fun workingNoToolThinks() {
        assertEquals("clawd-working-thinking", anim(sess(SessionState.WORKING, tool = null)))
    }

    @Test
    fun waitingDoneMapToNotificationHappy() {
        assertEquals("clawd-notification", anim(sess(SessionState.WAITING)))
        assertEquals("clawd-happy", anim(sess(SessionState.DONE)))
    }

    @Test
    fun idleBoundarySixtyMinutes() {
        // 59.x min -> idle-living
        assertEquals("clawd-idle-living", anim(sess(SessionState.IDLE, lastActivityAt = ts(59 * 60_000L))))
        assertEquals("clawd-idle-living", anim(sess(SessionState.IDLE, lastActivityAt = ts(59 * 60_000L + 30_000L))))
        // exactly 60.0 min -> sleeping
        assertEquals("clawd-sleeping", anim(sess(SessionState.IDLE, lastActivityAt = ts(60 * 60_000L))))
        assertEquals("clawd-sleeping", anim(sess(SessionState.IDLE, lastActivityAt = ts(2 * 60 * 60_000L))))
    }

    // ------------------------------------------------------------ C6 offline

    @Test
    fun offlineKeepsPerTileAnimations() {
        // C6: offline never swaps the animation; each tile keeps its state/tool.
        val cases = listOf(
            "clawd-working-building" to
                sess(SessionState.WORKING, tool = "Bash", lastActivityAt = ts(0)),
            "clawd-notification" to sess(SessionState.WAITING),
            "clawd-happy" to sess(SessionState.DONE),
            "clawd-idle-living" to sess(SessionState.IDLE, lastActivityAt = ts(0)),
            // stale working decays to idle-living, offline included (C5.2)
            "clawd-idle-living" to
                sess(SessionState.WORKING, tool = "Bash", lastActivityAt = ts(10 * 60_000L)),
        )
        for ((expected, s) in cases) {
            assertEquals(expected, anim(s, offline = true))
            assertEquals("offline == online", anim(s, offline = false), anim(s, offline = true))
        }
    }

    @Test
    fun disconnectedAnimationNeverUsedOnTiles() {
        val states = listOf(
            sess(SessionState.WORKING, tool = "Bash"),
            sess(SessionState.WAITING),
            sess(SessionState.DONE),
            sess(SessionState.IDLE),
        )
        for (s in states) {
            for (offline in listOf(false, true)) {
                assertFalse(
                    "offline=$offline",
                    anim(s, offline = offline).contains("disconnected"),
                )
            }
        }
    }

    @Test
    fun offlineKeepsStateBasedActivityText() {
        // C6: no "Last seen" swap either; offline shows via strip + tile dim.
        val working = sess(SessionState.WORKING, tool = "Bash", activity = "Bash: gradlew assembleDebug")
        assertEquals("Bash: gradlew assembleDebug", text(working, offline = true))
        assertEquals(text(working, offline = false), text(working, offline = true))
    }

    // ------------------------------------------------------ C5.2 decay rules

    @Test
    fun staleWorkingDecayBoundaryAtExactly60s() {
        val base = requireNotNull(Format.parseRfc3339("2026-12-02T12:04:03Z"))
        val s = sess(SessionState.WORKING, tool = "Bash", activity = "Bash: npm test", lastActivityAt = "2026-12-02T12:04:03Z")
        // 59s: still inside the 60s work lease -> working
        assertEquals(SessionState.WORKING, SessionPresentation.effectiveState(s, base + 59_000L))
        // exactly 60s: the lease expires here, same boundary as agent/state.py
        // resolve_session_state ("working" only while age < work_lease_seconds)
        assertEquals(SessionState.IDLE, SessionPresentation.effectiveState(s, base + 60_000L))
        // 61s: longer than the lease -> never working
        assertEquals(SessionState.IDLE, SessionPresentation.effectiveState(s, base + 61_000L))
        assertEquals("clawd-working-building", SessionPresentation.animationFor(s, false, base + 59_000L))
        assertEquals("clawd-idle-living", SessionPresentation.animationFor(s, false, base + 60_000L))
        assertEquals("clawd-idle-living", SessionPresentation.animationFor(s, false, base + 61_000L))
        assertEquals(
            "Bash: npm test",
            SessionPresentation.activityTextFor(s, false, base + 59_000L, ZoneOffset.UTC),
        )
        assertEquals(
            "Idle since 12:04",
            SessionPresentation.activityTextFor(s, false, base + 60_000L, ZoneOffset.UTC),
        )
        assertEquals(
            "Idle since 12:04",
            SessionPresentation.activityTextFor(s, false, base + 61_000L, ZoneOffset.UTC),
        )
    }

    @Test
    fun staleWorkingNineHoursPresentsIdleSleeping() {
        // last-good "working" data 9h old: never working again -> idle +
        // sleeping (>= 60 min), "Idle since …" text
        val base = requireNotNull(Format.parseRfc3339("2026-12-02T12:04:03Z"))
        val s = sess(SessionState.WORKING, tool = "Bash", lastActivityAt = "2026-12-02T12:04:03Z")
        val nineHoursOn = base + 9 * 60 * 60_000L
        assertEquals(SessionState.IDLE, SessionPresentation.effectiveState(s, nineHoursOn))
        assertEquals("clawd-sleeping", SessionPresentation.animationFor(s, false, nineHoursOn))
        assertEquals(
            "Idle since 12:04",
            SessionPresentation.activityTextFor(s, false, nineHoursOn, ZoneOffset.UTC),
        )
    }

    @Test
    fun freshWorkingTenSecondsStaysWorking() {
        val s = sess(SessionState.WORKING, tool = "Bash", lastActivityAt = ts(10_000L))
        assertEquals(SessionState.WORKING, SessionPresentation.effectiveState(s, nowMs))
        assertEquals("clawd-working-building", anim(s))
    }

    @Test
    fun staleWorkingSleepsAfterSixtyMinutes() {
        assertEquals(
            "clawd-idle-living",
            anim(sess(SessionState.WORKING, tool = "Bash", lastActivityAt = ts(59 * 60_000L))),
        )
        assertEquals(
            "clawd-sleeping",
            anim(sess(SessionState.WORKING, tool = "Bash", lastActivityAt = ts(60 * 60_000L))),
        )
    }

    @Test
    fun decayAppliesOnlyToWorking() {
        // needs-you and done keep their state even when old
        assertEquals(
            SessionState.WAITING,
            SessionPresentation.effectiveState(sess(SessionState.WAITING, lastActivityAt = ts(9 * 60 * 60_000L)), nowMs),
        )
        assertEquals(
            SessionState.DONE,
            SessionPresentation.effectiveState(sess(SessionState.DONE, lastActivityAt = ts(9 * 60 * 60_000L)), nowMs),
        )
        // unknown timestamps are never decayed ("now - lastActivityAt > 60s" needs both sides)
        assertEquals(
            SessionState.WORKING,
            SessionPresentation.effectiveState(sess(SessionState.WORKING, tool = "Bash"), nowMs),
        )
    }

    // --------------------------------------------------------- activity text

    @Test
    fun workingActivityText() {
        // parsed activity field wins (already "<Tool>: <target>")
        assertEquals(
            "Bash: gradlew assembleDebug",
            text(sess(SessionState.WORKING, tool = "Bash", activity = "Bash: gradlew assembleDebug")),
        )
        assertEquals(
            "Edit: PlayerActivity.kt",
            text(sess(SessionState.WORKING, tool = "Edit", activity = "Edit: PlayerActivity.kt")),
        )
        // no activity: tool name; no tool at all: Thinking
        assertEquals("Bash", text(sess(SessionState.WORKING, tool = "Bash")))
        assertEquals("Thinking", text(sess(SessionState.WORKING, tool = null)))
        assertEquals("Thinking", text(sess(SessionState.WORKING, activity = "Thinking")))
    }

    @Test
    fun waitingActivityText() {
        assertEquals(
            "Needs approval · Bash: npm test",
            text(sess(SessionState.WAITING, tool = "Bash", activity = "Bash: npm test")),
        )
        assertEquals("Needs approval · Thinking", text(sess(SessionState.WAITING)))
    }

    @Test
    fun doneActivityText() {
        assertEquals(
            "Finished · 2m 5s turn",
            text(sess(SessionState.DONE, lastTurnDurationSeconds = 125.0)),
        )
        assertEquals(
            "Finished · 0m 19s turn",
            text(sess(SessionState.DONE, lastTurnDurationSeconds = 19.4)),
        )
        assertEquals("Finished", text(sess(SessionState.DONE, lastTurnDurationSeconds = null)))
    }

    @Test
    fun idleActivityText() {
        // 12:04Z = 19:04 in Asia/Ho_Chi_Minh: spec "Idle since 19:04" is local wall time.
        assertEquals(
            "Idle since 19:04",
            text(
                sess(SessionState.IDLE, lastActivityAt = "2026-12-02T12:04:03Z"),
                zone = ZoneId.of("Asia/Ho_Chi_Minh"),
            ),
        )
        assertEquals(
            "Idle since 12:04",
            text(sess(SessionState.IDLE, lastActivityAt = "2026-12-02T12:04:03Z"), zone = ZoneOffset.UTC),
        )
    }

    // --------------------------------------------------- R11 Scheduled prefix

    @Test
    fun scheduledIdleKeepsPrefix() {
        val s = sess(
            SessionState.IDLE,
            activity = "Scheduled · Idle since 18:44",
            lastActivityAt = "2026-12-02T18:44:00Z",
        )
        val line = text(s)
        assertTrue("line=$line", line.startsWith("Scheduled · "))
        assertTrue("line=$line", line.contains("Idle since"))
        assertEquals("Scheduled · Idle since 18:44", line)
        // bare marker is the same marker
        assertEquals(
            "Scheduled · Idle since 18:44",
            text(
                sess(SessionState.IDLE, activity = "Scheduled", lastActivityAt = "2026-12-02T18:44:00Z"),
            ),
        )
    }

    @Test
    fun scheduledWorkingKeepsPrefix() {
        val line = text(
            sess(
                SessionState.WORKING,
                tool = "Task",
                activity = "Scheduled · task-notification task-id bhah820j5",
                lastActivityAt = ts(0),
            ),
        )
        assertTrue("line=$line", line.startsWith("Scheduled"))
        assertEquals("Scheduled · task-notification task-id bhah820j5", line)
    }

    @Test
    fun scheduledDoneKeepsPrefix() {
        val line = text(
            sess(
                SessionState.DONE,
                activity = "Scheduled · Idle since 18:44",
                lastTurnDurationSeconds = 42.0,
            ),
        )
        assertTrue("line=$line", line.startsWith("Scheduled"))
        assertEquals("Scheduled · Finished · 0m 42s turn", line)
        // waiting form too
        assertEquals(
            "Scheduled · Needs approval · Bash: npm test",
            text(sess(SessionState.WAITING, tool = "Bash", activity = "Scheduled · Bash: npm test")),
        )
    }

    @Test
    fun nonScheduledTextUnchanged() {
        // byte-identical to the pre-R11 composition in every state
        assertEquals(
            "Bash: gradlew assembleDebug",
            text(sess(SessionState.WORKING, tool = "Bash", activity = "Bash: gradlew assembleDebug", lastActivityAt = ts(0))),
        )
        assertEquals(
            "Needs approval · Bash: npm test",
            text(sess(SessionState.WAITING, tool = "Bash", activity = "Bash: npm test")),
        )
        assertEquals(
            "Finished · 2m 5s turn",
            text(sess(SessionState.DONE, lastTurnDurationSeconds = 125.0)),
        )
        assertEquals(
            "Idle since 12:04",
            text(sess(SessionState.IDLE, lastActivityAt = "2026-12-02T12:04:03Z"), zone = ZoneOffset.UTC),
        )
    }

    @Test
    fun scheduledStaleWorkingDecaysWithPrefix() {
        val base = requireNotNull(Format.parseRfc3339("2026-12-02T12:04:03Z"))
        val s = sess(
            SessionState.WORKING,
            tool = "Task",
            activity = "Scheduled · task-notification task-id bhah820j5",
            lastActivityAt = "2026-12-02T12:04:03Z",
        )
        assertEquals(
            "Scheduled · task-notification task-id bhah820j5",
            SessionPresentation.activityTextFor(s, false, base + 59_000L, ZoneOffset.UTC),
        )
        // C5.2 decay kept: stale WORKING reads as idle, now with the prefix
        assertEquals(
            "Scheduled · Idle since 12:04",
            SessionPresentation.activityTextFor(s, false, base + 60_000L, ZoneOffset.UTC),
        )
    }

    // ---------------------------------------------------------- C5.3 titles

    @Test
    fun titleWireValueWins() {
        assertEquals(
            "Redesign the dock rail",
            SessionPresentation.titleFor(sess(SessionState.WORKING, title = "Redesign the dock rail")),
        )
    }

    @Test
    fun titleFallbackToSessionStartTime() {
        // 09:40Z = 16:40 in Asia/Ho_Chi_Minh
        val zone = ZoneId.of("Asia/Ho_Chi_Minh")
        assertEquals(
            "Session 16:40",
            SessionPresentation.titleFor(
                sess(SessionState.WORKING, startedAt = "2026-12-02T09:40:00Z"),
                zone = zone,
            ),
        )
        // blank title is a missing title
        assertEquals(
            "Session 16:40",
            SessionPresentation.titleFor(
                sess(SessionState.WORKING, title = "   ", startedAt = "2026-12-02T09:40:00Z"),
                zone = zone,
            ),
        )
        // nothing at all
        assertEquals("Session", SessionPresentation.titleFor(sess(SessionState.IDLE)))
    }

    @Test
    fun sameProjectSessionsShowDistinctTitles() {
        // C5.3: tile/rail titles bind each session's own wire title (fallback
        // "Session HH:MM" from that session's start), so two same-project
        // sessions never show the same name.
        val zone = ZoneId.of("Asia/Ho_Chi_Minh")
        val a = sess(
            SessionState.WORKING,
            title = "Refactor the rail",
            startedAt = "2026-12-02T09:40:00Z",
            opaqueId = "a",
        )
        val b = sess(
            SessionState.WORKING,
            title = "Fix tile widths",
            startedAt = "2026-12-02T10:05:00Z",
            opaqueId = "b",
        )
        assertEquals("Refactor the rail", SessionPresentation.titleFor(a, zone))
        assertEquals("Fix tile widths", SessionPresentation.titleFor(b, zone))
        // fallbacks are per-session start times as well
        val fa = sess(SessionState.IDLE, startedAt = "2026-12-02T09:40:00Z", opaqueId = "c")
        val fb = sess(SessionState.IDLE, startedAt = "2026-12-02T10:05:00Z", opaqueId = "d")
        assertEquals("Session 16:40", SessionPresentation.titleFor(fa, zone))
        assertEquals("Session 17:05", SessionPresentation.titleFor(fb, zone))
    }

    // ------------------------------------------------ C5.4 rail-ready values

    @Test
    fun railValuesFilledFromWire() {
        val s = Session(
            opaqueId = "s1",
            project = "D:/code/Xperia",
            state = SessionState.WORKING,
            lastActivity = "",
            model = "claude-sonnet-4",
            tokens = 1_600_000L,
            tool = "Bash",
            activity = "Bash: gradlew assembleDebug",
            title = "Redesign the dock rail",
            lastActivityAt = ts(12_000L),
            startedAt = "2026-12-02T09:40:00Z",
            turnStartedAt = ts(400_000L),
            contextUsedTokens = 142_000L,
            contextSizeTokens = 1_000_000L,
            costUsd = 4.82,
        )
        val m = SessionPresentation.sessionModel(s, nowMs, ZoneId.of("Asia/Ho_Chi_Minh"))
        assertEquals("Redesign the dock rail", m.title)
        assertEquals("sonnet-4", m.modelText) // "claude-" prefix stripped (C7)
        assertEquals("16:40", m.startedText)
        assertEquals("6m 40s", m.turnText)
        assertEquals("1.6M", m.tokensText)
        assertEquals("142k / 1M", m.contextText)
        assertEquals("$4.82", m.costText)
        assertEquals("Working", m.label)
        assertEquals("12s", m.ago)
        assertEquals("12s ago", m.agoText)
    }

    @Test
    fun railValuesDashOnlyWhenWireValueIsNull() {
        val m = SessionPresentation.sessionModel(sess(SessionState.IDLE), nowMs, ZoneOffset.UTC)
        assertEquals("—", m.modelText)
        assertEquals("—", m.startedText)
        assertEquals("—", m.turnText)
        assertEquals("—", m.tokensText)
        assertEquals("—", m.contextText)
        assertEquals("—", m.costText)
        // present-but-zero values are NOT dashes
        val zero = Session(
            opaqueId = "z",
            project = "p",
            state = SessionState.WORKING,
            lastActivity = "",
            model = "claude-sonnet-4",
            tokens = 0L,
            turnStartedAt = ts(30_000L),
            contextUsedTokens = 0L,
            contextSizeTokens = 200_000L,
            costUsd = 0.0,
        ).let { it.copy(lastActivityAt = ts(0)) }
        val z = SessionPresentation.sessionModel(zero, nowMs, ZoneOffset.UTC)
        assertEquals("sonnet-4", z.modelText)
        assertEquals("0", z.tokensText)
        assertEquals("30s", z.turnText)
        assertEquals("0 / 200k", z.contextText)
        assertEquals("$0.00", z.costText)
    }

    // ------------------------------------------------------- G27 background

    @Test
    fun backgroundLabelAndAnimation() {
        assertEquals("Background", SessionPresentation.stateLabel(SessionState.BACKGROUND))
        assertEquals("clawd-working-beacon", anim(sess(SessionState.BACKGROUND)))
        assertEquals(
            "clawd-working-beacon",
            anim(sess(SessionState.BACKGROUND, lastActivityAt = ts(9 * 60 * 60_000L))),
        )
    }

    @Test
    fun backgroundActivityText() {
        val s = sess(SessionState.BACKGROUND, lastActivityAt = "2026-12-02T12:04:03Z").copy(
            bg = BgInfo(
                tasks = listOf(
                    BgTask("gradlew assembleDebug", BgKind.SHELL, 42),
                    BgTask("round-4d build watch", BgKind.MONITOR, 10, 1620),
                ),
                agents = listOf(BgAgent("map the rail layout code", "haiku-5-5", 3)),
            ),
        )
        assertEquals("Turn ended 12:04 · 3 running", text(s, zone = ZoneOffset.UTC))
    }

    @Test
    fun backgroundActivityTextUnknownTimestamp() {
        val withBg = sess(SessionState.BACKGROUND).copy(
            bg = BgInfo(emptyList(), listOf(BgAgent("deep scan", null, 1))),
        )
        assertEquals("Turn ended · 1 running", text(withBg, zone = ZoneOffset.UTC))
        assertEquals("Turn ended · 0 running", text(sess(SessionState.BACKGROUND), zone = ZoneOffset.UTC))
    }

    @Test
    fun backgroundActivityTextScheduledPrefix() {
        val s = sess(
            SessionState.BACKGROUND,
            activity = "Scheduled · Idle since 12:04",
            lastActivityAt = "2026-12-02T12:04:03Z",
        ).copy(bg = BgInfo(listOf(BgTask("t", BgKind.MONITOR, 1, 60)), emptyList()))
        assertEquals("Scheduled · Turn ended 12:04 · 1 running", text(s, zone = ZoneOffset.UTC))
    }

    @Test
    fun backgroundRankBetweenWorkingAndDone() {
        val n = sess(SessionState.WAITING, lastActivityAt = ts(1_000L), opaqueId = "w")
        val k = sess(SessionState.WORKING, lastActivityAt = ts(2_000L), opaqueId = "k")
        val b = sess(SessionState.BACKGROUND, lastActivityAt = ts(3_000L), opaqueId = "b")
        val d = sess(SessionState.DONE, lastActivityAt = ts(4_000L), opaqueId = "d")
        val i = sess(SessionState.IDLE, lastActivityAt = ts(5_000L), opaqueId = "i")
        assertEquals(
            listOf("w", "k", "b", "d", "i"),
            SessionPresentation.sorted(listOf(i, d, b, k, n), nowMs).map { it.opaqueId },
        )
    }

    @Test
    fun backgroundProjectSummaryAndChips() {
        val sessions = listOf(
            sess(SessionState.WORKING, opaqueId = "k"),
            sess(SessionState.BACKGROUND, opaqueId = "b1"),
            sess(SessionState.BACKGROUND, opaqueId = "b2"),
            sess(SessionState.DONE, opaqueId = "d"),
            sess(SessionState.IDLE, opaqueId = "i"),
        )
        assertEquals(
            "1 working · 2 background · 1 done · 1 idle",
            SessionPresentation.projectSummary(sessions, nowMs, withCount = false),
        )
        // project tile chips: the #9CC2FF "N background" chip between working and done
        // (U2: icon + COUNT for working/background/idle, dot + word for done)
        val tile = SessionPresentation.gridModel(
            sessions = sessions,
            level = SessionPresentation.GridLevel.Projects,
            page = 0,
            nowMs = nowMs,
        ).tiles[0]
        assertEquals(listOf("1", "2", "1 done", "1"), tile.chips.map { it.text })
        assertEquals(listOf("1 working", "2 background", "1 done", "1 idle"), tile.chips.map { it.desc })
        assertEquals(0xFF9CC2FF.toInt(), tile.chips[1].color)
        assertEquals(400, tile.chips[1].weight)
        assertEquals(StateIcon.BACKGROUND, tile.chips[1].icon)
        // session tile: one Background glyph chip in the same colour (U2)
        val chip = SessionPresentation.stateChip(SessionState.BACKGROUND)
        assertEquals("", chip.text) // icon alone, no word
        assertEquals(StateIcon.BACKGROUND, chip.icon)
        assertEquals("Background", chip.desc)
        assertEquals(0xFF9CC2FF.toInt(), chip.color)
        assertEquals(400, chip.weight)
    }

    @Test
    fun backgroundTurnReadsDash() {
        val s = sess(
            SessionState.BACKGROUND,
            turnStartedAt = "2026-12-02T12:00:00Z",
            lastActivityAt = ts(0),
        )
        assertEquals("—", SessionPresentation.sessionModel(s, nowMs, ZoneOffset.UTC).turnText)
    }

    // ------------------------------------------------------------- sort order

    @Test
    fun sortOrderWaitingWorkingDoneIdleMostRecentFirst() {
        val w1 = sess(SessionState.WAITING, lastActivityAt = ts(1_000L), opaqueId = "w1")
        val w2 = sess(SessionState.WAITING, lastActivityAt = ts(2_000L), opaqueId = "w2")
        val k1 = sess(SessionState.WORKING, lastActivityAt = ts(500L), opaqueId = "k1")
        val d1 = sess(SessionState.DONE, lastActivityAt = ts(100L), opaqueId = "d1")
        val i1 = sess(SessionState.IDLE, lastActivityAt = ts(50L), opaqueId = "i1")
        val sorted = SessionPresentation.sorted(listOf(i1, d1, w2, k1, w1), nowMs)
        assertEquals(listOf("w1", "w2", "k1", "d1", "i1"), sorted.map { it.opaqueId })
    }

    @Test
    fun sortPrefersLastActivityAtOverLegacyLastActivity() {
        val a = sess(
            SessionState.WORKING,
            lastActivityAt = ts(9_000L),
            lastActivity = ts(100L),
            opaqueId = "a",
        )
        val b = sess(
            SessionState.WORKING,
            lastActivityAt = ts(8_000L),
            lastActivity = ts(200L),
            opaqueId = "b",
        )
        // by lastActivityAt: b (8s ago) is more recent than a (9s ago); legacy would say the opposite
        assertEquals(listOf("b", "a"), SessionPresentation.sorted(listOf(a, b), nowMs).map { it.opaqueId })
    }

    @Test
    fun sortDecaysStaleWorking() {
        val stale = sess(SessionState.WORKING, lastActivityAt = ts(9 * 60_000L), opaqueId = "stale")
        val fresh = sess(SessionState.WORKING, lastActivityAt = ts(1_000L), opaqueId = "fresh")
        val done = sess(SessionState.DONE, lastActivityAt = ts(5 * 60_000L), opaqueId = "done")
        // stale working sorts as idle, i.e. behind done
        assertEquals(listOf("fresh", "done", "stale"), SessionPresentation.sorted(listOf(stale, fresh, done), nowMs).map { it.opaqueId })
    }

    // ------------------------------------------------------------- ago format

    @Test
    fun agoFormat() {
        assertEquals("now", SessionPresentation.ago(0.0))
        assertEquals("now", SessionPresentation.ago(0.4))
        assertEquals("12s", SessionPresentation.ago(12.0))
        assertEquals("59s", SessionPresentation.ago(59.0))
        assertEquals("4m", SessionPresentation.ago(240.0))
        assertEquals("59m", SessionPresentation.ago(3599.0))
        assertEquals("1h", SessionPresentation.ago(3600.0))
        // G5: compact hour form (no space) — the project name must fit.
        assertEquals("1h14m", SessionPresentation.ago(4440.0))
        assertEquals("4h38m", SessionPresentation.ago(16_680.0))
        assertEquals("33h25m", SessionPresentation.ago(33 * 3600.0 + 25 * 60.0))
        // 3-digit hours drop the minutes: "116h4m" renders "116h".
        assertEquals("116h", SessionPresentation.ago(116 * 3600.0 + 4 * 60.0))
        assertEquals("111h", SessionPresentation.ago(401_700.0))
    }

    // --------------------------------------------------------------- outlook

    @Test
    fun outlookFullInNowTakesPrecedenceOverBurningFast() {
        // u >= 100 while window active: projection wins even though pace says burning
        assertEquals("Full in now", SessionPresentation.outlook(100.0, 85.0, 18000.0, 1000.0))
    }

    @Test
    fun outlookFullInTime() {
        // T = (10000 * 0.25) * 50/50 = 2500s = 41m < R
        assertEquals("Full in ~41m", SessionPresentation.outlook(50.0, 25.0, 10000.0, 3000.0))
        // high-use projection beats Burning fast (which pace would say at u=95, w=80)
        // T = (3600 * 0.8) * 5/95 = 151.6s -> "2m"
        assertEquals("Full in ~2m", SessionPresentation.outlook(95.0, 80.0, 3600.0, 300.0))
    }

    @Test
    fun outlookFallsThroughWhenResetComesFirst() {
        // T = 2500s but reset in 2000s: projection impossible -> pace rules -> burning fast
        assertEquals("Burning fast", SessionPresentation.outlook(50.0, 25.0, 10000.0, 2000.0))
    }

    @Test
    fun outlookBurningFastBoundary() {
        // strict u > w + 12: exactly +12 is NOT fast
        assertEquals("On pace", SessionPresentation.outlook(62.0, 50.0, null, null))
        assertEquals("Burning fast", SessionPresentation.outlook(62.1, 50.0, null, null))
    }

    @Test
    fun outlookPlentyLeftBoundary() {
        // strict u < w - 10: exactly -10 is NOT plenty
        assertEquals("On pace", SessionPresentation.outlook(40.0, 50.0, null, null))
        assertEquals("Plenty left", SessionPresentation.outlook(39.9, 50.0, null, null))
    }

    @Test
    fun outlookOnPaceBetween() {
        assertEquals("On pace", SessionPresentation.outlook(55.0, 50.0, null, null))
        assertEquals("On pace", SessionPresentation.outlook(51.0, 50.0, null, null))
    }

    @Test
    fun outlookUnknownExpiredZeroElapsedWindowsSkipProjection() {
        // unknown window -> On pace path
        assertEquals("On pace", SessionPresentation.outlook(50.0, null, 18000.0, 1000.0))
        // zero elapsed: no projection (u >= 100 NOT "Full in now"), pace rules apply
        assertEquals("Burning fast", SessionPresentation.outlook(100.0, 0.0, 18000.0, 1000.0))
        // expired (w >= 100): no projection, pace rules apply
        assertEquals("Plenty left", SessionPresentation.outlook(50.0, 100.0, 18000.0, 1000.0))
        // unknown D/R: no projection, pace rules apply
        assertEquals("Burning fast", SessionPresentation.outlook(95.0, 80.0, null, 300.0))
        assertEquals("Burning fast", SessionPresentation.outlook(95.0, 80.0, 3600.0, null))
    }

    @Test
    fun redThresholdAtNinety() {
        assertEquals(true, SessionPresentation.isRed(90.0))
        assertEquals(true, SessionPresentation.isRed(127.5))
        assertEquals(false, SessionPresentation.isRed(89.9))
    }

    // ------------------------------------------------- G15 chips model

    @Test
    fun stateChipIsOneLabelWithG15Colours() {
        // Waiting keeps its word on the tile but the dot becomes the alert
        // glyph; Done keeps the dot + word chip (U2 unchanged look).
        val waiting = SessionPresentation.stateChip(SessionState.WAITING)
        assertEquals("Needs you", waiting.text)
        assertEquals(500, waiting.weight)
        assertEquals(0xFFFFFFFF.toInt(), waiting.color)
        assertEquals(StateIcon.NEEDS_YOU, waiting.icon)
        assertEquals("Needs you", waiting.desc)
        val done = SessionPresentation.stateChip(SessionState.DONE)
        assertEquals("Done", done.text)
        assertNull(done.icon)
        // Working/Background/Idle show the animated glyph ALONE (word in desc).
        assertEquals(
            listOf("", "", ""),
            listOf(
                SessionPresentation.stateChip(SessionState.WORKING),
                SessionPresentation.stateChip(SessionState.BACKGROUND),
                SessionPresentation.stateChip(SessionState.IDLE),
            ).map { it.text },
        )
        assertEquals(
            listOf(StateIcon.WORKING, StateIcon.BACKGROUND, StateIcon.IDLE),
            listOf(
                SessionPresentation.stateChip(SessionState.WORKING),
                SessionPresentation.stateChip(SessionState.BACKGROUND),
                SessionPresentation.stateChip(SessionState.IDLE),
            ).map { it.icon },
        )
        assertEquals(
            listOf("Working", "Background", "Idle"),
            listOf(
                SessionPresentation.stateChip(SessionState.WORKING),
                SessionPresentation.stateChip(SessionState.BACKGROUND),
                SessionPresentation.stateChip(SessionState.IDLE),
            ).map { it.desc },
        )
        assertEquals(
            listOf(0xFF7EE2A8.toInt(), 0xFF9CC2FF.toInt(), 0xFF98A1AC.toInt()),
            listOf(
                SessionPresentation.stateChip(SessionState.WORKING),
                SessionPresentation.stateChip(SessionState.BACKGROUND),
                SessionPresentation.stateChip(SessionState.IDLE),
            ).map { it.color },
        )
        assertEquals(
            listOf(400, 400, 400),
            listOf(
                SessionPresentation.stateChip(SessionState.WORKING),
                SessionPresentation.stateChip(SessionState.BACKGROUND),
                SessionPresentation.stateChip(SessionState.IDLE),
            ).map { it.weight },
        )
    }

    @Test
    fun projectTileChipsCountEachStateOnce() {
        val sessions = listOf(
            sess(SessionState.WAITING, opaqueId = "w"),
            sess(SessionState.WORKING, tool = "Bash", lastActivityAt = ts(1_000L), opaqueId = "k"),
            sess(SessionState.DONE, opaqueId = "d"),
            sess(SessionState.IDLE, lastActivityAt = ts(2_000L), opaqueId = "i"),
        )
        val model = SessionPresentation.gridModel(
            sessions, SessionPresentation.GridLevel.Projects, page = 0, nowMs = nowMs,
        )
        assertEquals(
            listOf("1", "1", "1 done", "1"),
            model.tiles[0].chips.map { it.text },
        )
        assertEquals(
            listOf(StateIcon.NEEDS_YOU, StateIcon.WORKING, null, StateIcon.IDLE),
            model.tiles[0].chips.map { it.icon },
        )
        assertEquals(
            listOf("1 needs you", "1 working", "1 done", "1 idle"),
            model.tiles[0].chips.map { it.desc },
        )
    }

    // ------------------------------------------------- G12/G13 pins

    @Test
    fun pinFirstIsStableAndUnpinRestoresTheUrgencyOrder() {
        val sessions = listOf(
            sess(SessionState.WORKING, tool = "Edit", lastActivityAt = ts(30_000L), opaqueId = "c-old").copy(project = "CleanTV"),
            sess(SessionState.WORKING, tool = "Bash", lastActivityAt = ts(1_000L), opaqueId = "a-new").copy(project = "Xperia"),
            sess(SessionState.WAITING, lastActivityAt = ts(60_000L), opaqueId = "b-wait").copy(project = "BedTime"),
            sess(SessionState.IDLE, lastActivityAt = ts(500L), opaqueId = "d-idle").copy(project = "DeskPet"),
        )
        val groups = SessionPresentation.groupProjects(SessionPresentation.sorted(sessions, nowMs))
        // unpinned: urgency/recency order
        assertEquals(listOf("BedTime", "Xperia", "CleanTV", "DeskPet"), groups.map { it.name })

        val pinned = SessionPresentation.pinFirst(groups, setOf("DeskPet", "CleanTV"))
        // pinned first, each half keeps the unpinned order (stable)
        assertEquals(listOf("CleanTV", "DeskPet", "BedTime", "Xperia"), pinned.map { it.name })

        // unpin restores the normal order
        assertEquals(
            listOf("BedTime", "Xperia", "CleanTV", "DeskPet"),
            SessionPresentation.pinFirst(groups, emptySet()).map { it.name },
        )
    }

    // ------------------------------------------------- G14 paging plan

    @Test
    fun pagingPlanSevenPlusPagerOverEight() {
        assertEquals(8, SessionPresentation.GRID_SLOTS)
        assertEquals(8, SessionPresentation.perPage(8))
        assertEquals(7, SessionPresentation.perPage(9))
        assertEquals(2, SessionPresentation.pageCount(9))
        assertEquals(1, SessionPresentation.pageCount(8))

        val plan = SessionPresentation.pagePlan(9, 0)
        assertEquals(7, plan.count)
        assertEquals("1/2", plan.pager!!.count)
        assertEquals("Previous page of sessions", plan.pager!!.prevLabel)

        val last = SessionPresentation.pagePlan(9, 1)
        assertEquals(2, last.count)
        assertEquals("2/2", last.pager!!.count)
        assertEquals("Next page of sessions", last.pager!!.nextLabel)
    }

    // ---------------------------------------------------- F2 ordering cache

    @Test
    fun orderingIsComputedOncePerDataChangeNotPerTick() {
        val cache = SessionPresentation.OrderingCache()
        val sessions = listOf(
            sess(SessionState.WORKING, opaqueId = "w", lastActivityAt = ts(5_000)),
            sess(SessionState.IDLE, opaqueId = "i", lastActivityAt = ts(120_000)),
        )
        val first = cache.update(sessions, nowMs)
        assertEquals("one pass over the data", 1, cache.computes)
        assertEquals(listOf("w", "i"), first.sorted.map { it.opaqueId })
        assertEquals(listOf("p"), first.groups.map { it.name })
        // Ticks: same data, later times, no effective-state transition — the
        // ordering/grouping pass is NOT repeated.
        cache.update(sessions, nowMs + 3_000)
        cache.update(sessions, nowMs + 9_000)
        assertEquals("ticks never recompute ordering/grouping", 1, cache.computes)
        // A data change pays exactly one more pass.
        cache.update(sessions + sess(SessionState.DONE, opaqueId = "d"), nowMs + 9_000)
        assertEquals(2, cache.computes)
        // And an effective-state transition (the WORKING lease expiring) is a
        // relevant change — one more pass, still not one per tick.
        cache.update(sessions, nowMs + 60_000)
        assertEquals(3, cache.computes)
    }
}
