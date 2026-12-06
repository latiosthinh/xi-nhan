package dev.xperia.aidock

import dev.xperia.aidock.ui.Format
import dev.xperia.aidock.ui.SessionPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F11 perf: the tick re-arm floor behind
 * [dev.xperia.aidock.ui.HomeActivity.nextTickDelayMs]. A display boundary
 * already in the past (work lease / idle sleep / limit reset crossed) is
 * "due now, already handled by this tick" and must never busy-spin the main
 * thread at 1 ms; every composed delay is clamped to
 * [SessionPresentation.MIN_TICK_MS]. [tickDelay] mirrors the production
 * composition exactly: min over [SessionPresentation.boundaryDelayMs] terms
 * and the label helpers' outputs, then [SessionPresentation.clampTickMs] at
 * the return. Future boundaries still schedule exactly up to themselves.
 */
class HomeTickDelayTest {

    private val nowMs = 1_700_000_000_000L
    private val capMs = 60_000L // HomeActivity.MAX_TICK_MS — the 60 s cap

    /** Production composition of HomeActivity.nextTickDelayMs(). */
    private fun tickDelay(capMs: Long, vararg boundaryInMs: Long): Long {
        var delay = capMs
        for (b in boundaryInMs) delay = minOf(delay, SessionPresentation.boundaryDelayMs(b))
        return SessionPresentation.clampTickMs(delay)
    }

    // ------------------------------------------------- past boundaries

    @Test
    fun workingLeaseLongPastNeverRearmsSubFrame() {
        // WORKING session 10 min old: the 60 s lease crossed 9 min ago.
        val ts = nowMs - 10 * 60_000L
        val d = tickDelay(capMs, ts + SessionPresentation.WORK_LEASE_MS - nowMs)
        assertTrue("got $d", d >= SessionPresentation.MIN_TICK_MS)
    }

    @Test
    fun idleSleepLongPastNeverRearmsSubFrame() {
        // IDLE session 2 h old: the 60 min sleep point crossed 1 h ago.
        val ts = nowMs - 2 * 60 * 60_000L
        val d = tickDelay(capMs, ts + SessionPresentation.IDLE_SLEEP_MS - nowMs)
        assertTrue("got $d", d >= SessionPresentation.MIN_TICK_MS)
    }

    @Test
    fun limitResetLongPastNeverRearmsSubFrame() {
        // Limit window whose reset is 2.5 h in the past.
        val d = tickDelay(capMs, Format.countdownChangeMs(-2_500_000L - 3_600_000L))
        assertTrue("got $d", d >= SessionPresentation.MIN_TICK_MS)
    }

    @Test
    fun negativeOrZeroRemainingNeverRearmsSubFrame() {
        val d = tickDelay(
            capMs,
            0L, -1L, -9_999_999L,
            Format.countdownChangeMs(0L),
            Format.countdownChangeMs(-5_000L),
            Format.compactRemainingChangeMs(0L),
            Format.compactRemainingChangeMs(-5_000L),
            SessionPresentation.boundaryDelayMs(Long.MIN_VALUE),
        )
        assertTrue("got $d", d >= SessionPresentation.MIN_TICK_MS)
    }

    // ------------------------------------------------- future boundaries

    @Test
    fun futureBoundarySchedulesExactlyUpToIt() {
        // WORKING session 30 s old: lease crossing exactly 30 s away.
        val ts = nowMs - 30_000L
        assertEquals(
            30_000L,
            tickDelay(capMs, ts + SessionPresentation.WORK_LEASE_MS - nowMs),
        )
        // A plain future boundary is honoured exactly (well above the floor).
        assertEquals(5_000L, tickDelay(capMs, 5_000L))
        assertEquals(5_000L, SessionPresentation.boundaryDelayMs(5_000L))
    }

    @Test
    fun futureBoundaryBelowFloorIsFloored() {
        // Mandated clamp: a sub-frame future boundary waits one normal step.
        assertEquals(SessionPresentation.MIN_TICK_MS, tickDelay(capMs, 100L))
    }

    @Test
    fun futureBoundaryBeyondTheCapStaysAtTheCap() {
        assertEquals(capMs, tickDelay(capMs, 120_000L))
    }

    // ------------------------------------------------- label helper audit

    @Test
    fun pastLabelBoundariesReturnAtLeastOneTickStep() {
        val past = longArrayOf(-1L, -60_000L, Long.MIN_VALUE)
        for (p in past) {
            val terms = listOf(
                Format.agoChangeMs(p),
                Format.countdownChangeMs(p),
                Format.compactDurationChangeMs(p),
                Format.compactRemainingChangeMs(p),
                SessionPresentation.tileAgoChangeMs(p),
                SessionPresentation.turnChangeMs(p),
            )
            for (t in terms) assertTrue("input $p -> $t", t >= SessionPresentation.MIN_TICK_MS)
        }
    }

    @Test
    fun futureLabelBoundariesStillScheduleExactly() {
        // Unchanged visible-label scheduling for future boundaries.
        assertEquals(30_000L, Format.agoChangeMs(30_000L))
        assertEquals(1_000L, Format.countdownChangeMs(45_000L))
        assertEquals(500L, Format.compactDurationChangeMs(500L))
        assertEquals(45_000L, Format.compactRemainingChangeMs(45_000L))
        assertEquals(500L, SessionPresentation.tileAgoChangeMs(500L))
        assertEquals(1_000L, SessionPresentation.turnChangeMs(30_000L))
    }
}
