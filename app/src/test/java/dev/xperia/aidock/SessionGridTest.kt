package dev.xperia.aidock

import dev.xperia.aidock.data.ProjectPins
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.ui.SessionPresentation
import dev.xperia.aidock.ui.SessionPresentation.GridLevel
import dev.xperia.aidock.ui.SessionPresentation.Slot
import dev.xperia.aidock.ui.StateIcon
import dev.xperia.aidock.ui.Theme
import dev.xperia.aidock.ui.TileGeometry
import dev.xperia.aidock.ui.dirtySlots
import dev.xperia.aidock.ui.HEADER_GRID_GAP_DP
import dev.xperia.aidock.ui.HEADER_ROW_HEIGHT_DP
import dev.xperia.aidock.ui.gridTopInsetDp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SessionGridTest {

    private val nowMs = 1_800_000_000_000L

    private fun ts(deltaMs: Long): String = Instant.ofEpochMilli(nowMs - deltaMs).toString()

    private fun sess(
        opaqueId: String,
        project: String = "p",
        state: SessionState = SessionState.IDLE,
        tool: String? = null,
        activity: String? = null,
        title: String? = null,
        startedAt: String? = null,
        lastActivityAt: String? = ts(0),
    ) = Session(
        opaqueId = opaqueId,
        project = project,
        state = state,
        lastActivity = "",
        model = null,
        tokens = null,
        tool = tool,
        activity = activity,
        title = title,
        lastActivityAt = lastActivityAt,
        startedAt = startedAt,
    )

    // ------------------------------------------------------- 2x4 grid geometry

    @Test
    fun gridIsTwoColumnsByFourRowsAtBothLevels() {
        assertEquals(2, TileGeometry.COLS)
        assertEquals(4, TileGeometry.ROWS)
        assertEquals(8, TileGeometry.GRID_SLOTS)
        assertEquals(6, TileGeometry.GRID_GAP_DP)
        assertEquals(8, SessionPresentation.GRID_SLOTS)
    }

    @Test
    fun gridCellMatchesThePhoneCanvas() {
        // 640 - 24 root pad - 214 rail - 8 gap = 394 grid; (394 - 6) / 2 = 194.
        assertEquals(394, TileGeometry.gridWidthDp(640, 214))
        assertEquals(194, TileGeometry.cellWidthDp(TileGeometry.gridWidthDp(640, 214)))
        // Main area 274 dp (360 - 8 - 20 strip - 8 - 34 bar - 8 - 8): 4 rows, 64 each.
        assertEquals(64, TileGeometry.cellHeightDp(274))
    }

    @Test
    fun gridTopLinesUpWithTheRailTopUnderTheHeaderSplit() {
        // R12: the 6 dp gap rides on the header row's bottom margin, so a GONE
        // header (projects home) leaves the grid top at the pane/rail top and
        // the session list starts it one header + gap lower.
        assertEquals(0, gridTopInsetDp(headerVisible = false))
        assertEquals(28, gridTopInsetDp(headerVisible = true))
        assertEquals(
            HEADER_ROW_HEIGHT_DP + HEADER_GRID_GAP_DP,
            gridTopInsetDp(headerVisible = true),
        )
        // the grid grows 6 dp taller at the top; rows grow evenly (64 -> 65)
        assertEquals(65, TileGeometry.cellHeightDp(274 + HEADER_GRID_GAP_DP))
    }

    // ------------------------------------------------- creature + text column

    @Test
    fun creatureBoxAndTextColumnNeverOverlap() {
        assertEquals(60, TileGeometry.CREATURE_DP)
        assertEquals(62, TileGeometry.TEXT_COL_START_DP)
        assertTrue("60 < 62 - no overlap possible", TileGeometry.CREATURE_DP < TileGeometry.TEXT_COL_START_DP)
        assertEquals(22, TileGeometry.END_PAD_DP) // pin glyph area
        assertEquals(110, TileGeometry.textColumnDp(194))
    }

    // ------------------------------------------- paging: 7 + pager over 8 items

    @Test
    fun exactlyEightItemsFillEightTilesWithNoPager() {
        val plan = SessionPresentation.pagePlan(itemCount = 8, page = 0)
        assertEquals(8, plan.count)
        assertEquals(1, plan.pageCount)
        assertNull(plan.pager)
    }

    @Test
    fun nineItemsShowSevenTilesPlusPager() {
        val plan = SessionPresentation.pagePlan(itemCount = 9, page = 0)
        assertEquals(0, plan.from)
        assertEquals(7, plan.count) // 8 slots - pager
        assertEquals(2, plan.pageCount)
        assertNotNull(plan.pager)
        assertEquals("1/2", plan.pager!!.count)

        val last = SessionPresentation.pagePlan(itemCount = 9, page = 1)
        assertEquals(7, last.from)
        assertEquals(2, last.count)
        assertEquals("2/2", last.pager!!.count)
    }

    @Test
    fun pagePlanClampsOutOfRangePages() {
        val plan = SessionPresentation.pagePlan(itemCount = 9, page = 5)
        assertEquals(1, plan.index) // clamped to the last page
        assertEquals("2/2", plan.pager!!.count)
        assertEquals(0, SessionPresentation.pagePlan(itemCount = 9, page = -3).index)
    }

    @Test
    fun pagePlanManyPagesCountTextAndDots() {
        // 16 items -> per 7 -> 3 pages
        val plan = SessionPresentation.pagePlan(itemCount = 16, page = 0)
        assertEquals(7, plan.count)
        assertEquals(3, plan.pageCount)
        assertEquals("1/3", plan.pager!!.count)
        assertEquals(3, plan.pager!!.dots.size)
        // v6 dots: current 16 dp #D97757, others 6 dp #2E333B
        assertEquals(
            listOf(16, 6, 6),
            plan.pager!!.dots.map { it.widthDp },
        )
        assertEquals(Theme.ORANGE, plan.pager!!.dots[0].color)
        assertEquals(Theme.BORDER_SOFT, plan.pager!!.dots[1].color)
        assertEquals(Theme.BORDER_SOFT, plan.pager!!.dots[2].color)
        val mid = SessionPresentation.pagePlan(itemCount = 16, page = 1)
        assertEquals(
            listOf(6, 16, 6),
            mid.pager!!.dots.map { it.widthDp },
        )
        assertEquals(Theme.ORANGE, mid.pager!!.dots[1].color)
    }

    @Test
    fun pagerTalkBackLabelsNameTheLevelNoun() {
        val home = SessionPresentation.pagePlan(16, 0, noun = "projects")
        assertEquals("Previous page of projects", home.pager!!.prevLabel)
        assertEquals("Next page of projects", home.pager!!.nextLabel)
        assertEquals(
            "projects page 1 of 3. Tap left for previous, right for next, or swipe right for next and left for previous.",
            home.pager!!.label,
        )
        val last = SessionPresentation.pagePlan(16, 2, noun = "projects")
        assertEquals(
            "projects page 3 of 3. Tap left for previous, right for next, or swipe right for next and left for previous.",
            last.pager!!.label,
        )
        val sessions = SessionPresentation.pagePlan(9, 1, noun = "sessions")
        assertEquals("Previous page of sessions", sessions.pager!!.prevLabel)
        assertEquals("Next page of sessions", sessions.pager!!.nextLabel)
        assertEquals(
            "sessions page 2 of 2. Tap left for previous, right for next, or swipe right for next and left for previous.",
            sessions.pager!!.label,
        )
    }

    @Test
    fun slotPlanPinsThePagerToTheBottomRightCell() {
        assertEquals(
            listOf(Slot.TILE, Slot.TILE, Slot.TILE, Slot.EMPTY, Slot.EMPTY, Slot.EMPTY, Slot.EMPTY, Slot.PAGER),
            SessionPresentation.slotPlan(3, hasPager = true),
        )
        assertEquals(
            listOf(Slot.TILE, Slot.TILE, Slot.TILE, Slot.TILE, Slot.TILE, Slot.TILE, Slot.TILE, Slot.PAGER),
            SessionPresentation.slotPlan(7, hasPager = true),
        )
        assertEquals(
            listOf(Slot.TILE, Slot.TILE, Slot.TILE),
            SessionPresentation.slotPlan(3, hasPager = false),
        )
    }

    @Test
    fun gridModelAddsPagerTileOnOverflow() {
        val sessions = (1..9).map { sess("s$it", "P$it", SessionState.IDLE) }
        val model = SessionPresentation.gridModel(
            sessions, GridLevel.Projects, page = 0, nowMs = nowMs,
        )
        assertEquals(9, model.itemCount)
        assertEquals(7, model.tiles.size)
        assertEquals("1/2", model.pager?.count)
    }

    @Test
    fun gridModelShowsAllEightTilesAtExactlyEight() {
        val sessions = (1..8).map { sess("s$it", "P$it", SessionState.IDLE) }
        val model = SessionPresentation.gridModel(
            sessions, GridLevel.Projects, page = 0, nowMs = nowMs,
        )
        assertEquals(8, model.tiles.size)
        assertNull(model.pager)
    }

    // ------------------------------------------------------- level + paging state

    @Test
    fun openProjectResetsPageAndBackPopsOneLevel() {
        val st = SessionPresentation.GridState()
        assertEquals(GridLevel.Projects, st.level)
        st.nextPage(16) // page 1
        st.nextPage(16) // page 2
        assertEquals(2, st.page)

        st.openProject("Xperia")
        assertEquals(GridLevel.Project("Xperia"), st.level)
        assertEquals(0, st.page) // page resets on level change

        assertEquals(2, st.page.let { st.nextPage(16); st.nextPage(16); st.page })
        assertTrue("back pops the project level", st.back())
        assertEquals(GridLevel.Projects, st.level)
        assertEquals(0, st.page)
        assertFalse("projects level is root", st.back())
    }

    @Test
    fun pageSurvivesRefreshAndClampsWhenItemsShrink() {
        val st = SessionPresentation.GridState()
        repeat(2) { st.nextPage(16) } // page 2 of 3
        assertEquals(2, st.page)
        assertEquals(2, st.refresh(16)) // unchanged
        assertEquals(1, st.refresh(9)) // 9 items -> 2 pages -> clamped
        assertEquals(0, st.refresh(8)) // fits -> single page
    }

    @Test
    fun pagingWrapsInBothDirections() {
        val st = SessionPresentation.GridState()
        // 9 items -> 2 pages; both halves are always enabled (G23 v45).
        assertEquals(1, st.nextPage(9))
        assertEquals("next on the last page wraps to the first", 0, st.nextPage(9))
        assertEquals("prev on the first page wraps to the last", 1, st.prevPage(9))
        assertEquals(0, st.prevPage(9))
    }

    @Test
    fun swipeWrapsAroundBothEnds() {
        val st = SessionPresentation.GridState()
        // next = right swipe (G23 v45: deliberately reversed from a carousel).
        assertEquals(1, st.swipe(next = true, itemCount = 9))
        assertEquals("swipe next on the last page wraps", 0, st.swipe(next = true, itemCount = 9))
        assertEquals("swipe prev on the first page wraps", 1, st.swipe(next = false, itemCount = 9))
        // mid-list still moves exactly one page
        st.refresh(16) // 3 pages, page 1 kept
        assertEquals(2, st.swipe(next = true, itemCount = 16))
    }

    @Test
    fun goToBannerTargetOpensProjectOnItsPage() {
        val st = SessionPresentation.GridState()
        st.goTo(SessionPresentation.BannerTarget("Xperia", page = 1, selectedId = "x3"))
        assertEquals(GridLevel.Project("Xperia"), st.level)
        assertEquals(1, st.page)
    }

    // ------------------------------------------------------- G8 selection

    @Test
    fun projectTapSelectsWithoutChangingLevel() {
        val st = SessionPresentation.GridState()
        st.selectProject("Xperia") // a project tile tap SELECTS ONLY
        assertEquals(GridLevel.Projects, st.level)
        assertEquals("Xperia", st.selectedProject)
        assertNull(st.selectedSessionId)

        st.openProject("Xperia")
        st.selectSession("x1") // a session tap selects only, too
        assertEquals(GridLevel.Project("Xperia"), st.level)
        assertEquals("x1", st.selectedSessionId)
    }

    @Test
    fun sessionsButtonOpensProjectLevelAndBackKeepsProjectSelected() {
        val st = SessionPresentation.GridState()
        st.selectProject("Xperia")
        st.openProject("Xperia") // Sessions button
        assertEquals(GridLevel.Project("Xperia"), st.level)
        assertEquals(0, st.page)

        assertTrue("< Projects pops the level", st.back())
        assertEquals(GridLevel.Projects, st.level)
        assertEquals("Xperia", st.selectedProject) // same project still selected
    }

    // ------------------------------------------------- G13 selection chrome

    @Test
    fun selectedTileChromeIsOrangeInEveryPart() {
        val on = SessionPresentation.tileChrome(true)
        assertEquals(1.5f, on.borderWidthDp, 0f)
        assertEquals(0xFFD97757.toInt(), on.borderColor)
        assertEquals(0xFF211C1B.toInt(), on.fillColor)
        assertEquals(3, on.glowDp) // outer glow ring
        assertEquals(0xFFD97757.toInt(), on.glowColor)
        assertEquals(0.22f, on.glowAlpha, 0f)
        assertTrue("soft drop shadow", on.shadow)
        assertTrue("3 dp orange left bar", on.bar)
    }

    @Test
    fun unselectedTileChromeStaysAsBefore() {
        val off = SessionPresentation.tileChrome(false)
        assertEquals(1f, off.borderWidthDp, 0f)
        assertEquals(0xFF1F232A.toInt(), off.borderColor)
        assertEquals(0xFF131519.toInt(), off.fillColor)
        assertEquals(0, off.glowDp)
        assertEquals(0f, off.glowAlpha, 0f)
        assertFalse(off.shadow)
        assertFalse(off.bar)
    }

    @Test
    fun selectedBarGeometryIsThreeDpInsetFourteenRadiusZeroTwoTwoZero() {
        assertEquals(3, SessionPresentation.SELECTED_BAR_DP)
        assertEquals(14, SessionPresentation.SELECTED_BAR_INSET_DP)
        assertEquals(2, SessionPresentation.SELECTED_BAR_RADIUS_DP) // 0 2 2 0 corners
        assertEquals(6, SessionPresentation.TILE_RADIUS_DP) // G17: 12 -> 6
    }

    @Test
    fun chromeFlagsFollowSelectionAtBothLevels() {
        val sessions = listOf(
            sess("x1", "Xperia", SessionState.WORKING, tool = "Bash", lastActivityAt = ts(12_000L)),
            sess("x2", "Xperia", SessionState.IDLE, lastActivityAt = ts(20 * 60_000L)),
            sess("c1", "CleanTV", SessionState.IDLE, lastActivityAt = ts(30 * 60_000L)),
        )
        // projects home: the selected PROJECT tile only
        val home = SessionPresentation.gridModel(
            sessions, GridLevel.Projects, page = 0, selectedId = "CleanTV", nowMs = nowMs,
        )
        assertFalse(SessionPresentation.tileChrome(home.tiles[0].selected).bar) // Xperia
        assertTrue(SessionPresentation.tileChrome(home.tiles[1].selected).bar) // CleanTV
        // project level: the selected session tile only
        val project = SessionPresentation.gridModel(
            sessions, GridLevel.Project("Xperia"), page = 0, selectedId = "x2", nowMs = nowMs,
        )
        assertFalse(SessionPresentation.tileChrome(project.tiles[0].selected).glowDp > 0) // x1
        assertTrue(SessionPresentation.tileChrome(project.tiles[1].selected).glowDp > 0) // x2
    }

    // ----------------------------------------------------------- tile models

    @Test
    fun projectTileIsTwoLinesOnly() {
        val sessions = listOf(
            sess("x1", "Xperia", SessionState.WORKING, tool = "Bash", activity = "Bash: gradlew assembleDebug", lastActivityAt = ts(12_000L)),
            sess("x2", "Xperia", SessionState.IDLE, lastActivityAt = ts(20 * 60_000L)),
        )
        val model = SessionPresentation.gridModel(
            sessions, GridLevel.Projects, page = 0, selectedId = "Xperia", nowMs = nowMs,
        )
        val t = model.tiles[0]
        assertEquals("Xperia", t.key)
        assertEquals("Xperia", t.title)
        assertFalse("no activity line on project tiles (G14)", t.showAgo)
        assertEquals("", t.activity)
        assertEquals("", t.ago)
        assertTrue("selected by project name", t.selected)
        assertEquals("Show Xperia in the panel", t.label)
    }

    @Test
    fun sessionTileHasNameRowChipRowAndActivity() {
        val sessions = listOf(
            sess("x1", "Xperia", SessionState.WORKING, tool = "Bash", activity = "Bash: gradlew assembleDebug", title = "Redesign the dock rail", lastActivityAt = ts(12_000L)),
            sess("x2", "Xperia", SessionState.IDLE, startedAt = "2026-12-02T09:40:00Z", lastActivityAt = ts(20 * 60_000L)),
        )
        val model = SessionPresentation.gridModel(
            sessions, GridLevel.Project("Xperia"), page = 0, selectedId = "x2", nowMs = nowMs,
            zone = java.time.ZoneOffset.UTC,
        )
        assertEquals("Xperia", model.projectName)
        assertEquals("1 working · 1 idle", model.projectSummary) // header: no count prefix
        assertEquals(2, model.tiles.size)
        val first = model.tiles[0]
        assertEquals("Redesign the dock rail", first.title)
        assertTrue(first.showAgo)
        assertEquals("12s", first.ago)
        assertEquals("Bash: gradlew assembleDebug", first.activity)
        // U2: the state chip is the animated glyph alone (word in desc)
        assertEquals(listOf(""), first.chips.map { it.text })
        assertEquals(listOf(StateIcon.WORKING), first.chips.map { it.icon })
        assertEquals(listOf("Working"), first.chips.map { it.desc })
        assertFalse(first.selected)
        val second = model.tiles[1]
        assertEquals("Session 09:40", second.title) // C5.3 fallback
        assertEquals("20m", second.ago) // compact existing format
        assertEquals(listOf(""), second.chips.map { it.text })
        assertEquals(listOf(StateIcon.IDLE), second.chips.map { it.icon })
        assertEquals(listOf("Idle"), second.chips.map { it.desc })
        assertTrue(second.selected)
        assertNull(model.pager)
    }

    @Test
    fun tileAgoUsesJustNowForSubSecondAges() {
        val fresh = sess("a", "p", SessionState.WORKING, tool = "Bash", lastActivityAt = ts(0))
        assertEquals("just now", SessionPresentation.tileAgo(fresh, nowMs))
        val old = sess("b", "p", SessionState.WORKING, tool = "Bash", lastActivityAt = ts(16_680_000L))
        assertEquals("4h38m", SessionPresentation.tileAgo(old, nowMs))
        val unknown = sess("c", "p", SessionState.IDLE, lastActivityAt = null)
        assertEquals("", SessionPresentation.tileAgo(unknown, nowMs))
    }

    // ---------------------------------------------------- chip rendering model

    @Test
    fun projectTileChipsFollowOrderLabelsWeightsAndColours() {
        val sessions = listOf(
            sess("w", "P", SessionState.WAITING, lastActivityAt = ts(1_000L)),
            sess("k1", "P", SessionState.WORKING, tool = "Bash", lastActivityAt = ts(2_000L)),
            sess("k2", "P", SessionState.WORKING, tool = "Edit", lastActivityAt = ts(3_000L)),
            sess("d", "P", SessionState.DONE, lastActivityAt = ts(4_000L)),
            sess("i1", "P", SessionState.IDLE, lastActivityAt = ts(5_000L)),
            sess("i2", "P", SessionState.IDLE, lastActivityAt = ts(6_000L)),
            sess("i3", "P", SessionState.IDLE, lastActivityAt = ts(7_000L)),
            sess("i4", "P", SessionState.IDLE, lastActivityAt = ts(8_000L)),
        )
        val model = SessionPresentation.gridModel(
            sessions, GridLevel.Projects, page = 0, nowMs = nowMs,
        )
        val chips = model.tiles[0].chips
        // order: needs-you, working, done, idle; zero-count states drop out.
        // U2: icon + COUNT for needs-you/working/idle, dot + word for done.
        assertEquals(
            listOf("1", "2", "1 done", "4"),
            chips.map { it.text },
        )
        assertEquals(
            listOf("1 needs you", "2 working", "1 done", "4 idle"),
            chips.map { it.desc },
        )
        assertEquals(
            listOf(StateIcon.NEEDS_YOU, StateIcon.WORKING, null, StateIcon.IDLE),
            chips.map { it.icon },
        )
        assertEquals(listOf(500, 400, 400, 400), chips.map { it.weight })
        assertEquals(0xFFFFFFFF.toInt(), chips[0].color) // needs you #FFFFFF
        assertEquals(0xFF7EE2A8.toInt(), chips[1].color) // working #7EE2A8
        assertEquals(0xFFC9CED4.toInt(), chips[2].color) // done #C9CED4
        assertEquals(0xFF98A1AC.toInt(), chips[3].color) // idle #98A1AC
    }

    @Test
    fun sessionTileHasExactlyOneStateChip() {
        val sessions = listOf(
            sess("w", "P", SessionState.WAITING),
            sess("k", "P", SessionState.WORKING, tool = "Bash", lastActivityAt = ts(1_000L)),
            sess("d", "P", SessionState.DONE),
            sess("i", "P", SessionState.IDLE),
        )
        val model = SessionPresentation.gridModel(
            sessions, GridLevel.Project("P"), page = 0, nowMs = nowMs,
        )
        val labels = model.tiles.map { it.chips.map { c -> c.desc } }
        assertEquals(listOf(listOf("Needs you"), listOf("Working"), listOf("Done"), listOf("Idle")), labels)
        val words = model.tiles.map { it.chips[0].text }
        assertEquals(listOf("Needs you", "", "Done", ""), words) // glyph alone for working/idle
        val weights = model.tiles.map { it.chips[0].weight }
        assertEquals(listOf(500, 400, 400, 400), weights)
    }

    // -------------------------------------------------------------- pins

    @Test
    fun pinnedProjectTilesRenderPinGlyphAndSortFirst() {
        val sessions = listOf(
            sess("c-old", "CleanTV", SessionState.WORKING, tool = "Edit", lastActivityAt = ts(30_000L)),
            sess("a-new", "Xperia", SessionState.WORKING, tool = "Bash", lastActivityAt = ts(1_000L)),
            sess("d-idle", "DeskPet", SessionState.IDLE, lastActivityAt = ts(500L)),
        )
        val model = SessionPresentation.gridModel(
            sessions, GridLevel.Projects, page = 0, pinned = setOf("DeskPet"), nowMs = nowMs,
        )
        assertEquals(listOf("DeskPet", "Xperia", "CleanTV"), model.tiles.map { it.key })
        assertEquals(listOf(true, false, false), model.tiles.map { it.pinned })
    }

    @Test
    fun rowPinToggleUpdatesTheStoreAndSort() {
        // The row's Pin/Unpin action toggles the store; pinned first (stable),
        // unpin restores the natural urgency/recency order.
        var saved: Set<String> = emptySet()
        val pins = ProjectPins(emptySet()) { saved = it }
        val sessions = listOf(
            sess("c1", "CleanTV", SessionState.IDLE, lastActivityAt = ts(1_000L)),
            sess("x1", "Xperia", SessionState.IDLE, lastActivityAt = ts(2_000L)),
        )
        val natural = SessionPresentation.groupProjects(SessionPresentation.sorted(sessions, nowMs))
        assertEquals(listOf("CleanTV", "Xperia"), natural.map { it.name })

        assertTrue("Pin pins", pins.toggle("Xperia"))
        assertEquals(setOf("Xperia"), saved) // persisted
        assertEquals(
            listOf("Xperia", "CleanTV"),
            SessionPresentation.pinFirst(natural, pins.snapshot()).map { it.name },
        )
        assertFalse("Unpin unpins", pins.toggle("Xperia"))
        assertEquals(
            listOf("CleanTV", "Xperia"),
            SessionPresentation.pinFirst(natural, pins.snapshot()).map { it.name },
        )
    }

    // ---------------------------------------------- G19 action row (v38-v41)

    @Test
    fun actionRowGeometryMatchesV40V41() {
        assertEquals(34, TileGeometry.ACTION_BACK_DP) // Back: chevron only (v41)
        assertEquals(14, TileGeometry.ACTION_BACK_ICON_DP)
        assertEquals(2.2f, TileGeometry.ACTION_BACK_STROKE_DP, 0f)
        assertEquals(16, TileGeometry.ACTION_ICON_DP) // v40: was 20 in v38
        assertEquals(9f, TileGeometry.ACTION_LABEL_DP, 0f) // v40: was 10 in v38
        assertEquals(6, TileGeometry.ACTION_ICON_LABEL_GAP_DP) // v41: was 3 in v40
        assertEquals(5, TileGeometry.ACTION_BTN_RADIUS_DP) // G17: 9 -> 5
    }

    @Test
    fun actionRowInsetsClearTheChromeFrameStroke() {
        // F4: the row content is inset by the frame stroke on left/top/bottom
        // (same constant as the chrome stroke) so the Back column's opaque
        // fill never covers the orange frame.
        assertEquals(2, TileGeometry.ACTION_FRAME_STROKE_DP)
        // G22 end pad preserved with the stroke inset: 6 - 2 (border) + 2
        // (flex pad) = 6 dp of clear fill between the last label and the
        // border's inner edge.
        assertTrue(
            "Sessions label clears the border inner edge by >= 6 dp",
            TileGeometry.ACTION_ROW_END_PAD_DP - TileGeometry.ACTION_FRAME_STROKE_DP +
                TileGeometry.ACTION_FLEX_PAD_DP >= 6,
        )
    }

    @Test
    fun actionRowModelLabelsFollowThePinState() {
        val sessions = listOf(
            sess("x1", "Xperia", SessionState.IDLE, lastActivityAt = ts(1_000L)),
            sess("c1", "CleanTV", SessionState.IDLE, lastActivityAt = ts(2_000L)),
        )
        val open = SessionPresentation.gridModel(
            sessions, GridLevel.Projects, page = 0, actionsFor = "Xperia", nowMs = nowMs,
        )
        val a = open.tiles[0].actions
        assertNotNull("the pressed tile swaps in the row", a)
        assertEquals("Back to Xperia", a!!.backLabel)
        assertEquals("Pin", a.pinLabel) // UNPINNED -> "Pin"
        assertTrue("solid pin icon when unpinned (v6)", a.pinFilled)
        assertEquals("Show Xperia on PC", a.showLabel)
        assertEquals("Show the sessions of Xperia", a.sessionsLabel)
        assertNull("row only on the pressed tile", open.tiles[1].actions)

        val pinned = SessionPresentation.gridModel(
            sessions, GridLevel.Projects, page = 0, actionsFor = "Xperia",
            pinned = setOf("Xperia"), nowMs = nowMs,
        )
        val p = pinned.tiles[0].actions!!
        assertEquals("Unpin", p.pinLabel) // PINNED -> "Unpin"
        assertFalse("outline pin icon when pinned (v6)", p.pinFilled)
    }

    @Test
    fun longPressOpensRowAndSelectsTheProject() {
        val st = SessionPresentation.GridState()
        assertNull(st.actionsFor)
        st.longPressProject("Xperia", nowMs)
        assertEquals("Xperia", st.actionsFor)
        assertEquals("Xperia", st.selectedProject) // a long-press also selects
        assertEquals(GridLevel.Projects, st.level)
    }

    @Test
    fun backClosesRowKeepingTheProjectSelected() {
        val st = SessionPresentation.GridState()
        st.longPressProject("Xperia", nowMs)
        st.releaseAfterLongPress()
        assertTrue(st.backFromActions())
        assertNull(st.actionsFor)
        assertEquals("Xperia", st.selectedProject)
    }

    @Test
    fun outsideTapClosesOnlyAfterThe400msGuard() {
        val st = SessionPresentation.GridState()
        st.longPressProject("Xperia", nowMs)
        assertFalse("the lift must not close the row", st.outsideTap(nowMs))
        assertFalse(st.outsideTap(nowMs + 399))
        assertEquals("Xperia", st.actionsFor)
        assertTrue(st.outsideTap(nowMs + SessionPresentation.ACTIONS_DISMISS_GUARD_MS))
        assertNull(st.actionsFor)
        assertFalse("nothing left to close", st.outsideTap(nowMs + 10_000))
    }

    @Test
    fun lpFiredConsumesTheNextTap() {
        val st = SessionPresentation.GridState()
        st.longPressProject("Xperia", nowMs)
        assertFalse("the tap right after the long-press is eaten", st.tapProject("CleanTV"))
        assertEquals("Xperia", st.selectedProject) // no selection move
        assertEquals("Xperia", st.actionsFor) // and no close
        assertTrue("the next tap works", st.tapProject("CleanTV"))
        assertEquals("CleanTV", st.selectedProject)
        assertNull(st.actionsFor)
    }

    @Test
    fun longPressReleaseIsNeverATap() {
        // The lift from the long-press: no select, no close, and the release
        // guard is consumed so the next real tap fires (Android folds the
        // prototype's phantom up-click into the lift).
        val st = SessionPresentation.GridState()
        st.longPressProject("Xperia", nowMs)
        st.releaseAfterLongPress()
        assertEquals("Xperia", st.actionsFor)
        assertEquals("Xperia", st.selectedProject)
        assertTrue("the next tap is not eaten", st.tapProject("CleanTV"))
    }

    @Test
    fun longPressOnAnotherTileMovesTheRow() {
        val st = SessionPresentation.GridState()
        st.longPressProject("Xperia", nowMs)
        st.releaseAfterLongPress()
        st.longPressProject("CleanTV", nowMs + 500)
        assertEquals("CleanTV", st.actionsFor)
        assertEquals("CleanTV", st.selectedProject)
    }

    @Test
    fun everyRowActionClosesTheRow() {
        val st = SessionPresentation.GridState()
        // Pin/Unpin and Show on PC run their hook then closeActions (the store
        // and the open hook are covered by the pin/sort and topSessionOf tests).
        st.longPressProject("Xperia", nowMs)
        st.releaseAfterLongPress()
        assertTrue(st.closeActions())
        assertNull(st.actionsFor)
        assertFalse("already closed", st.closeActions())
        // Sessions: openProject is the Sessions action - it opens the level
        // and closes the row.
        st.longPressProject("Xperia", nowMs)
        st.releaseAfterLongPress()
        st.openProject("Xperia")
        assertNull(st.actionsFor)
        assertEquals(GridLevel.Project("Xperia"), st.level)
    }

    @Test
    fun keepActionsOnlyClearsTheReleaseGuard() {
        val st = SessionPresentation.GridState()
        st.longPressProject("Xperia", nowMs)
        st.keepActions() // the row's dead space ("keep")
        assertEquals("row stays open", "Xperia", st.actionsFor)
        assertTrue("guard consumed - the next tap fires", st.tapProject("Xperia"))
    }

    @Test
    fun refreshWithFewerItemsClearsAStaleRow() {
        val st = SessionPresentation.GridState()
        st.longPressProject("CleanTV", nowMs)
        st.refresh(3, listOf("Xperia", "CleanTV", "DeskPet"))
        assertEquals("survives a refresh that keeps its project", "CleanTV", st.actionsFor)
        st.refresh(1, listOf("Xperia")) // its project vanished
        assertNull(st.actionsFor)
    }

    @Test
    fun pagingClosesTheRow() {
        // The row must not stay open on a tile that scrolled to another page.
        val st = SessionPresentation.GridState()
        st.longPressProject("Xperia", nowMs)
        st.nextPage(16)
        assertNull(st.actionsFor)
        st.longPressProject("Xperia", nowMs)
        st.prevPage(16)
        assertNull(st.actionsFor)
        st.longPressProject("Xperia", nowMs)
        st.swipe(next = true, itemCount = 16)
        assertNull(st.actionsFor)
    }

    // ------------------------------------------------------- banner navigation

    @Test
    fun bannerTargetJumpsToThePageHoldingTheSession() {
        val sessions = (1..12).map {
            sess("s$it", "Xperia", SessionState.WORKING, tool = "Bash", lastActivityAt = ts(it * 1_000L))
        }
        val target = SessionPresentation.bannerTarget(sessions, "s8", nowMs)
        assertNotNull(target)
        assertEquals("Xperia", target!!.projectName)
        assertEquals("s8", target.selectedId)
        // s8 sorts at index 7 (s1 first = most recent) -> per 7 -> page 1
        assertEquals(1, target.page)
    }

    @Test
    fun bannerTargetUnknownSessionIsNull() {
        assertNull(SessionPresentation.bannerTarget(listOf(sess("a")), "gone", nowMs))
        assertNull(SessionPresentation.bannerTarget(emptyList(), "a", nowMs))
    }

    // ------------------------------------------------- G5 name fit (DIP)

    /**
     * The phone: 640x360 dp canvas minus the 12 dp root padding on both
     * sides, minus the 214 dp rail and its 8 dp gap = 394 dp grid, two
     * 194 dp columns.
     */
    private fun cellWidth(): Int =
        TileGeometry.cellWidthDp(TileGeometry.gridWidthDp(640, 214))

    @Test
    fun g5FullProjectNamesFitAt15DipInTheTextColumn() {
        // G5 name fit at the REAL 194 dp cell, DIP text (TEXT RULE: the
        // phone's font_scale 1.15 broke the SP fit): "BedTimeStories",
        // "AiUsageTracking" and "productions" lay out fully in the 110 dp
        // text column at 15 dp, no ellipsis.
        assertEquals(194, cellWidth())
        val column = TileGeometry.textColumnDp(cellWidth())
        assertEquals(110, column)
        for (name in listOf("BedTimeStories", "AiUsageTracking", "productions")) {
            val need = TileGeometry.textWidthDp(name, TileGeometry.TITLE_DP)
            assertTrue("'$name' needs $need dp, column is $column dp", need <= column)
        }
    }

    @Test
    fun g5TextWidthModelMatchesMeasuredDeviceAnchors() {
        // Pinned device measurements (fix round 4): "Xperia" at 13.5 SP is
        // 44.3 dp and "BedTimeStories" at 13.5 SP is 105 dp on the phone.
        // SP text renders at size * font_scale (1.15) = 15.525 dp glyphs, so
        // the DIP model takes that rendered size; drift beyond 2% fails here.
        val spSize = 13.5f * TileGeometry.FONT_SCALE
        val xperia = TileGeometry.textWidthDp("Xperia", spSize)
        assertEquals(44.3f, xperia, 44.3f * 0.02f)
        val bed = TileGeometry.textWidthDp("BedTimeStories", spSize)
        assertEquals(105f, bed, 105f * 0.02f)
    }

    @Test
    fun g5AgoBoxFitsTheWidestRemainingAgo() {
        // >= 100 h drops the minutes ("116h4m" -> "116h"), so the widest
        // remaining compact form is 6 chars ("33h25m") at 10 dp. Pin its
        // modelled width and the fixed box (model + 1 dp safety).
        assertEquals(33.21f, TileGeometry.textWidthDp("33h25m", TileGeometry.AGO_DP), 0.05f)
        assertEquals(34.21f, TileGeometry.agoBoxDp(), 0.05f)
        // The name row shrinks by exactly the ago box + the name-row gap on
        // session tiles (project tiles get the full column: no ago).
        val project = TileGeometry.nameWidthDp(cellWidth(), showAgo = false)
        val session = TileGeometry.nameWidthDp(cellWidth(), showAgo = true)
        assertEquals(project - session, TileGeometry.agoBoxDp() + TileGeometry.NAME_GAP_DP, 0.01f)
    }

    @Test
    fun g5NameRowIsWiderOnProjectTilesThanSessionTiles() {
        val project = TileGeometry.nameWidthDp(cellWidth(), showAgo = false)
        val session = TileGeometry.nameWidthDp(cellWidth(), showAgo = true)
        assertTrue(project > session)
        assertEquals(110f, project, 0f)
    }

    // ------------------------------------------------- F9 slot rebind diff

    private fun homeTiles(sessions: List<Session>, selected: String?) =
        SessionPresentation.gridModel(
            sessions = sessions,
            level = GridLevel.Projects,
            page = 0,
            selectedId = selected,
            nowMs = nowMs,
        ).tiles

    @Test
    fun unchangedVisibleSlotsProduceZeroTileRebinds() {
        val sessions = listOf(sess("a", project = "alpha"), sess("b", project = "beta"))
        val prev = homeTiles(sessions, selected = "alpha")
        // A rebind of identical data (no tick label, no state change) must
        // rebind ZERO tiles.
        val next = homeTiles(sessions, selected = "alpha")
        assertTrue(dirtySlots(prev, next).isEmpty())
    }

    @Test
    fun selectionChangeDirtiesOnlyTheTwoAffectedCells() {
        val sessions = listOf(
            sess("a", project = "alpha"),
            sess("b", project = "beta"),
            sess("c", project = "gamma"),
        )
        val before = homeTiles(sessions, selected = "alpha")
        val after = homeTiles(sessions, selected = "gamma")
        assertEquals(listOf("alpha", "beta", "gamma"), before.map { it.key })
        // The deselected cell and the newly selected one — nothing else moves.
        assertEquals(setOf(0, 2), dirtySlots(before, after))
    }
}
