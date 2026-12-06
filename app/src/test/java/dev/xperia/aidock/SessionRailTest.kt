package dev.xperia.aidock

import dev.xperia.aidock.data.BgAgent
import dev.xperia.aidock.data.BgInfo
import dev.xperia.aidock.data.BgKind
import dev.xperia.aidock.data.BgTask
import dev.xperia.aidock.data.OpenResult
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.data.openErrorResult
import dev.xperia.aidock.ui.END_DIALOG_BODY
import dev.xperia.aidock.ui.END_DIALOG_CANCEL
import dev.xperia.aidock.ui.END_DIALOG_CONFIRM
import dev.xperia.aidock.ui.EndDialog
import dev.xperia.aidock.ui.EndOutcome
import dev.xperia.aidock.ui.EndResult
import dev.xperia.aidock.ui.OFFLINE_PANEL_ALPHA
import dev.xperia.aidock.ui.OpenCallGate
import dev.xperia.aidock.ui.PROJECT_STAT_LABELS
import dev.xperia.aidock.ui.RAIL_ACCENT_HEIGHT_DP
import dev.xperia.aidock.ui.RAIL_EYEBROW_PROJECT
import dev.xperia.aidock.ui.RAIL_EYEBROW_SESSION
import dev.xperia.aidock.ui.RAIL_HEADER
import dev.xperia.aidock.ui.RAIL_PANEL_RADIUS_DP
import dev.xperia.aidock.ui.RAIL_PANEL_TOP_PADDING_DP
import dev.xperia.aidock.ui.RAIL_STAT_LABELS
import dev.xperia.aidock.ui.RailStatus
import dev.xperia.aidock.ui.RailTab
import dev.xperia.aidock.ui.RailTabState
import dev.xperia.aidock.ui.StatusSpan
import dev.xperia.aidock.ui.bgRows
import dev.xperia.aidock.ui.railTabs
import dev.xperia.aidock.ui.SessionPresentation
import dev.xperia.aidock.ui.StateIcon
import dev.xperia.aidock.ui.Theme
import dev.xperia.aidock.ui.endDialogSub
import dev.xperia.aidock.ui.endDialogTitle
import dev.xperia.aidock.ui.endOutcome
import dev.xperia.aidock.ui.endResultText
import dev.xperia.aidock.ui.endedText
import dev.xperia.aidock.ui.endingText
import dev.xperia.aidock.ui.openResultText
import dev.xperia.aidock.ui.panelRampColors
import dev.xperia.aidock.ui.projectPanel
import dev.xperia.aidock.ui.projectStatusPre
import dev.xperia.aidock.ui.projectStatusText
import dev.xperia.aidock.ui.railStats
import dev.xperia.aidock.ui.sessionChips
import dev.xperia.aidock.ui.railStatus
import dev.xperia.aidock.ui.railStatusText
import dev.xperia.aidock.ui.showingText
import dev.xperia.aidock.ui.statusSpanWriteNeeded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class SessionRailTest {

    // 2026-12-03T10:00:00Z; "09:30" started in UTC, "16:30" in Asia/Ho_Chi_Minh.
    private val nowMs = Instant.parse("2026-12-03T10:00:00Z").toEpochMilli()
    private val zone: ZoneId = ZoneOffset.UTC

    private fun sess(
        id: String = "s1",
        project: String = "Xperia",
        state: SessionState = SessionState.WORKING,
        model: String? = "claude-opus-5-5",
        tokens: Long? = 21_100_000L,
        title: String? = "Redesign the dock rail",
        lastActivityAt: String? = "2026-12-03T09:59:50Z",
        startedAt: String? = "2026-12-03T09:30:00Z",
        turnStartedAt: String? = "2026-12-03T09:55:00Z",
        contextUsed: Long? = 142_000L,
        contextSize: Long? = 1_000_000L,
        costUsd: Double? = 41.2,
        tool: String? = null,
        activity: String? = null,
    ) = Session(
        opaqueId = id,
        project = project,
        state = state,
        lastActivity = "",
        model = model,
        tokens = tokens,
        tool = tool,
        activity = activity,
        title = title,
        lastActivityAt = lastActivityAt,
        startedAt = startedAt,
        turnStartedAt = turnStartedAt,
        contextUsedTokens = contextUsed,
        contextSizeTokens = contextSize,
        costUsd = costUsd,
    )

    // ------------------------------------------------ C7 stat cells (2x3 grid)

    @Test
    fun statsCellOrderMatchesGrid() {
        val stats = railStats(SessionPresentation.sessionModel(sess(), nowMs, zone))
        assertEquals(RAIL_STAT_LABELS, stats.map { it.label })
        assertEquals(
            listOf("Model", "Started", "Turn", "Tokens", "Context", "Cost"),
            stats.map { it.label },
        )
    }

    @Test
    fun statsModelStripsClaudePrefix() {
        val m = SessionPresentation.sessionModel(sess(model = "claude-opus-5-5"), nowMs, zone)
        assertEquals("opus-5-5", railStats(m)[0].value)
        val sonnet = SessionPresentation.sessionModel(sess(model = "claude-sonnet-5-5"), nowMs, zone)
        assertEquals("sonnet-5-5", railStats(sonnet)[0].value)
    }

    @Test
    fun statsValuesFromSessionModel() {
        val stats = railStats(SessionPresentation.sessionModel(sess(), nowMs, zone))
        assertEquals("opus-5-5", stats[0].value)
        assertEquals("09:30", stats[1].value)
        assertEquals("5m 0s", stats[2].value)
        assertEquals("21.1M", stats[3].value)
        assertEquals("142k / 1M", stats[4].value)
        assertEquals("$41.20", stats[5].value)
    }

    @Test
    fun statsDashOnlyForNullWireValues() {
        val bare = sess(
            model = null,
            tokens = null,
            startedAt = null,
            turnStartedAt = null,
            contextUsed = null,
            contextSize = null,
            costUsd = null,
        )
        val stats = railStats(SessionPresentation.sessionModel(bare, nowMs, zone))
        for (cell in stats) assertEquals(cell.label, "—", cell.value)
    }

    @Test
    fun statsTurnDashWhenIdleOrDone() {
        val idle = sess(state = SessionState.IDLE, lastActivityAt = "2026-12-03T09:20:00Z")
        val stats = railStats(SessionPresentation.sessionModel(idle, nowMs, zone))
        assertEquals("—", stats[2].value)
    }

    // ------------------------------------------------------- header status

    @Test
    fun statusLineComposesProjectStateAgo() {
        val m = SessionPresentation.sessionModel(sess(), nowMs, zone)
        val r = railStatus(m)
        assertEquals("Xperia · Working · 10s ago", railStatusText(r))
        assertEquals(0xFFECEEF1.toInt(), r.labelColor) // working = text colour
        assertEquals("Working", r.label)
        assertEquals("10s ago", r.agoText)
    }

    @Test
    fun statusLineUsesProjectFolderAndWeakState() {
        val done = sess(project = "C:/work/sample", state = SessionState.DONE)
        val r = railStatus(SessionPresentation.sessionModel(done, nowMs, zone))
        assertEquals("sample · Done · 10s ago", railStatusText(r))
        assertEquals(0xFF9AA3AE.toInt(), r.labelColor) // done = text-2
    }

    // ------------------------------------------------ G8 project panel (rail)

    @Test
    fun projectPanelSumsTokensAndCostOverSessions() {
        val sessions = listOf(
            sess(id = "a", tokens = 21_100_000L, costUsd = 41.2),
            sess(id = "b", tokens = 1_600_000L, costUsd = 3.1),
        )
        val p = projectPanel("Xperia", sessions, nowMs, zone)!!
        assertEquals(PROJECT_STAT_LABELS, p.stats.map { it.label })
        assertEquals(
            listOf("Sessions", "Last active", "Tokens", "Cost", "Model", "Started"),
            p.stats.map { it.label },
        )
        assertEquals("22.7M", p.stats[2].value)
        assertEquals("$44.30", p.stats[3].value)
    }

    @Test
    fun projectPanelSumsDashOnlyWhenNothingIsKnown() {
        val sessions = listOf(
            sess(id = "a", tokens = null, costUsd = null),
            sess(id = "b", tokens = null, costUsd = null),
        )
        val p = projectPanel("Xperia", sessions, nowMs, zone)!!
        assertEquals("—", p.stats[2].value)
        assertEquals("—", p.stats[3].value)
    }

    @Test
    fun projectStatusDropsCountWhenSingleSession() {
        val one = listOf(sess(id = "a"))
        val p1 = projectPanel("Xperia", one, nowMs, zone)!!
        assertEquals("", projectStatusPre(p1.status))
        assertEquals("Working · 10s ago", projectStatusText(p1.status))

        val two = listOf(sess(id = "a"), sess(id = "b", lastActivityAt = "2026-12-03T09:59:40Z"))
        val p2 = projectPanel("Xperia", two, nowMs, zone)!!
        assertEquals("2 sessions · ", projectStatusPre(p2.status))
        assertEquals("2 sessions · Working · 10s ago", projectStatusText(p2.status))
    }

    @Test
    fun projectPanelActivityTitlePrefixedUnlessSingleSession() {
        val multi = listOf(
            sess(
                id = "a",
                title = "Redesign the dock rail",
                activity = "Bash: gradlew assembleDebug",
            ),
            sess(id = "b", title = "Fix Clawd tile clipping", lastActivityAt = "2026-12-03T09:59:40Z"),
        )
        assertEquals(
            "Redesign the dock rail: Bash: gradlew assembleDebug",
            projectPanel("Xperia", multi, nowMs, zone)!!.activity,
        )
        val single = listOf(sess(id = "a", activity = "Edit: SessionGridView.kt"))
        assertEquals(
            "Edit: SessionGridView.kt",
            projectPanel("Xperia", single, nowMs, zone)!!.activity,
        )
    }

    @Test
    fun projectPanelStartedIsEarliestAndTopSessionDrivesTheRest() {
        val sessions = listOf(
            sess(
                id = "a",
                model = "claude-opus-5-5",
                startedAt = "2026-12-03T09:30:00Z",
                lastActivityAt = "2026-12-03T09:59:50Z",
            ),
            sess(
                id = "b",
                model = "claude-sonnet-5-5",
                startedAt = "2026-12-02T18:05:00Z",
                lastActivityAt = "2026-12-03T09:59:40Z",
            ),
        )
        val p = projectPanel("Xperia", sessions, nowMs, zone)!!
        assertEquals("18:05", p.stats[5].value) // earliest start (Dec 2)
        assertEquals("opus-5-5", p.stats[4].value) // top session's model
        assertEquals("10s ago", p.stats[1].value) // top session's ago
        assertEquals("", p.stats[0].value) // Sessions renders chips, not text
        // U2: icon + COUNT ("2"), TalkBack keeps "2 working"
        assertEquals(listOf("2"), p.stats[0].chips.map { it.text })
        assertEquals(listOf("2 working"), p.stats[0].chips.map { it.desc })
        assertEquals("a", p.topSessionId) // "Show on PC" opens the top session
    }

    @Test
    fun projectPanelStatusIsTopSessionState() {
        val sessions = listOf(
            sess(id = "a", state = SessionState.WAITING, lastActivityAt = "2026-12-03T09:59:50Z"),
            sess(id = "b", state = SessionState.IDLE, lastActivityAt = "2026-12-03T09:59:40Z"),
        )
        val p = projectPanel("Xperia", sessions, nowMs, zone)!!
        assertEquals("Needs you", p.status.label)
        assertEquals(0xFFECEEF1.toInt(), p.status.labelColor)
        assertEquals("2 sessions · Needs you · 10s ago", projectStatusText(p.status))
    }

    @Test
    fun projectPanelEmptyIsNull() {
        assertNull(projectPanel("Xperia", emptyList(), nowMs, zone))
    }

    // ----------------------------------------------------- G8 end dialog

    @Test
    fun endDialogOpensOnEndTap() {
        val d = EndDialog()
        assertFalse(d.isOpen())
        d.onEndTap("s1")
        assertTrue(d.isOpen())
        assertEquals("s1", d.target())
    }

    @Test
    fun endDialogCancelsOnOutsideTapAndSystemBack() {
        // one onCancel covers the dim-layer tap and system back: no end call
        val d = EndDialog()
        d.onEndTap("s1")
        d.onCancel()
        assertFalse(d.isOpen())
        assertNull(d.onConfirm())
    }

    @Test
    fun endDialogConfirmDispatchesOnceThenCloses() {
        val d = EndDialog()
        d.onEndTap("s1")
        assertEquals("s1", d.onConfirm())
        assertFalse(d.isOpen())
        assertNull("no second dispatch", d.onConfirm())
    }

    @Test
    fun endDialogSurvivesRebindOfSameSessionOnly() {
        val d = EndDialog()
        d.onEndTap("s1")
        d.onBind("s1") // 1 s rebind tick keeps the dialog open
        assertTrue(d.isOpen())
        d.onBind("s2") // selection moved away closes it
        assertFalse(d.isOpen())
    }

    @Test
    fun endDialogTextsArePrototypeWording() {
        assertEquals("End this session on DESK-PC?", endDialogTitle(null))
        assertEquals("End this session on DESK-PC?", endDialogTitle("  "))
        assertEquals("End this session on STUDIO-PC?", endDialogTitle("STUDIO-PC"))
        assertEquals(
            "Redesign the dock rail · Xperia",
            endDialogSub("Redesign the dock rail", "Xperia"),
        )
        assertEquals("Cancel", END_DIALOG_CANCEL)
        assertEquals("End session", END_DIALOG_CONFIRM)
        assertEquals(
            "Claude Code stops for this session and it leaves the list. Unsaved work in the session is lost.",
            END_DIALOG_BODY,
        )
    }

    // --------------------------------------------- end-success selection move

    @Test
    fun endSuccessMovesSelectionToNextInSortOrder() {
        val sessions = listOf(
            sess(id = "a", lastActivityAt = "2026-12-03T09:59:50Z"),
            sess(id = "b", lastActivityAt = "2026-12-03T09:59:40Z"),
            sess(id = "c", lastActivityAt = "2026-12-03T09:59:30Z"),
        )
        val out = endOutcome(sessions, "b", nowMs)
        assertEquals("c", out.selectedId)
        assertFalse(out.projectEmptied)
    }

    @Test
    fun endSuccessLastTileSelectsPrevious() {
        val sessions = listOf(
            sess(id = "a", lastActivityAt = "2026-12-03T09:59:50Z"),
            sess(id = "b", lastActivityAt = "2026-12-03T09:59:40Z"),
            sess(id = "c", lastActivityAt = "2026-12-03T09:59:30Z"),
        )
        assertEquals("b", endOutcome(sessions, "c", nowMs).selectedId)
    }

    @Test
    fun endSuccessSelectsNextWithinTheSameProject() {
        val sessions = listOf(
            sess(id = "a", project = "Xperia", lastActivityAt = "2026-12-03T09:59:50Z"),
            sess(id = "b", project = "DeskPet", lastActivityAt = "2026-12-03T09:59:40Z"),
            sess(id = "c", project = "DeskPet", lastActivityAt = "2026-12-03T09:59:30Z"),
        )
        // ending b (DeskPet) lands on c, never on a foreign project's session
        assertEquals("c", endOutcome(sessions, "b", nowMs).selectedId)
    }

    @Test
    fun endSuccessLastSessionOfProjectEmptiesProject() {
        val sessions = listOf(
            sess(id = "a", project = "Xperia"),
            sess(id = "b", project = "DeskPet", lastActivityAt = "2026-12-03T09:59:40Z"),
            sess(id = "c", project = "DeskPet", lastActivityAt = "2026-12-03T09:59:30Z"),
        )
        val out = endOutcome(sessions, "a", nowMs)
        assertTrue(out.projectEmptied)
        assertNull("empty project returns home, no session to select", out.selectedId)
        assertFalse(endOutcome(sessions, "b", nowMs).projectEmptied)
    }

    @Test
    fun endSuccessLastSessionOverallSelectsNothing() {
        val out = endOutcome(listOf(sess(id = "a")), "a", nowMs)
        assertEquals(EndOutcome(null, true), out)
    }

    @Test
    fun emptyProjectAfterEndReturnsToProjectsHome() {
        val sessions = listOf(sess(id = "a", project = "Xperia"))
        val st = SessionPresentation.GridState()
        st.openProject("Xperia")
        val out = endOutcome(sessions, "a", nowMs)
        if (out.projectEmptied) st.back()
        assertEquals(SessionPresentation.GridLevel.Projects, st.level)
    }

    @Test
    fun failedEndKeepsStateAndToastsTheReason() {
        // failure = no EndOutcome at all (the selection stays put); the toast
        // carries the wire message, else the mapped reason sentence (F5)
        assertEquals(
            "Not authorized",
            endResultText("Xperia", "Redesign the dock rail", null, EndResult.Failed("Not authorized")),
        )
        assertEquals(
            "Can't end desktop-app sessions from the dock.",
            endResultText(
                "Xperia",
                "Redesign the dock rail",
                null,
                EndResult.NotEnded("desktop_app_session", "Can't end desktop-app sessions from the dock."),
            ),
        )
    }

    // -------------------------------------------------------- open-call gate

    @Test
    fun openGatePendingBlocksRedispatch() {
        val gate = OpenCallGate()
        gate.bind("a")
        val first = gate.begin("a", offline = false)
        assertNotEquals(0, first)
        assertEquals(0, gate.begin("a", offline = false))
        assertTrue(gate.end(first, "a"))
        val second = gate.begin("a", offline = false)
        assertNotEquals(0, second)
        assertNotEquals(first, second)
    }

    @Test
    fun openGateObsoleteCallbackSuppressed() {
        val gate = OpenCallGate()
        gate.bind("a")
        val ticket = gate.begin("a", offline = false)
        gate.bind("b")
        assertFalse(gate.end(ticket, "a"))
        assertTrue(gate.begin("b", offline = false) != 0)
    }

    @Test
    fun openGateOfflineDisables() {
        val gate = OpenCallGate()
        gate.bind("a")
        assertEquals(0, gate.begin("a", offline = true))
        val after = gate.begin("a", offline = false)
        assertNotEquals(0, after)
    }

    @Test
    fun openGateDeliversOnceOnly() {
        val gate = OpenCallGate()
        gate.bind("a")
        val ticket = gate.begin("a", offline = false)
        assertTrue(gate.end(ticket, "a"))
        assertFalse(gate.end(ticket, "a"))
    }

    // ------------------------------------------------------ toast texts

    @Test
    fun toastShowingTextPrototypeWording() {
        assertEquals(
            "Showing Xperia · Redesign the dock rail on DESK-PC",
            showingText("Xperia", "Redesign the dock rail", "DESK-PC"),
        )
        assertEquals(
            "Showing Xperia · Redesign the dock rail on DESK-PC",
            showingText("Xperia", "Redesign the dock rail", null),
        )
        assertEquals(
            "Showing Xperia · Redesign the dock rail on STUDIO-PC",
            showingText("Xperia", "Redesign the dock rail", "STUDIO-PC"),
        )
    }

    @Test
    fun toastEndingAndEndedTexts() {
        assertEquals(
            "Ending Xperia · Redesign the dock rail on DESK-PC",
            endingText("Xperia", "Redesign the dock rail", null),
        )
        assertEquals(
            "Ended Xperia · Redesign the dock rail on DESK-PC",
            endedText("Xperia", "Redesign the dock rail", null),
        )
    }

    @Test
    fun toastEndResultTexts() {
        assertEquals(
            "Ended Xperia · Redesign the dock rail on DESK-PC",
            endResultText("Xperia", "Redesign the dock rail", null, EndResult.Ended("Xperia")),
        )
        assertEquals(
            "Can't end desktop-app sessions from the dock.",
            endResultText(
                "Xperia",
                "Redesign the dock rail",
                null,
                EndResult.NotEnded("desktop_app_session", "Can't end desktop-app sessions from the dock."),
            ),
        )
        assertEquals(
            "Can't focus this kind of window",
            endResultText(
                "Xperia", "Redesign the dock rail", null, EndResult.NotEnded("host_process", null),
            ),
        )
        assertEquals(
            "Couldn't end Xperia on the PC",
            endResultText(
                "Xperia", "Redesign the dock rail", null, EndResult.NotEnded(null, " "),
            ),
        )
        assertEquals(
            "Not authorized",
            endResultText(
                "Xperia", "Redesign the dock rail", null, EndResult.Failed("Not authorized"),
            ),
        )
    }

    @Test
    fun toastResultTexts() {
        assertEquals(
            "Opened in explorer.exe",
            openResultText("Xperia", OpenResult.Focused("explorer.exe")),
        )
        assertEquals("Opened", openResultText("Xperia", OpenResult.Focused(null)))
        assertEquals(
            "Couldn't find Xperia's window on the PC",
            openResultText("Xperia", OpenResult.NotFocused("no_process")),
        )
        assertEquals(
            "That session has ended",
            openResultText("Xperia", OpenResult.NotFocused("session_gone")),
        )
        assertEquals("Not authorized", openResultText("Xperia", OpenResult.Failed("Not authorized")))
        assertEquals(
            "Couldn't reach the PC",
            openResultText("Xperia", OpenResult.Failed("Couldn't reach the PC")),
        )
    }

    // --------------------------------------------------- F5 reason mapping

    @Test
    fun openResultTextMapsEveryReasonCode() {
        assertEquals(
            "Couldn't find Xperia's window on the PC",
            openResultText("Xperia", OpenResult.NotFocused("window_gone")),
        )
        assertEquals(
            "Couldn't find Xperia's window on the PC",
            openResultText("Xperia", OpenResult.NotFocused("no_process")),
        )
        assertEquals(
            "Several windows match - open it on the PC",
            openResultText("Xperia", OpenResult.NotFocused("ambiguous_window")),
        )
        assertEquals(
            "Windows blocked bringing the window forward",
            openResultText("Xperia", OpenResult.NotFocused("foreground_denied")),
        )
        assertEquals(
            "That session has ended",
            openResultText("Xperia", OpenResult.NotFocused("session_gone")),
        )
        assertEquals(
            "The PC took too long to answer",
            openResultText("Xperia", OpenResult.NotFocused("timeout")),
        )
        assertEquals(
            "Can't focus this kind of window",
            openResultText("Xperia", OpenResult.NotFocused("host_process")),
        )
        assertEquals(
            "Couldn't open Xperia on the PC",
            openResultText("Xperia", OpenResult.NotFocused("mystery_code")),
        )
        assertEquals(
            "Couldn't open Xperia on the PC",
            openResultText("Xperia", OpenResult.NotFocused(null)),
        )
    }

    @Test
    fun endResultTextPrefersMessageThenMapsReason() {
        // the wire message sentence wins over any mapped reason
        assertEquals(
            "The window is gone already.",
            endResultText(
                "Xperia", "Redesign the dock rail", null,
                EndResult.NotEnded("window_gone", "The window is gone already."),
            ),
        )
        // desktop_app_session fallback when the message is blank
        assertEquals(
            "Can't end desktop-app sessions from the dock.",
            endResultText(
                "Xperia", "Redesign the dock rail", null,
                EndResult.NotEnded("desktop_app_session", null),
            ),
        )
        // mapped sentences are shared with the open path
        assertEquals(
            "That session has ended",
            endResultText(
                "Xperia", "Redesign the dock rail", null, EndResult.NotEnded("session_gone", " "),
            ),
        )
        assertEquals(
            "The PC took too long to answer",
            endResultText(
                "Xperia", "Redesign the dock rail", null, EndResult.NotEnded("timeout", null),
            ),
        )
        // unknown/blank reason never renders raw
        assertEquals(
            "Couldn't end Xperia on the PC",
            endResultText(
                "Xperia", "Redesign the dock rail", null, EndResult.NotEnded("mystery", null),
            ),
        )
        assertEquals(
            "Couldn't end Xperia on the PC",
            endResultText(
                "Xperia", "Redesign the dock rail", null, EndResult.NotEnded(null, null),
            ),
        )
    }

    @Test
    fun openErrorBodyParsesAgentFailureBodies() {
        // 409 window reasons
        assertEquals(
            OpenResult.NotFocused("ambiguous_window"),
            openErrorResult(409, """{"focused":false,"reason":"ambiguous_window"}"""),
        )
        assertEquals(
            OpenResult.NotFocused("host_process"),
            openErrorResult(409, """{"focused":false,"reason":"host_process"}"""),
        )
        // 503 timeout
        assertEquals(
            OpenResult.NotFocused("timeout"),
            openErrorResult(503, """{"focused":false,"reason":"timeout"}"""),
        )
        // 404 session_gone
        assertEquals(
            OpenResult.NotFocused("session_gone"),
            openErrorResult(404, """{"focused":false,"reason":"session_gone"}"""),
        )
        // unparseable / missing reason -> PC error (code), never a raw code
        assertEquals(OpenResult.Failed("PC error (500)"), openErrorResult(500, "not json"))
        assertEquals(
            OpenResult.Failed("PC error (503)"),
            openErrorResult(503, """{"focused":false}"""),
        )
        assertEquals(
            OpenResult.Failed("PC error (500)"),
            openErrorResult(500, """{"focused":true}"""),
        )
    }

    @Test
    fun failedTextsNeverShowRawCodes() {
        assertEquals(
            "PC error (500)",
            openResultText("Xperia", OpenResult.Failed("HTTP 500")),
        )
        assertEquals(
            "PC error (500)",
            endResultText("Xperia", "Redesign the dock rail", null, EndResult.Failed("HTTP 500")),
        )
        assertEquals(
            "Not authorized",
            endResultText("Xperia", "Redesign the dock rail", null, EndResult.Failed("Not authorized")),
        )
        assertEquals(
            "Couldn't reach the PC",
            endResultText(
                "Xperia", "Redesign the dock rail", null, EndResult.Failed("Couldn't reach the PC"),
            ),
        )
    }

    // --------------------------------------- G9 panel header + G12/G15 chips

    @Test
    fun panelHeaderHasNoClawdAndTitleClampsToTwoLines() {
        assertFalse("G9: no Clawd in the panel header", RAIL_HEADER.hasClawd)
        assertEquals(2, RAIL_HEADER.titleMaxLines)
        assertEquals(17f, RAIL_HEADER.titleSp, 0f) // G26: 17 sp (was 15)
        assertEquals(1.2f, RAIL_HEADER.titleLineHeight, 0f)
        assertEquals(11f, RAIL_HEADER.statusSp, 0f)
    }

    @Test
    fun statusLineDropsPreForSingleSessionProject() {
        val r = RailStatus("", "Working", 0xFFECEEF1.toInt(), "just now")
        assertEquals("Working · just now", railStatusText(r))
    }

    @Test
    fun sessionsChipsOrderColoursAndWeights() {
        val sessions = listOf(
            sess(id = "w", state = SessionState.WAITING, lastActivityAt = "2026-12-03T09:59:50Z"),
            sess(id = "k", state = SessionState.WORKING, lastActivityAt = "2026-12-03T09:59:40Z"),
            sess(id = "d", state = SessionState.DONE, lastActivityAt = "2026-12-03T09:59:30Z"),
            sess(id = "i", state = SessionState.IDLE, lastActivityAt = "2026-12-03T09:20:00Z"),
        )
        val chips = sessionChips(sessions, nowMs)
        // U2: icon + COUNT for needs-you/working/idle; done keeps dot + word
        assertEquals(listOf("1", "1", "1 done", "1"), chips.map { it.text })
        assertEquals(
            listOf("1 needs you", "1 working", "1 done", "1 idle"),
            chips.map { it.desc },
        )
        assertEquals(
            listOf(StateIcon.NEEDS_YOU, StateIcon.WORKING, null, StateIcon.IDLE),
            chips.map { it.icon },
        )
        assertEquals(listOf(500, 400, 400, 400), chips.map { it.weight })
        assertEquals(0xFFFFFFFF.toInt(), chips[0].color)
        assertEquals(0xFF7EE2A8.toInt(), chips[1].color)
        assertEquals(0xFFC9CED4.toInt(), chips[2].color)
        assertEquals(0xFF98A1AC.toInt(), chips[3].color)
    }

    @Test
    fun sessionsRowRendersChipsNotText() {
        val sessions = listOf(
            sess(id = "a"),
            sess(id = "b", state = SessionState.IDLE, lastActivityAt = "2026-12-03T09:20:00Z"),
        )
        val row = projectPanel("Xperia", sessions, nowMs, zone)!!.stats[0]
        assertEquals("Sessions", row.label)
        assertEquals("", row.value) // the cell renders chips, not the summary text
        assertEquals(listOf("1", "1"), row.chips.map { it.text })
        assertEquals(listOf("1 working", "1 idle"), row.chips.map { it.desc })
    }

    // ----------------------------------------------------- G27 tab strip

    @Test
    fun tabStripLabelsPillsCountsAndAria() {
        val m = railTabs(RailTab.DETAILS, agentsCount = 2, tasksCount = 0)
        assertEquals(listOf("Details", "Agents", "Tasks"), m.tabs.map { it.label })
        assertNull(m.tab(RailTab.DETAILS).pillText) // Details never carries a pill
        assertEquals("2", m.tab(RailTab.AGENTS).pillText)
        assertNull(m.tab(RailTab.TASKS).pillText) // zero count: no pill
        assertEquals(2, m.tab(RailTab.AGENTS).count)
        assertTrue(m.tab(RailTab.DETAILS).selected)
        assertFalse(m.tab(RailTab.AGENTS).selected)
        assertTrue(m.tab(RailTab.AGENTS).enabled)
        assertFalse(m.tab(RailTab.TASKS).enabled) // zero count: disabled
        assertEquals("Subagents: 2 running", m.tab(RailTab.AGENTS).contentDescription)
        assertEquals("Background tasks: 0 running (disabled)", m.tab(RailTab.TASKS).contentDescription)
    }

    @Test
    fun tabStateLivesAcrossRebindsOfTheSamePanel() {
        val st = RailTabState()
        assertEquals(RailTab.DETAILS, st.bind("session:a", 2, 1))
        assertEquals(RailTab.AGENTS, st.tap(RailTab.AGENTS, 2, 1))
        // the 1 Hz rebinds keep the open tab
        repeat(3) { assertEquals(RailTab.AGENTS, st.bind("session:a", 2, 1)) }
    }

    @Test
    fun tabStateDisabledTapNeverSwitches() {
        val st = RailTabState()
        st.bind("session:a", 2, 1)
        assertEquals(RailTab.DETAILS, st.tap(RailTab.TASKS, 2, 0))
        assertEquals(RailTab.DETAILS, st.tap(RailTab.AGENTS, 0, 0))
        // a real tap still works
        assertEquals(RailTab.TASKS, st.tap(RailTab.TASKS, 2, 1))
    }

    @Test
    fun tabStateFallsBackToDetailsWhenCountDropsOrPanelChanges() {
        val st = RailTabState()
        st.bind("session:a", 2, 2)
        assertEquals(RailTab.TASKS, st.tap(RailTab.TASKS, 2, 2))
        // the open tab's count drops to 0 -> Details
        assertEquals(RailTab.DETAILS, st.bind("session:a", 2, 0))
        // a different panel (project vs session, or another selection) -> Details
        st.bind("session:a", 2, 2)
        assertEquals(RailTab.AGENTS, st.tap(RailTab.AGENTS, 2, 2))
        assertEquals(RailTab.DETAILS, st.bind("project:Xperia", 5, 5))
    }

    // ------------------------------------------------- G27 Agents/Tasks rows

    private fun bgSess(
        id: String,
        title: String = "Redesign the dock rail",
        tasks: List<BgTask> = emptyList(),
        agents: List<BgAgent> = emptyList(),
        observedAtMs: Long? = nowMs,
    ) = sess(id = id, title = title, state = SessionState.BACKGROUND).copy(
        bg = BgInfo(tasks, agents, observedAtMs),
    )

    @Test
    fun bgRowsTimeWording() {
        val s = bgSess(
            "s",
            tasks = listOf(
                BgTask("long build", BgKind.SHELL, 7320),
                BgTask("gradlew assembleDebug", BgKind.SHELL, 72),
                BgTask("quick", BgKind.SHELL, 40),
                BgTask("round-4d build watch", BgKind.MONITOR, 10, 27 * 60L),
            ),
        )
        val rows = bgRows(listOf(s), agents = false, nowMs = nowMs)
        assertEquals(listOf("2h 02m", "1m 12s", "40s", "stops in 27m"), rows.rows.map { it.timeText })
        // shells time in the brighter grey, monitors say "stops in" muted
        assertEquals(Theme.TEXT_X, rows.rows[0].timeColor)
        assertEquals(Theme.TEXT2, rows.rows[3].timeColor)
        assertEquals(4, rows.total)
        assertNull(rows.overflow)
    }

    @Test
    fun bgRowsTickLocallyFromTheWireAnchor() {
        // 40 s elapsed at publish, 5 s ago -> 45 s now
        val shell = bgSess("s", tasks = listOf(BgTask("t", BgKind.SHELL, 40)), observedAtMs = nowMs - 5_000L)
        assertEquals("45s", bgRows(listOf(shell), agents = false, nowMs = nowMs).rows[0].timeText)
        // expiry ticks down too (and an expired monitor clamps at "stops in 0m")
        val live = bgSess(
            "s",
            tasks = listOf(BgTask("m", BgKind.MONITOR, 0, 120)),
            observedAtMs = nowMs - 61_000L,
        )
        assertEquals("stops in 0m", bgRows(listOf(live), agents = false, nowMs = nowMs).rows[0].timeText)
        val over = bgSess(
            "s",
            tasks = listOf(BgTask("m", BgKind.MONITOR, 0, 10)),
            observedAtMs = nowMs - 30_000L,
        )
        assertEquals("stops in 0m", bgRows(listOf(over), agents = false, nowMs = nowMs).rows[0].timeText)
    }

    @Test
    fun bgRowsTitlePrefixOnlyAcrossSessions() {
        val a = bgSess(
            "a",
            title = "Redesign the dock rail",
            agents = listOf(BgAgent("map the rail layout code", "haiku-5-5", 30)),
        )
        val b = bgSess(
            "b",
            title = "Fix Clawd tile clipping",
            tasks = listOf(BgTask("gradlew assembleDebug", BgKind.SHELL, 72)),
        )
        // one panel over two sessions -> "<session title>: " on every row
        assertEquals(
            listOf("Redesign the dock rail: map the rail layout code"),
            bgRows(listOf(a, b), agents = true, nowMs = nowMs).rows.map { it.title },
        )
        assertEquals(
            listOf("Fix Clawd tile clipping: gradlew assembleDebug"),
            bgRows(listOf(a, b), agents = false, nowMs = nowMs).rows.map { it.title },
        )
        // the session panel shows its own rows unprefixed
        assertEquals(
            listOf("map the rail layout code"),
            bgRows(listOf(a), agents = true, nowMs = nowMs).rows.map { it.title },
        )
        assertEquals("haiku-5-5", bgRows(listOf(a), agents = true, nowMs = nowMs).rows[0].model)
    }

    @Test
    fun bgRowsOverflowBeyondFour() {
        val many = (1..6).map { BgTask("t$it", BgKind.SHELL, it * 10L) }
        val rows = bgRows(listOf(bgSess("s", tasks = many)), agents = false, nowMs = nowMs)
        assertEquals(4, rows.rows.size)
        assertEquals(6, rows.total)
        assertEquals("+2 more running", rows.overflow)
        assertEquals(listOf("10s", "20s", "30s", "40s"), rows.rows.map { it.timeText })
    }

    @Test
    fun projectPanelCarriesBgRowsForEverySession() {
        val a = bgSess("a", agents = listOf(BgAgent("map the rail layout code", "haiku-5-5", 30)))
        val b = bgSess(
            "b",
            title = "Fix Clawd tile clipping",
            tasks = listOf(BgTask("round-4d build watch", BgKind.MONITOR, 5, 27 * 60L)),
        )
        val p = projectPanel("Xperia", listOf(a, b), nowMs, zone)!!
        assertEquals(listOf("Redesign the dock rail: map the rail layout code"), p.agents.rows.map { it.title })
        assertEquals(listOf("Fix Clawd tile clipping: round-4d build watch"), p.tasks.rows.map { it.title })
        assertEquals("stops in 27m", p.tasks.rows[0].timeText)
        assertEquals(1, p.agents.total)
        assertEquals(1, p.tasks.total)
    }

    @Test
    fun sessionsChipsIncludeBackgroundBetweenWorkingAndDone() {
        val sessions = listOf(
            sess(id = "w", state = SessionState.WAITING, lastActivityAt = "2026-12-03T09:59:50Z"),
            sess(id = "k", state = SessionState.WORKING, lastActivityAt = "2026-12-03T09:59:40Z"),
            sess(id = "b", state = SessionState.BACKGROUND, lastActivityAt = "2026-12-03T09:59:30Z"),
            sess(id = "d", state = SessionState.DONE, lastActivityAt = "2026-12-03T09:59:20Z"),
            sess(id = "i", state = SessionState.IDLE, lastActivityAt = "2026-12-03T09:20:00Z"),
        )
        val chips = sessionChips(sessions, nowMs)
        assertEquals(
            listOf("1", "1", "1", "1 done", "1"),
            chips.map { it.text },
        )
        assertEquals(
            listOf("1 needs you", "1 working", "1 background", "1 done", "1 idle"),
            chips.map { it.desc },
        )
        assertEquals(StateIcon.BACKGROUND, chips[2].icon)
        assertEquals(0xFF9CC2FF.toInt(), chips[2].color)
        assertEquals(400, chips[2].weight)
    }

    @Test
    fun sessionsNeedsYouChipIsBareCountSoItNeverTruncates() {
        // The old "1 needs you" text ellipsized to "● 1 ne…" at 1920x1080;
        // the chip shows the glyph + bare count and the words live in desc.
        val sessions = List(3) { sess(id = "w$it", state = SessionState.WAITING) }
        val chip = sessionChips(sessions, nowMs).single()
        assertEquals("3", chip.text)
        assertTrue("text must be digits only, was \"${chip.text}\"", chip.text.all { it.isDigit() })
        assertEquals("3 needs you", chip.desc)
        assertEquals(StateIcon.NEEDS_YOU, chip.icon)
        assertEquals(500, chip.weight)
        assertEquals(0xFFFFFFFF.toInt(), chip.color)
    }

    // ------------------------------------------------ G26 panel look (v46)

    @Test
    fun panelGradientRampHasV46Stops() {
        val c = panelRampColors() // 101 samples: mid stop lands on index 34
        assertEquals(101, c.size)
        assertEquals(0xFF241A16.toInt(), c[0]) // top
        assertEquals(0xFF15110F.toInt(), c[34]) // the 34% stop exactly
        assertEquals(0xFF0E0F11.toInt(), c[100]) // bottom
    }

    @Test
    fun panelEyebrowPerLevel() {
        assertEquals("PROJECT", RAIL_EYEBROW_PROJECT) // bindProject
        assertEquals("SESSION", RAIL_EYEBROW_SESSION) // bindSession
    }

    @Test
    fun panelChromeIsV46() {
        assertEquals(8, RAIL_PANEL_RADIUS_DP) // tiles keep 6
        assertEquals(2, RAIL_ACCENT_HEIGHT_DP)
        assertEquals(0xFFD97757.toInt(), Theme.ORANGE) // accent bar + eyebrow
        assertEquals(12, RAIL_PANEL_TOP_PADDING_DP) // eyebrow clears the accent
        assertEquals(0.6f, OFFLINE_PANEL_ALPHA, 0f) // dims like the tiles
    }

    @Test
    fun panelRulesAreWarm() {
        assertEquals(0xFF3A2A24.toInt(), Theme.PANEL_BORDER)
        assertEquals(0xFF33261F.toInt(), Theme.PANEL_TOP_RULE) // stats top rule
        assertEquals(0xFF221C19.toInt(), Theme.PANEL_ROW_DIVIDER) // row dividers
    }

    // ------------------------------------------- F7 styled status write gate

    @Test
    fun statusLabelUpdatesOnColourChangeButNotWhenUnchanged() {
        val s = StatusSpan("Working · 12s ago", Theme.TEXT)
        assertFalse("identical text AND colour write nothing", statusSpanWriteNeeded(s, s))
        assertTrue(
            "the same text with a new colour must still update",
            statusSpanWriteNeeded(s, s.copy(color = Theme.TEXT2)),
        )
        assertTrue(
            "a new ago text updates",
            statusSpanWriteNeeded(s, s.copy(text = "Working · 13s ago")),
        )
    }
}
