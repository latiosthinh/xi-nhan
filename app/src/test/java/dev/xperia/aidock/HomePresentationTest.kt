package dev.xperia.aidock

import dev.xperia.aidock.data.ConnState
import dev.xperia.aidock.data.ProjectPins
import dev.xperia.aidock.data.Provider
import dev.xperia.aidock.data.ProviderState
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.data.Transport
import dev.xperia.aidock.ui.HomePresentation
import dev.xperia.aidock.ui.StateIcon
import dev.xperia.aidock.ui.Theme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class HomePresentationTest {

    private val nowMs = 1_800_000_000_000L

    private fun ts(deltaMs: Long): String = Instant.ofEpochMilli(nowMs - deltaMs).toString()

    private fun sess(
        opaqueId: String,
        state: SessionState,
        lastActivityAt: String? = null,
        project: String = "p",
    ) = Session(
        opaqueId = opaqueId,
        project = project,
        state = state,
        lastActivity = "",
        model = null,
        tokens = null,
        lastActivityAt = lastActivityAt,
    )

    private fun provider(id: String, sessions: List<Session>, sessionTotal: Int? = null) = Provider(
        id = id,
        displayName = id,
        logoKey = id,
        petKey = id,
        sources = emptyList(),
        limits = emptyList(),
        totals = dev.xperia.aidock.data.Totals(
            today = dev.xperia.aidock.data.Bucket(0, 0, 0, 0, null),
            sevenDay = dev.xperia.aidock.data.Bucket(0, 0, 0, 0, null),
        ),
        todayByModel = emptyList(),
        sessions = sessions,
        sessionTotal = sessionTotal,
        planLabel = null,
        state = ProviderState.OK,
        petState = null,
        counts = dev.xperia.aidock.data.Counts(0, 0, 0),
    )

    // ------------------------------------------------- strip summary

    /** Rendered labels joined like the old one-line summary (spec example). */
    private fun desc(groups: List<HomePresentation.SummaryGroup>): String =
        groups.joinToString(" · ") { it.desc }

    @Test
    fun stripSummarySpecExample() {
        val sessions = listOf(
            sess("a", SessionState.WAITING),
            sess("b", SessionState.WORKING),
            sess("c", SessionState.WORKING),
            sess("d", SessionState.WORKING),
        ) + (1..6).map { sess("i$it", SessionState.IDLE) }
        assertEquals("1 needs you · 3 working · 6 idle", desc(HomePresentation.stripSummary(sessions, nowMs)))
    }

    @Test
    fun stripSummaryV6Format() {
        // v6 sessionSummary: "(n needs you · ) n working · n idle", idle = idle + done.
        val sessions = listOf(
            sess("a", SessionState.WAITING),
            sess("b", SessionState.WAITING),
            sess("c", SessionState.WORKING),
            sess("d", SessionState.WORKING),
            sess("e", SessionState.WORKING),
            sess("f", SessionState.IDLE),
            sess("g", SessionState.IDLE),
            sess("h", SessionState.DONE),
            sess("i", SessionState.DONE),
        )
        assertEquals("2 needs you · 3 working · 4 idle", desc(HomePresentation.stripSummary(sessions, nowMs)))
    }

    @Test
    fun stripSummaryFoldsDoneIntoIdle() {
        val sessions = listOf(
            sess("a", SessionState.WAITING),
            sess("b", SessionState.WORKING),
            sess("c", SessionState.WORKING),
            sess("d", SessionState.IDLE),
            sess("e", SessionState.IDLE),
            sess("f", SessionState.IDLE),
            sess("g", SessionState.DONE),
            sess("h", SessionState.DONE),
        )
        assertEquals("1 needs you · 2 working · 5 idle", desc(HomePresentation.stripSummary(sessions, nowMs)))
    }

    @Test
    fun stripSummaryOmitsNeedsYouAtZero() {
        val sessions = listOf(
            sess("a", SessionState.WORKING),
            sess("b", SessionState.WORKING),
            sess("c", SessionState.WORKING),
            sess("d", SessionState.DONE),
            sess("e", SessionState.IDLE),
            sess("f", SessionState.IDLE),
        )
        assertEquals("3 working · 3 idle", desc(HomePresentation.stripSummary(sessions, nowMs)))
    }

    @Test
    fun stripSummaryCountsBackgroundBetweenWorkingAndIdle() {
        val sessions = listOf(
            sess("a", SessionState.WAITING),
            sess("b", SessionState.WORKING),
            sess("c", SessionState.WORKING),
            sess("d", SessionState.WORKING),
            sess("g1", SessionState.BACKGROUND),
            sess("g2", SessionState.BACKGROUND),
        ) + (1..6).map { sess("i$it", SessionState.IDLE) }
        assertEquals(
            "1 needs you · 3 working · 2 background · 6 idle",
            desc(HomePresentation.stripSummary(sessions, nowMs)),
        )
    }

    @Test
    fun stripSummaryOmitsBackgroundAtZero() {
        val sessions = listOf(
            sess("a", SessionState.WORKING),
            sess("b", SessionState.DONE),
            sess("c", SessionState.IDLE),
        )
        assertEquals("1 working · 2 idle", desc(HomePresentation.stripSummary(sessions, nowMs)))
    }

    @Test
    fun stripSummaryZeroSessionsShowsTheThreeZeroGroups() {
        // U2 zero rule: every zero group drops — EXCEPT when everything is
        // zero, where `✻ 0 · >_ 0 · ☾ 0` stands in for the old "0 working ·
        // 0 idle".
        val groups = HomePresentation.stripSummary(emptyList(), nowMs)
        assertEquals("0 working · 0 background · 0 idle", desc(groups))
        assertEquals(listOf("0", "0", "0"), groups.map { it.text })
        assertEquals(
            listOf(StateIcon.WORKING, StateIcon.BACKGROUND, StateIcon.IDLE),
            groups.map { it.icon },
        )
    }

    @Test
    fun stripSummaryDropsZeroGroupsAndCarriesIconsAndCounts() {
        // needs-you keeps its words with the alert glyph; the rest are icon +
        // COUNT only.
        val sessions = listOf(
            sess("a", SessionState.WAITING),
            sess("b", SessionState.WORKING),
            sess("c", SessionState.BACKGROUND),
            sess("d", SessionState.DONE),
        )
        val groups = HomePresentation.stripSummary(sessions, nowMs)
        assertEquals(
            listOf(StateIcon.NEEDS_YOU to "1 needs you", StateIcon.WORKING to "1", StateIcon.BACKGROUND to "1"),
            groups.map { it.icon to it.text }.take(3),
        )
        // needs-you group: icon + the "N needs you" text/desc
        val needsYou = groups.first()
        assertEquals(StateIcon.NEEDS_YOU, needsYou.icon)
        assertEquals("1 needs you", needsYou.text)
        assertEquals("1 needs you", needsYou.desc)
        // done folds into idle
        assertEquals(
            listOf(StateIcon.IDLE to "1"),
            groups.drop(3).map { it.icon to it.text },
        )
        assertEquals(listOf("1 needs you", "1 working", "1 background", "1 idle"), groups.map { it.desc })
    }

    @Test
    fun stripSummaryNeverClaimsWorkingForDecayedSessions() {
        // C5.2 boundary: 59s inside the lease counts as working, 61s does not.
        // Zero groups drop (the all-zero fallback is covered above).
        val fresh = sess("fresh", SessionState.WORKING, ts(59_000L))
        val stale = sess("stale", SessionState.WORKING, ts(61_000L))
        assertEquals("1 working", desc(HomePresentation.stripSummary(listOf(fresh), nowMs)))
        assertEquals("1 idle", desc(HomePresentation.stripSummary(listOf(stale), nowMs)))
        assertEquals("1 working · 1 idle", desc(HomePresentation.stripSummary(listOf(fresh, stale), nowMs)))
        // exactly 60s: the lease is already expired (same boundary as
        // agent/state.py resolve_session_state: "working" only while age < 60 s)
        val exact = sess("exact", SessionState.WORKING, ts(60_000L))
        assertEquals("1 idle", desc(HomePresentation.stripSummary(listOf(exact), nowMs)))
    }

    // ------------------------------------------------- hostName fallback

    @Test
    fun hostLabelFallsBackToDeskPc() {
        assertEquals("DESK-PC", HomePresentation.hostLabel(null))
        assertEquals("DESK-PC", HomePresentation.hostLabel(""))
        assertEquals("DESK-PC", HomePresentation.hostLabel("   "))
        assertEquals("STUDIO-PC", HomePresentation.hostLabel("STUDIO-PC"))
    }

    // ------------------------------------------------- link dot (U1)

    @Test
    fun linkDotIsGreenLiveAmberTryingRedDead() {
        assertEquals(0xFF7EE2A8.toInt(), HomePresentation.linkDotColor(ConnState.LIVE_USB))
        assertEquals(0xFF7EE2A8.toInt(), HomePresentation.linkDotColor(ConnState.LIVE_LAN))
        assertEquals(0xFFE5B567.toInt(), HomePresentation.linkDotColor(ConnState.CONNECTING))
        assertEquals(0xFFE5B567.toInt(), HomePresentation.linkDotColor(ConnState.RECONNECTING))
        assertEquals(0xFFF0716B.toInt(), HomePresentation.linkDotColor(ConnState.OFFLINE))
        assertEquals(0xFFF0716B.toInt(), HomePresentation.linkDotColor(ConnState.AUTH_ERROR))
    }

    // ------------------------------------------------- link icon (top bar)

    @Test
    fun liveShowsTheTransportGlyphInTheSecondaryTint() {
        val usb = HomePresentation.linkIconFor(ConnState.LIVE_USB, Transport.USB, live = true, dataFromHhmm = "09:41")
        assertEquals(R.drawable.ic_transport_usb, usb.res)
        assertEquals(Theme.TEXT2, usb.tint)
        assertEquals("Connected over USB", usb.description)

        val wifi = HomePresentation.linkIconFor(ConnState.LIVE_LAN, Transport.LAN, live = true)
        assertEquals(R.drawable.ic_transport_wifi, wifi.res)
        assertEquals(Theme.TEXT2, wifi.tint)
        assertEquals("Connected over Wi-Fi", wifi.description)
    }

    @Test
    fun connectingShowsTheSyncGlyphInAmberWithNoTime() {
        val spec = HomePresentation.linkIconFor(ConnState.CONNECTING, Transport.NONE, live = false, dataFromHhmm = "09:41")
        assertEquals(R.drawable.ic_link_connecting, spec.res)
        assertEquals(Theme.AMBER, spec.tint)
        assertEquals("Connecting", spec.description)
    }

    @Test
    fun reconnectingShowsTheSyncGlyphInAmberWithDataTime() {
        val spec = HomePresentation.linkIconFor(ConnState.RECONNECTING, Transport.NONE, live = false, dataFromHhmm = "09:41")
        assertEquals(R.drawable.ic_link_connecting, spec.res)
        assertEquals(Theme.AMBER, spec.tint)
        assertEquals("Reconnecting, data from 09:41", spec.description)
        assertEquals(
            "Reconnecting",
            HomePresentation.linkIconFor(ConnState.RECONNECTING, Transport.NONE, live = false).description,
        )
    }

    @Test
    fun offlineShowsTheBrokenLinkGlyphInRedWithDataTime() {
        val spec = HomePresentation.linkIconFor(ConnState.OFFLINE, Transport.NONE, live = false, dataFromHhmm = "09:41")
        assertEquals(R.drawable.ic_link_offline, spec.res)
        assertEquals(Theme.RED, spec.tint)
        assertEquals("Offline, data from 09:41", spec.description)
        assertEquals(
            "Offline",
            HomePresentation.linkIconFor(ConnState.OFFLINE, Transport.NONE, live = false).description,
        )
    }

    @Test
    fun authErrorShowsTheOfflineGlyphLikeItsRedDot() {
        val spec = HomePresentation.linkIconFor(ConnState.AUTH_ERROR, Transport.NONE, live = false, dataFromHhmm = "09:41")
        assertEquals(R.drawable.ic_link_offline, spec.res)
        assertEquals(HomePresentation.linkDotColor(ConnState.AUTH_ERROR), spec.tint)
        assertEquals("Offline, data from 09:41", spec.description)
    }

    // ------------------------------------------------- cache-age preservation

    @Test
    fun agentNowDerivesFromAnchorNotWallClock() {
        val a = HomePresentation.AgentTime(observedAtMs = 100_000L, ageAtAnchorMs = 0L, anchorElapsedMs = 2_000L)
        assertEquals(105_000L, HomePresentation.agentNowMs(a, 7_000L))
    }

    @Test
    fun cacheLoadRetainsOriginalObservationAge() {
        // Cache written 30 min after the observation; loading 60 min after the
        // write must not rebase ages to now: the 60 min stays in the math.
        val observedAt = 1_000_000L
        val writtenAt = observedAt + 30 * 60_000L
        val loadNow = writtenAt + 60 * 60_000L
        val age = HomePresentation.cacheAgeMs(loadNow, writtenAt)
        assertEquals(60 * 60_000L, age)
        val a = HomePresentation.AgentTime(observedAtMs = observedAt, ageAtAnchorMs = age, anchorElapsedMs = 500L)
        assertEquals(observedAt + 60 * 60_000L + 1_500L, HomePresentation.agentNowMs(a, 2_000L))
    }

    @Test
    fun cacheAgeUnknownOrBackwardClockFallsBackToZero() {
        assertEquals(6_000L, HomePresentation.cacheAgeMs(10_000L, 4_000L))
        assertEquals(0L, HomePresentation.cacheAgeMs(3_000L, 4_000L))
        assertEquals(0L, HomePresentation.cacheAgeMs(10_000L, 0L))
        assertEquals(0L, HomePresentation.cacheAgeMs(10_000L, -5L))
    }

    // ------------------------------------------------- selection

    @Test
    fun defaultSelectionIsFirstInSortOrder() {
        val working = sess("w", SessionState.WORKING, ts(1_000L))
        val waiting = sess("n", SessionState.WAITING, ts(2_000L))
        val idle = sess("i", SessionState.IDLE, ts(3_000L))
        val sel = HomePresentation.resolveSelection(null, listOf(working, idle, waiting), nowMs)
        assertEquals("n", sel?.opaqueId)
    }

    @Test
    fun explicitSelectionSurvivesUpdatesAndCutoff() {
        val sessions = listOf(
            sess("n", SessionState.WAITING, ts(1_000L)),
            sess("w", SessionState.WORKING, ts(2_000L)),
            sess("gone-ish", SessionState.IDLE, ts(3_000L)),
        )
        // User picked the idle session; it keeps the rail even though its tile
        // sorts last (below a small grid cutoff).
        val sel = HomePresentation.resolveSelection("gone-ish", sessions, nowMs)
        assertEquals("gone-ish", sel?.opaqueId)
    }

    @Test
    fun explicitSelectionFallsBackWhenSessionGone() {
        val sessions = listOf(
            sess("w", SessionState.WORKING, ts(1_000L)),
            sess("n", SessionState.WAITING, ts(2_000L)),
        )
        assertEquals("n", HomePresentation.resolveSelection("dead", sessions, nowMs)?.opaqueId)
        assertNull(HomePresentation.resolveSelection("dead", emptyList(), nowMs))
        assertNull(HomePresentation.resolveSelection(null, emptyList(), nowMs))
    }

    // ------------------------------------------- G8 home (project) selection

    @Test
    fun resolveProjectSelectionKeepsPickAndDefaultsToFirst() {
        assertEquals("B", HomePresentation.resolveProjectSelection("B", listOf("A", "B")))
        assertEquals("A", HomePresentation.resolveProjectSelection("gone", listOf("A", "B")))
        assertEquals("A", HomePresentation.resolveProjectSelection(null, listOf("A", "B")))
        assertNull(HomePresentation.resolveProjectSelection("A", emptyList()))
    }

    // ------------------------------------- G19 action row -> Show on PC hook

    @Test
    fun g19ShowOnPcOpensTheProjectsTopSession() {
        // The row's "Show on PC" runs the panel's open hook on the project's
        // top session: the first of the project's group in sort order.
        val sessions = listOf(
            sess("x-idle", SessionState.IDLE, ts(10_000L), project = "Xperia"),
            sess("x-top", SessionState.WAITING, ts(20_000L), project = "Xperia"),
            sess("c1", SessionState.WORKING, ts(1_000L), project = "CleanTV"),
        )
        val top = HomePresentation.topSessionOf(sessions, "Xperia", nowMs)
        assertEquals("x-top", top?.opaqueId) // needs-you sorts first
        assertEquals("c1", HomePresentation.topSessionOf(sessions, "CleanTV", nowMs)?.opaqueId)
        assertNull(HomePresentation.topSessionOf(sessions, "gone", nowMs))
        assertNull(HomePresentation.topSessionOf(emptyList(), "Xperia", nowMs))
    }

    // ------------------------------------------------- primary provider

    @Test
    fun primaryProviderPrefersClaude() {
        val a = provider("codex", emptyList())
        val b = provider("claude", emptyList())
        assertEquals("claude", HomePresentation.primaryProvider(listOf(a, b))?.id)
        assertEquals("codex", HomePresentation.primaryProvider(listOf(a))?.id)
        assertNull(HomePresentation.primaryProvider(emptyList()))
    }

    // ------------------------------------------------- burn-in shift

    @Test
    fun burnInShiftStaysWithinTwoDp() {
        for (range in 0..5) {
            for (tick in -50..250) {
                val s = HomePresentation.burnInShift(tick, range)
                assertTrue("x=${s.xDp} range=$range tick=$tick", s.xDp in -2..2)
                assertTrue("y=${s.yDp} range=$range tick=$tick", s.yDp in -2..2)
                assertTrue(s.xDp in -minOf(range, 2)..minOf(range, 2))
                assertTrue(s.yDp in -minOf(range, 2)..minOf(range, 2))
            }
        }
    }

    @Test
    fun burnInShiftWandersOverTicks() {
        val seen = HashSet<Pair<Int, Int>>()
        for (tick in 0..24) {
            val s = HomePresentation.burnInShift(tick)
            seen.add(s.xDp to s.yDp)
        }
        assertTrue("shift must not be static", seen.size > 1)
    }

    @Test
    fun burnInCornerTargetOffsetIsAlwaysZero() {
        for (range in 0..5) {
            for (tick in -50..250) {
                assertEquals(0, HomePresentation.burnInShift(tick, range).cornerDp)
            }
        }
    }

    // ------------------------------------------------- G12/G13 pin persistence

    @Test
    fun pinPersistenceRoundTrip() {
        var saved: Set<String> = emptySet()
        val pins = ProjectPins(emptySet()) { saved = it }
        assertFalse(pins.isPinned("BedTimeStories"))
        assertTrue("toggle pins", pins.toggle("BedTimeStories"))
        assertTrue(pins.isPinned("BedTimeStories"))
        pins.set("DeskPet", true)
        pins.set("DeskPet", false)
        assertEquals(setOf("BedTimeStories"), pins.snapshot())

        // app restart: a new store over the persisted snapshot keeps the pins
        val reloaded = ProjectPins(saved) { saved = it }
        assertTrue(reloaded.isPinned("BedTimeStories"))
        assertFalse(reloaded.isPinned("DeskPet"))
        assertFalse("toggle unpins", reloaded.toggle("BedTimeStories"))
        assertEquals(emptySet<String>(), ProjectPins(saved) { saved = it }.snapshot())
    }
}
