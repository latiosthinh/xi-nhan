package dev.xperia.aidock

import dev.xperia.aidock.data.NotificationItem
import dev.xperia.aidock.data.NotificationKind
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.ui.ScreenStates
import dev.xperia.aidock.ui.ScreenStates.EmptyState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class ScreenStatesTest {

    private fun notif(
        kind: NotificationKind = NotificationKind.WAITING,
        project: String = "X",
        activity: String? = "Bash: gradlew assembleDebug",
    ) = NotificationItem(
        id = "n1",
        providerId = "claude",
        sessionId = "sess-1",
        project = project,
        kind = kind,
        occurredAt = "2026-12-03T19:31:00Z",
        activity = activity,
    )

    private data class Row(
        val hasToken: Boolean,
        val reachable: Boolean,
        val hasCache: Boolean,
        val hasSessions: Boolean,
        val expected: EmptyState,
    )

    @Test
    fun emptyStatePrecedenceFullTruthTable() {
        val rows = listOf(
            Row(true, true, true, true, EmptyState.NONE),
            Row(true, true, true, false, EmptyState.NO_SESSIONS),
            Row(true, true, false, true, EmptyState.NONE),
            Row(true, true, false, false, EmptyState.NO_SESSIONS),
            Row(true, false, true, true, EmptyState.NONE),
            // G25.3: offline + cache keeps last-good tiles even when the
            // hasSessions flag is wrong — never NO_SESSIONS off the wire.
            Row(true, false, true, false, EmptyState.NONE),
            Row(true, false, false, true, EmptyState.WAITING_FOR_PC),
            Row(true, false, false, false, EmptyState.WAITING_FOR_PC),
            Row(false, true, true, true, EmptyState.NOT_CONNECTED),
            Row(false, true, true, false, EmptyState.NOT_CONNECTED),
            Row(false, true, false, true, EmptyState.NOT_CONNECTED),
            Row(false, true, false, false, EmptyState.NOT_CONNECTED),
            Row(false, false, true, true, EmptyState.NOT_CONNECTED),
            Row(false, false, true, false, EmptyState.NOT_CONNECTED),
            Row(false, false, false, true, EmptyState.NOT_CONNECTED),
            Row(false, false, false, false, EmptyState.NOT_CONNECTED),
        )
        for (r in rows) {
            assertEquals(
                "token=${r.hasToken} reachable=${r.reachable} cache=${r.hasCache} sessions=${r.hasSessions}",
                r.expected,
                ScreenStates.emptyState(r.hasToken, r.reachable, r.hasCache, r.hasSessions),
            )
        }
    }

    @Test
    fun emptyStateCopy() {
        assertEquals("Not connected", EmptyState.NOT_CONNECTED.title)
        assertEquals("Pairing token missing. Run Install-Dock on the PC.", EmptyState.NOT_CONNECTED.hint)
        assertEquals("Waiting for DESK-PC", EmptyState.WAITING_FOR_PC.title)
        assertEquals("Start the dock agent on the PC.", EmptyState.WAITING_FOR_PC.hint)
        assertEquals("No Claude sessions yet", EmptyState.NO_SESSIONS.title)
        assertEquals("Start Claude Code on the PC.", EmptyState.NO_SESSIONS.hint)
    }

    @Test
    fun offlineStripComposition() {
        // 12:43Z = 19:43 in Asia/Ho_Chi_Minh: spec "data from 19:31" is local wall time.
        val nowMs = Instant.parse("2026-12-03T12:43:00Z").toEpochMilli()
        assertEquals("Offline", ScreenStates.OFFLINE_LABEL)
        assertEquals(
            "data from 19:31 · reconnecting",
            ScreenStates.offlineDetail(12 * 60_000L, nowMs, ZoneId.of("Asia/Ho_Chi_Minh")),
        )
        assertEquals(
            "data from 12:31 · reconnecting",
            ScreenStates.offlineDetail(12 * 60_000L, nowMs, ZoneOffset.UTC),
        )
    }

    @Test
    fun bannerStrings() {
        assertEquals(
            "X needs your approval",
            ScreenStates.bannerTitle(notif(kind = NotificationKind.WAITING, project = "X")),
        )
        assertEquals(
            "X finished",
            ScreenStates.bannerTitle(notif(kind = NotificationKind.FINISHED, project = "X")),
        )
        assertEquals("Bash: gradlew assembleDebug", ScreenStates.bannerDetail(notif()))
        assertEquals("", ScreenStates.bannerDetail(notif(activity = null)))
    }

    @Test
    fun historicalEventsNeverAnnounce() {
        assertTrue(ScreenStates.shouldAnnounce(false))
        assertFalse(ScreenStates.shouldAnnounce(true))
    }

    private fun sess() = Session("s1", "X", SessionState.IDLE, "t", null, null)

    @Test
    fun offlineCacheWithSessionsKeepsTiles() {
        // offline + cache with sessions -> NONE (tiles kept), never NO_SESSIONS
        val has = ScreenStates.hasSessions(listOf(sess()), sessionTotal = 0)
        assertTrue(has) // non-empty list beats sessionTotal = 0 (the ?: chain bug)
        assertEquals(EmptyState.NONE, ScreenStates.emptyState(true, false, true, has))
    }

    @Test
    fun offlineCacheWithSessionTotalOnlyKeepsTiles() {
        // offline + cache with sessionTotal > 0 but empty capped list -> NONE
        val has = ScreenStates.hasSessions(emptyList(), sessionTotal = 3)
        assertTrue(has)
        assertEquals(EmptyState.NONE, ScreenStates.emptyState(true, false, true, has))
    }

    @Test
    fun onlineGenuinelyEmptyShowsNoSessions() {
        val has = ScreenStates.hasSessions(emptyList(), sessionTotal = null)
        assertFalse(has)
        assertEquals(EmptyState.NO_SESSIONS, ScreenStates.emptyState(true, true, true, has))
    }

    @Test
    fun offlineWithoutCacheWaitsForPc() {
        assertEquals(EmptyState.WAITING_FOR_PC, ScreenStates.emptyState(true, false, false, false))
    }

    @Test
    fun hasSessionsIsListNonEmptyOrSessionTotalPositive() {
        assertTrue(ScreenStates.hasSessions(listOf(sess()), null))
        assertTrue(ScreenStates.hasSessions(listOf(sess()), 0))
        assertTrue(ScreenStates.hasSessions(emptyList(), 1))
        assertFalse(ScreenStates.hasSessions(emptyList(), null))
        assertFalse(ScreenStates.hasSessions(emptyList(), 0))
    }
}
