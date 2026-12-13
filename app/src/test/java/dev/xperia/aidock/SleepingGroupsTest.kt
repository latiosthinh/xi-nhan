package dev.xperia.aidock

import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.ui.SessionPresentation
import dev.xperia.aidock.ui.SessionPresentation.GridLevel
import dev.xperia.aidock.ui.SessionPresentation.GridState
import dev.xperia.aidock.ui.SessionPresentation.SLEEPING_KEY
import dev.xperia.aidock.ui.SessionPresentation.OrderingCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** Sleeping projects/sessions fold into one group tile per level; navigation and counts. */
class SleepingGroupsTest {

    private val nowMs = 1_800_000_000_000L
    private val sleepingAt = Instant.ofEpochMilli(nowMs - 61L * 60_000L).toString() // >= 60 min idle
    private val awakeAt = Instant.ofEpochMilli(nowMs - 5_000L).toString()

    private fun s(
        id: String,
        project: String,
        sleeping: Boolean,
        state: SessionState = SessionState.IDLE,
        host: String? = null,
    ) = Session(
        opaqueId = id,
        project = project,
        state = state,
        lastActivity = "",
        model = null,
        tokens = null,
        lastActivityAt = if (sleeping) sleepingAt else awakeAt,
        host = host,
    )

    private fun model(
        sessions: List<Session>,
        level: GridLevel,
        pinned: Set<String> = emptySet(),
        page: Int = 0,
    ) = SessionPresentation.gridModel(
        sessions = sessions,
        level = level,
        page = page,
        pinned = pinned,
        nowMs = nowMs,
        ordering = OrderingCache().update(sessions, nowMs),
    )

    private fun ordering(sessions: List<Session>) = OrderingCache().update(sessions, nowMs)

    // ---- sleeping rule

    @Test
    fun aSessionSleepsByTheCreatureRule() {
        assertTrue(SessionPresentation.isSleeping(s("a", "p", sleeping = true), nowMs))
        assertFalse(SessionPresentation.isSleeping(s("b", "p", sleeping = false), nowMs))
        // WORKING with a stale lease presents as IDLE; an idle hour later it sleeps.
        assertFalse(SessionPresentation.isSleeping(s("c", "p", sleeping = false, state = SessionState.WORKING), nowMs))
        // Waiting and done never sleep, however old.
        assertFalse(SessionPresentation.isSleeping(
            s("d", "p", sleeping = true, state = SessionState.WAITING), nowMs))
    }

    // ---- projects level grouping

    @Test
    fun projectsWithAllSessionsSleepingFoldIntoOneGroupTile() {
        val sessions = listOf(
            s("a1", "alpha", sleeping = true),
            s("a2", "alpha", sleeping = true),
            s("b1", "beta", sleeping = false),
            s("g1", "gamma", sleeping = true),
        )
        val items = SessionPresentation.levelItems(GridLevel.Projects, ordering(sessions), emptySet(), nowMs)
        assertEquals(listOf("beta"), items.groups.map { it.name })
        assertTrue(items.groupTile)
        assertEquals(2, items.groupCount)
        assertEquals(2, items.count)

        val m = model(sessions, GridLevel.Projects)
        assertEquals(listOf("beta", SLEEPING_KEY), m.tiles.map { it.key })
        val group = m.tiles.last()
        assertEquals("Sleeping", group.title)
        assertEquals("2 projects", group.activity)
        assertEquals("clawd-sleeping", group.anim)
        assertFalse(group.selected)
    }

    @Test
    fun aProjectWithAnyAwakeSessionStaysOnTheProjectsLevel() {
        val sessions = listOf(
            s("a1", "alpha", sleeping = true),
            s("a2", "alpha", sleeping = false),
        )
        val items = SessionPresentation.levelItems(GridLevel.Projects, ordering(sessions), emptySet(), nowMs)
        assertEquals(listOf("alpha"), items.groups.map { it.name })
        assertFalse(items.groupTile)
        assertEquals(0, items.groupCount)
    }

    @Test
    fun noGroupTileWhenNothingSleeps() {
        val sessions = listOf(s("a1", "alpha", sleeping = false), s("b1", "beta", sleeping = false))
        val m = model(sessions, GridLevel.Projects)
        assertEquals(listOf("alpha", "beta"), m.tiles.map { it.key })
        assertFalse(m.tiles.any { it.key == SLEEPING_KEY })
    }

    @Test
    fun pinnedSleepingProjectIsNeverFolded() {
        val sessions = listOf(
            s("p1", "pinned", sleeping = true),
            s("q1", "quiet", sleeping = true),
        )
        val m = model(sessions, GridLevel.Projects, pinned = setOf("pinned"))
        assertEquals(listOf("pinned", SLEEPING_KEY), m.tiles.map { it.key })
        assertEquals("1 project", m.tiles.last().activity)
    }

    @Test
    fun pinnedMultiPcGroupIsNeverFoldedOrCounted() {
        // Multi-PC keys are host/folder: the pin is the qualified key.
        val sessions = listOf(
            s("n1", "nebula", sleeping = true, host = "STUDIO"),
            s("n2", "nebula", sleeping = true, host = "LAPTOP"),
            s("q1", "quiet", sleeping = true, host = "STUDIO"),
            s("b1", "beta", sleeping = false, host = "LAPTOP"),
        )
        val pinned = setOf("STUDIO/nebula")
        val home = model(sessions, GridLevel.Projects, pinned = pinned)
        assertEquals(listOf("STUDIO/nebula", "LAPTOP/beta", SLEEPING_KEY), home.tiles.map { it.key })
        // Two folded: the LAPTOP nebula (not pinned) and STUDIO quiet.
        assertEquals("2 projects", home.tiles.last().activity)

        // The sleeping list never shows the pinned one.
        val list = model(sessions, GridLevel.SleepingProjects, pinned = pinned)
        assertEquals(listOf("LAPTOP/nebula", "STUDIO/quiet"), list.tiles.map { it.key }.sorted())
        assertFalse(list.tiles.any { it.key == "STUDIO/nebula" })
    }

    @Test
    fun pinnedLaptopGroupStaysAwakeWhileTheSameNamedStudioGroupSleeps() {
        // Same folder on two PCs: the pin is for one tile only.
        val sessions = listOf(
            s("n1", "nebula", sleeping = true, host = "STUDIO"),
            s("n2", "nebula", sleeping = true, host = "LAPTOP"),
        )
        val items = SessionPresentation.levelItems(
            GridLevel.Projects, ordering(sessions), setOf("LAPTOP/nebula"), nowMs,
        )
        assertEquals(listOf("LAPTOP/nebula"), items.groups.map { it.name })
        assertEquals(1, items.groupCount)
    }

    @Test
    fun legacyPlainPinMatchesTheMultiPcKeyAfterMigration() {
        // Pinned while one PC was in view: the plain name. The sessions now carry
        // their host, so the pin is migrated to the key the groups use.
        val sessions = listOf(
            s("n1", "nebula", sleeping = true, host = "STUDIO"),
            s("q1", "quiet", sleeping = true, host = "STUDIO"),
        )
        val pins = dev.xperia.aidock.data.ProjectPins(setOf("nebula"))
        SessionPresentation.pinHostOf(sessions, hosts = null)?.let { pins.migrateToHost(it) }
        assertEquals(setOf("STUDIO/nebula"), pins.snapshot())

        val m = model(sessions, GridLevel.Projects, pinned = pins.snapshot())
        assertEquals(listOf("STUDIO/nebula", SLEEPING_KEY), m.tiles.map { it.key })
    }

    @Test
    fun pinHostOfFollowsTheSessionsAndTheHubList() {
        val hub = listOf(
            dev.xperia.aidock.data.HostInfo("STUDIO", online = true),
            dev.xperia.aidock.data.HostInfo("LAPTOP", online = false),
        )
        // Sessions carry a host: that one, even when the hub lists one PC only.
        assertEquals("STUDIO", SessionPresentation.pinHostOf(
            listOf(s("a", "p", false, host = "STUDIO")), hosts = null))
        assertEquals("STUDIO", SessionPresentation.pinHostOf(
            listOf(s("a", "p", false, host = "STUDIO")), hub.take(1)))
        // No host on the sessions, a multi-PC hub: its first PC.
        assertEquals("STUDIO", SessionPresentation.pinHostOf(listOf(s("a", "p", false)), hub))
        // No host anywhere and a single PC: keys stay plain, nothing to migrate.
        assertNull(SessionPresentation.pinHostOf(listOf(s("a", "p", false)), hosts = null))
        assertNull(SessionPresentation.pinHostOf(listOf(s("a", "p", false)), hub.take(1)))
    }

    @Test
    fun noAwakeProjectStillShowsTheGroupTileOnly() {
        val sessions = listOf(s("a1", "alpha", sleeping = true))
        val m = model(sessions, GridLevel.Projects)
        assertEquals(listOf(SLEEPING_KEY), m.tiles.map { it.key })
        assertEquals(1, m.itemCount)
    }

    // ---- project level: sessions folded

    @Test
    fun sleepingSessionsFoldIntoOneTileAtTheEnd() {
        val sessions = listOf(
            s("a1", "alpha", sleeping = true),
            s("a2", "alpha", sleeping = false),
            s("a3", "alpha", sleeping = true),
        )
        val m = model(sessions, GridLevel.Project("alpha"))
        assertEquals(listOf("a2", SLEEPING_KEY), m.tiles.map { it.key })
        assertEquals("2 sessions", m.tiles.last().activity)
        // The header counts every session of the project, sleeping included.
        assertEquals(3, SessionPresentation.levelItems(GridLevel.Project("alpha"),
            ordering(sessions), emptySet(), nowMs).projectSessions.size)
    }

    @Test
    fun onlySleepingSessionsLeaveOnlyTheGroupTile() {
        val sessions = listOf(s("a1", "alpha", sleeping = true), s("a2", "alpha", sleeping = true))
        val m = model(sessions, GridLevel.Project("alpha"))
        assertEquals(listOf(SLEEPING_KEY), m.tiles.map { it.key })
        assertEquals(1, m.itemCount)
    }

    // ---- sleeping lists

    @Test
    fun sleepingProjectsListsOnlyTheFoldedProjects() {
        val sessions = listOf(
            s("a1", "alpha", sleeping = true),
            s("b1", "beta", sleeping = false),
            s("g1", "gamma", sleeping = true),
        )
        val m = model(sessions, GridLevel.SleepingProjects)
        assertEquals(listOf("alpha", "gamma"), m.tiles.map { it.key })
        assertFalse(m.tiles.any { it.key == SLEEPING_KEY })
        assertEquals("Sleeping projects", m.projectLabel)
    }

    @Test
    fun sleepingSessionsListsOnlyTheFoldedSessions() {
        val sessions = listOf(
            s("a1", "alpha", sleeping = true),
            s("a2", "alpha", sleeping = false),
        )
        val m = model(sessions, GridLevel.SleepingSessions("alpha"))
        assertEquals(listOf("a1"), m.tiles.map { it.key })
    }

    // ---- navigation

    @Test
    fun projectsToSleepingProjectsAndBack() {
        val st = GridState()
        st.openSleepingProjects()
        assertEquals(GridLevel.SleepingProjects, st.level)
        assertTrue(st.back())
        assertEquals(GridLevel.Projects, st.level)
        assertFalse(st.back())
    }

    @Test
    fun sessionsToSleepingSessionsAndBackReturnsToThatProject() {
        val st = GridState()
        st.openProject("alpha")
        st.openSleepingSessions("alpha")
        assertEquals(GridLevel.SleepingSessions("alpha"), st.level)
        assertTrue(st.back())
        assertEquals(GridLevel.Project("alpha"), st.level)
        assertTrue(st.back())
        assertEquals(GridLevel.Projects, st.level)
    }

    @Test
    fun selectingInsideSleepingListsKeepsTheLevel() {
        val st = GridState()
        st.openProject("alpha")
        st.openSleepingSessions("alpha")
        st.selectSession("a1")
        assertEquals("a1", st.selectedSessionId)
        assertEquals(GridLevel.SleepingSessions("alpha"), st.level)

        st.openSleepingProjects()
        st.selectProject("alpha")
        assertEquals("alpha", st.selectedProject)
        assertEquals(GridLevel.SleepingProjects, st.level)
    }

    @Test
    fun sessionLevelHelpersCoverBothSessionLevels() {
        assertTrue(SessionPresentation.isSessionLevel(GridLevel.Project("p")))
        assertTrue(SessionPresentation.isSessionLevel(GridLevel.SleepingSessions("p")))
        assertFalse(SessionPresentation.isSessionLevel(GridLevel.SleepingProjects))
        assertEquals("p", SessionPresentation.sessionLevelProject(GridLevel.SleepingSessions("p")))
        assertNull(SessionPresentation.sessionLevelProject(GridLevel.Projects))
    }
}
