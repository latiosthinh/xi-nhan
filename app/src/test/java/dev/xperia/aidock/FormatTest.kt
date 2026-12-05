package dev.xperia.aidock

import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.ui.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FormatTest {

    // ----------------------------------------------------------- countdown

    @Test
    fun countdownUnknownIsDash() {
        assertEquals("—", Format.countdown(null, 0L))
    }

    @Test
    fun countdownPastIsNow() {
        val now = 1_700_000_000_000L
        assertEquals("now", Format.countdown(now - 1_000L, now))
        assertEquals("now", Format.countdown(now, now))
    }

    @Test
    fun countdownPrecisionBuckets() {
        val now = 1_700_000_000_000L
        assertEquals("45s", Format.countdown(now + 45_000L, now))
        assertEquals("4m 12s", Format.countdown(now + 252_000L, now))
        assertEquals("1h 23m", Format.countdown(now + 5_000_000L, now))
        assertEquals("2d 4h", Format.countdown(now + 2 * 86_400_000L + 4 * 3_600_000L, now))
    }

    @Test
    fun countdownTicksEachSecondAtDisplayedPrecision() {
        val target = 1_700_000_000_000L + 61_000L
        val now = 1_700_000_000_000L
        assertEquals("1m 1s", Format.countdown(target, now))
        assertEquals("1m", Format.countdown(target, now + 1_000L))
        assertEquals("59s", Format.countdown(target, now + 2_000L))
    }

    // ------------------------------------------------------- compact hm

    @Test
    fun compactHmDropsTheSpace() {
        // G5 deviation from ui-spec examples ("4h 38m"): the tile title must
        // fit, so the hour+minute form is compact.
        assertEquals("4h38m", Format.hm(4, 38))
        assertEquals("1h14m", Format.hm(1, 14))
        assertEquals("111h", Format.hm(111, 35)) // 3-digit hours drop minutes
        assertEquals("1h", Format.hm(1, 0)) // no minutes -> just the hours
    }

    // -------------------------------------------------------------- tokens

    @Test
    fun tokenFormatting() {
        assertEquals("0", Format.tokens(0))
        assertEquals("999", Format.tokens(999))
        assertEquals("12.4k", Format.tokens(12_400))
        assertEquals("1.8M", Format.tokens(1_800_000))
        assertEquals("2.1B", Format.tokens(2_100_000_000))
        assertEquals("1k", Format.tokens(1_000))
    }

    // --------------------------------------------------------------- cost

    @Test
    fun costNullIsDashNotZero() {
        assertEquals("—", Format.cost(null))
        assertEquals("$0.00", Format.cost(0.0))
        assertEquals("$14.73", Format.cost(14.73))
    }

    // ------------------------------------------------------------ percent

    @Test
    fun percentFormatting() {
        assertEquals("62.5%", Format.percent(62.5))
        assertEquals("41.2%", Format.percent(41.2))
        assertEquals("88%", Format.percent(88.0))
        assertEquals("127.5%", Format.percent(127.5))
    }

    // --------------------------------------------------------------- ago

    @Test
    fun agoRelative() {
        val now = 1_700_000_000_000L
        assertEquals("just now", Format.ago(now - 5_000L, now))
        assertEquals("4m ago", Format.ago(now - 4 * 60_000L, now))
        assertEquals("3h ago", Format.ago(now - 3 * 3_600_000L, now))
        assertEquals("2d ago", Format.ago(now - 2 * 86_400_000L, now))
        assertEquals("—", Format.ago(null, now))
    }

    // ------------------------------------------------------ state badge

    @Test
    fun sessionStateBadgeMapping() {
        assertEquals("WORKING", Format.sessionBadge(SessionState.WORKING).label)
        assertEquals("WAITING", Format.sessionBadge(SessionState.WAITING).label)
        assertEquals("BACKGROUND", Format.sessionBadge(SessionState.BACKGROUND).label)
        assertEquals("IDLE", Format.sessionBadge(SessionState.IDLE).label)
        assertEquals("DONE", Format.sessionBadge(SessionState.DONE).label)
        assertEquals(Format.Tone.ACTIVE, Format.sessionBadge(SessionState.WORKING).tone)
        assertEquals(Format.Tone.WARN, Format.sessionBadge(SessionState.WAITING).tone)
        assertEquals(Format.Tone.ACTIVE, Format.sessionBadge(SessionState.BACKGROUND).tone)
        assertEquals(Format.Tone.IDLE, Format.sessionBadge(SessionState.IDLE).tone)
        assertEquals(Format.Tone.DONE, Format.sessionBadge(SessionState.DONE).tone)
    }

    // ------------------------------------------------ G27 compact durations

    @Test
    fun compactDurationWording() {
        assertEquals("40s", Format.compactDuration(40))
        assertEquals("5s", Format.compactDuration(5))
        assertEquals("0s", Format.compactDuration(0))
        assertEquals("1m 12s", Format.compactDuration(72))
        assertEquals("1m 05s", Format.compactDuration(65))
        assertEquals("2h 02m", Format.compactDuration(2 * 3600 + 2 * 60))
        assertEquals("2h 00m", Format.compactDuration(2 * 3600))
        assertEquals("10h 59m", Format.compactDuration(10 * 3600 + 59 * 60))
    }

    @Test
    fun compactRemainingIsMinuteGranularity() {
        assertEquals("27m", Format.compactRemaining(27 * 60))
        assertEquals("27m", Format.compactRemaining(27 * 60 + 59)) // floor
        assertEquals("1h 02m", Format.compactRemaining(3720))
        assertEquals("0m", Format.compactRemaining(0))
        assertEquals("0m", Format.compactRemaining(45)) // sub-minute reads 0m
        assertEquals("0m", Format.compactRemaining(-5))
    }

    // --------------------------------------------------------- rfc3339

    @Test
    fun hmDropsMinutesAtThreeDigitHours() {
        assertEquals("33h25m", Format.hm(33, 25))
        assertEquals("33h", Format.hm(33, 0))
        assertEquals("99h59m", Format.hm(99, 59))
        // 3-digit-hour minutes are noise and break the fixed tile box.
        assertEquals("116h", Format.hm(116, 4))
        assertEquals("100h", Format.hm(100, 0))
    }

    @Test
    fun parseRfc3339() {
        val ms = Format.parseRfc3339("2026-12-02T10:15:00Z")
        assertEquals(1796206500000L, ms)
        assertNull(Format.parseRfc3339(null))
        assertNull(Format.parseRfc3339(""))
        assertNull(Format.parseRfc3339("not a date"))
    }

    @Test
    fun parseRfc3339MemoReturnsIdenticalResults() {
        // Perf memo: hits, the offset form of the same instant, and misses all
        // repeat identically (misses are never cached).
        val a = Format.parseRfc3339("2026-12-02T10:15:00Z")
        assertEquals(a, Format.parseRfc3339("2026-12-02T12:15:00+02:00"))
        repeat(3) {
            assertEquals(a, Format.parseRfc3339("2026-12-02T10:15:00Z"))
            assertEquals(a, Format.parseRfc3339("2026-12-02T12:15:00+02:00"))
            assertNull(Format.parseRfc3339("not a date"))
            assertNull(Format.parseRfc3339(null))
        }
    }

    @Test
    fun parseRfc3339MemoStaysCorrectPastTheBound() {
        // Past the 512-entry bound the memo clears wholesale; results must not
        // change before or after. ".%03d" is milliseconds, so each string is
        // base + i ms.
        val base = Format.parseRfc3339("2026-12-02T10:15:00.000Z")!!
        for (i in 0 until 600) {
            assertEquals(base + i, Format.parseRfc3339("2026-12-02T10:15:00.%03dZ".format(i)))
        }
        assertEquals(base, Format.parseRfc3339("2026-12-02T10:15:00.000Z"))
    }
}
