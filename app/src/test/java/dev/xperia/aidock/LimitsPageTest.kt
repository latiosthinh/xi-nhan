package dev.xperia.aidock

import dev.xperia.aidock.data.LimitKind
import dev.xperia.aidock.data.LimitWindow
import dev.xperia.aidock.data.SnapshotParser
import dev.xperia.aidock.ui.Theme
import dev.xperia.aidock.ui.avgLineText
import dev.xperia.aidock.ui.barChart
import dev.xperia.aidock.ui.clampSlide
import dev.xperia.aidock.ui.dayLetters
import dev.xperia.aidock.ui.fullInSeconds
import dev.xperia.aidock.ui.levelColor
import dev.xperia.aidock.ui.limitTitle
import dev.xperia.aidock.ui.meterRow
import dev.xperia.aidock.ui.nextSlide
import dev.xperia.aidock.ui.outlook
import dev.xperia.aidock.ui.prevSlide
import dev.xperia.aidock.ui.slideIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** Limits page pure logic (limits-proto): slide index, outlook, meter rows, bars. */
class LimitsPageTest {

    // 2027-01-15T12:26:00Z = 19:26 in Asia/Ho_Chi_Minh; a Friday.
    private val nowMs = Instant.parse("2027-01-15T12:26:00Z").toEpochMilli()
    private val zone: ZoneId = ZoneId.of("Asia/Ho_Chi_Minh")

    private fun iso(deltaMs: Long): String = Instant.ofEpochMilli(nowMs + deltaMs).toString()

    private fun lim(
        label: String,
        used: Double,
        resetsAt: String? = null,
        elapsed: Double? = null,
        windowSeconds: Double? = null,
        kind: LimitKind = LimitKind.FIVE_HOUR,
    ) = LimitWindow(
        kind = kind,
        usedPercent = used,
        resetsAt = resetsAt,
        label = label,
        windowSeconds = windowSeconds,
        elapsedPercent = elapsed,
    )

    // -------------------------------------------------- L2 slide index

    @Test
    fun clampSlideClampsIntoRange() {
        assertEquals(0, clampSlide(0, 3))
        assertEquals(2, clampSlide(2, 3))
        assertEquals(2, clampSlide(5, 3))
        assertEquals(0, clampSlide(-1, 3))
        assertEquals(0, clampSlide(3, 0))
    }

    @Test
    fun slideIndexIsNearestPage() {
        assertEquals(0, slideIndex(0, 100, 3))
        assertEquals(0, slideIndex(49, 100, 3))
        assertEquals(1, slideIndex(50, 100, 3))
        assertEquals(1, slideIndex(149, 100, 3))
        assertEquals(2, slideIndex(150, 100, 3))
        // out of range clamps; broken metrics never crash
        assertEquals(2, slideIndex(900, 100, 3))
        assertEquals(0, slideIndex(50, 0, 3))
        assertEquals(0, slideIndex(50, 100, 0))
    }

    @Test
    fun navigationClampsAtEnds() {
        assertEquals(1, nextSlide(0, 3))
        assertEquals(2, nextSlide(2, 3))
        assertEquals(0, prevSlide(0, 3))
        assertEquals(1, prevSlide(2, 3))
        assertEquals(0, nextSlide(0, 0))
        assertEquals(0, prevSlide(0, 0))
    }

    // -------------------------------------------------- outlook math

    @Test
    fun outlookPlentyLeft() {
        // 28% used at 55% elapsed -> projected 50.9%, 28 < 55-15
        val o = outlook(28.0, 55.0)
        assertEquals("Plenty left", o.text)
        assertEquals(Theme.TEXT2, o.color)
        assertEquals(50.909, o.projected!!, 0.01)
        assertFalse(o.hitsLimit)
    }

    @Test
    fun outlookOnPace() {
        // 48% used at 50% elapsed -> projected 96%, inside the pace band
        val o = outlook(48.0, 50.0)
        assertEquals("On pace", o.text)
        assertEquals(Theme.GREEN, o.color)
        assertEquals(96.0, o.projected!!, 0.01)
        assertFalse(o.hitsLimit)
    }

    @Test
    fun outlookBurningFast() {
        // no projection at zero elapsed; 30 > 0+8
        val o = outlook(30.0, 0.0)
        assertEquals("Burning fast", o.text)
        assertEquals(Theme.AMBER, o.color)
        assertNull(o.projected)
        assertFalse(o.hitsLimit)
    }

    @Test
    fun outlookRunsOut() {
        // 62% used at 43% elapsed -> projected 144%, hits the cap first
        val o = outlook(62.0, 43.0, fullIn = "2d 2h")
        assertEquals("Runs out in ~2d 2h", o.text)
        assertEquals(Theme.RED, o.color)
        assertEquals(144.186, o.projected!!, 0.01)
        assertTrue(o.hitsLimit)
        // no fullIn computable -> still red, shorter text
        assertEquals("Runs out", outlook(62.0, 43.0).text)
    }

    @Test
    fun outlookProjectionWinsOverPaceRules() {
        // 40 > 30+8 ("Burning fast" band) but projected 133 >= 100 first
        val o = outlook(40.0, 30.0)
        assertTrue(o.hitsLimit)
        assertTrue(o.text.startsWith("Runs out"))
    }

    @Test
    fun outlookUnknownElapsedHasNoProjectionOrStatus() {
        val o = outlook(28.0, null)
        assertEquals("", o.text)
        assertNull(o.projected)
        assertFalse(o.hitsLimit)
    }

    @Test
    fun outlookPaceBandBoundaries() {
        // Plenty left: used < elapsed - 15 (strict)
        assertEquals("Plenty left", outlook(34.9, 50.0).text)
        assertEquals("On pace", outlook(35.0, 50.0).text)
        // Burning fast: used > elapsed + 8 (strict); elapsed 0 has no projection
        assertEquals("On pace", outlook(8.0, 0.0).text)
        assertEquals("Burning fast", outlook(8.1, 0.0).text)
    }

    @Test
    fun fullInSecondsMatchesPaceProjection() {
        // T = (10000 * 0.25) * 50/50 = 2500s
        assertEquals(2500.0, fullInSeconds(50.0, 25.0, 10000.0)!!, 0.01)
        // T = (3600 * 0.8) * 5/95 = 151.6s
        assertEquals(151.578, fullInSeconds(95.0, 80.0, 3600.0)!!, 0.01)
        // never computable without usage/progress/window length
        assertNull(fullInSeconds(0.0, 25.0, 10000.0))
        assertNull(fullInSeconds(100.0, 25.0, 10000.0))
        assertNull(fullInSeconds(50.0, null, 10000.0))
        assertNull(fullInSeconds(50.0, 25.0, null))
    }

    @Test
    fun levelColorThresholdsFiftyAndEighty() {
        assertEquals(Theme.GREEN, levelColor(0.0))
        assertEquals(Theme.GREEN, levelColor(49.9))
        assertEquals(Theme.AMBER, levelColor(50.0))
        assertEquals(Theme.AMBER, levelColor(79.9))
        assertEquals(Theme.RED, levelColor(80.0))
        assertEquals(Theme.RED, levelColor(100.0))
    }

    // -------------------------------------------------- meter rows (G21)

    @Test
    fun expiredWindowIsResetEverywhere() {
        val row = meterRow(lim("5-hour", 92.0, iso(-60_000L), elapsed = 100.0), nowMs, zone)
        assertEquals("5-hour", row.title)
        assertEquals(0.0, row.usedPercent, 0.0001)
        assertEquals("0", row.usedText)
        assertEquals("reset", row.statusText)
        assertEquals("reset", row.resetsText)
        assertNull(row.projectedPercent)
        assertNull(row.pacePercent)
        assertEquals("", row.captionLeft)
        assertEquals("", row.captionRight)
        assertFalse(row.hitsLimit)
    }

    @Test
    fun unknownResetShowsDashAndNoProjection() {
        val row = meterRow(lim("5-hour", 28.0, resetsAt = null, elapsed = 55.0), nowMs, zone)
        assertEquals("—", row.resetsText)
        assertNull("no projection without a reset", row.projectedPercent)
        assertEquals("", row.captionRight)
        // pace status and the even-pace tick survive: they are window progress
        assertEquals("Plenty left", row.statusText)
        assertEquals(55.0, row.pacePercent!!, 0.0001)
        assertEquals("even pace 55%", row.captionLeft)
    }

    @Test
    fun activeRowAssemblesThePrototypeMeter() {
        val row = meterRow(
            lim("5-hour", 28.0, iso(2 * 3600_000L + 14 * 60_000L), elapsed = 55.0, windowSeconds = 18000.0),
            nowMs,
            zone,
        )
        assertEquals("28", row.usedText)
        assertEquals(Theme.GREEN, row.levelColor)
        assertEquals("Plenty left", row.statusText)
        assertEquals(Theme.TEXT2, row.statusColor)
        assertEquals("resets 21:40 · 2h 14m", row.resetsText)
        assertEquals(50.909, row.projectedPercent!!, 0.01)
        assertEquals(55.0, row.pacePercent!!, 0.0001)
        assertEquals("even pace 55%", row.captionLeft)
        assertEquals("~51% at reset", row.captionRight)
        assertEquals(Theme.TEXT3, row.captionRightColor)
        assertFalse(row.hitsLimit)
    }

    @Test
    fun runsOutRowHitsLimitWithFullIn() {
        val row = meterRow(
            lim("Weekly", 62.0, iso(3 * 86400_000L), elapsed = 43.0, windowSeconds = 604800.0, kind = LimitKind.WEEKLY),
            nowMs,
            zone,
        )
        assertTrue(row.statusText, row.statusText.startsWith("Runs out in ~"))
        assertEquals(Theme.RED, row.statusColor)
        assertTrue(row.hitsLimit)
        assertEquals(100.0, row.projectedPercent!!, 0.0001)
        assertEquals("limit hit before reset", row.captionRight)
        assertEquals(Theme.RED, row.captionRightColor)
    }

    @Test
    fun limitTitleFallsBackToKindLabel() {
        assertEquals("Fable", limitTitle(lim("Fable", 9.0)))
        assertEquals("5-hour", limitTitle(lim("5-hour", 34.0)))
        // blank wire label falls back to the G21 kind label
        assertEquals("5h", limitTitle(lim("  ", 34.0, kind = LimitKind.FIVE_HOUR)))
        assertEquals("Week", limitTitle(lim("", 52.0, kind = LimitKind.WEEKLY)))
    }

    @Test
    fun captionPercentagesAreIntegers() {
        // B7: "even pace 58%", never "58.3%" — elapsed can be fractional.
        val row = meterRow(
            lim("5-hour", 28.0, iso(2 * 3600_000L), elapsed = 58.2857, windowSeconds = 18000.0),
            nowMs,
            zone,
        )
        assertEquals("even pace 58%", row.captionLeft)
        // "~N% at reset" stays an integer too
        assertEquals("~48% at reset", row.captionRight)
    }

    @Test
    fun avgLineMatchesB11Exactly() {
        // B11: "avg $1.68/day · today above avg" / "avg $1.68/day · today below avg"
        assertEquals("avg $1.68/day · today above avg", avgLineText(1.68, 1.68))
        assertEquals("avg $1.68/day · today above avg", avgLineText(1.68, 2.17))
        assertEquals("avg $1.68/day · today below avg", avgLineText(1.68, 0.84))
        // money in the line has 2 decimals; no average -> empty
        assertEquals("avg $0.14/day · today below avg", avgLineText(0.142857, 0.1))
        assertEquals("avg $2.00/day", avgLineText(2.0, null))
        assertEquals("", avgLineText(null, 1.0))
    }

    // -------------------------------------------------- dayCosts parsing

    private fun providerOf(totalsJson: String): dev.xperia.aidock.data.Provider =
        SnapshotParser.parseSnapshot(
            """
            {"schemaVersion":1,"streamId":"x","revision":1,"observedAt":"2027-01-15T12:26:00Z",
             "providers":[{"id":"claude","displayName":"Claude","logoKey":"l","petKey":"k","state":"ok",
               "sources":[],"limits":[],"totals":$totalsJson}]}
            """.trimIndent(),
        ).providers[0]

    @Test
    fun dayCostsParseNumbersAndNulls() {
        val p = providerOf(
            """{"today":{"costUsd":2.17},"sevenDay":{"costUsd":11.78},
               "dayCosts":[1.42,1.88,null,2.31,1.75,1.29,2.17]}""",
        )
        val days = p.totals.dayCosts!!
        assertEquals(7, days.size)
        assertEquals(1.42, days[0]!!, 0.0001)
        assertNull("null = unpriced day", days[2])
        assertEquals(2.17, days[6]!!, 0.0001)
    }

    @Test
    fun dayCostsAbsentIsNullOrOldAgent() {
        assertNull(providerOf("""{"today":{"costUsd":1.0},"sevenDay":{"costUsd":2.0}}""").totals.dayCosts)
        assertNull(providerOf("""{"dayCosts":null}""").totals.dayCosts)
    }

    // -------------------------------------------------- bar chart geometry

    @Test
    fun barChartMaxAverageAndHeights() {
        val c = barChart(listOf(1.0, 2.0, null, 4.0, 0.0, 1.0, 3.0))
        assertEquals(4.0, c.max, 0.0001)
        assertEquals(11.0 / 7.0, c.avg, 0.0001)
        assertEquals(
            listOf(0.25, 0.5, 0.0, 1.0, 0.0, 0.25, 0.75),
            c.heights.map { (it * 1000).toLong() / 1000.0 },
        )
    }

    @Test
    fun barChartEmptyOrNullIsAllZeros() {
        for (c in listOf(barChart(null), barChart(emptyList()), barChart(List(7) { null }))) {
            assertEquals(0.0, c.max, 0.0001)
            assertEquals(0.0, c.avg, 0.0001)
            assertEquals(List(7) { 0.0 }, c.heights)
        }
    }

    @Test
    fun barChartShortSeriesKeepsTodayLast() {
        // fewer than 7 values: pad at the front, today stays the last bar
        val c = barChart(listOf(1.0, 2.0))
        assertEquals(2.0, c.max, 0.0001)
        assertEquals(3.0 / 7.0, c.avg, 0.0001)
        assertEquals(List(7) { 0.0 }.mapIndexed { i, _ -> if (i == 5) 0.5 else if (i == 6) 1.0 else 0.0 }, c.heights)
    }

    @Test
    fun dayLettersAreWeekdaysAroundToday() {
        // 2027-01-15 is a Friday -> Sat..Thu letters before it
        assertEquals(listOf("S", "S", "M", "T", "W", "T"), dayLetters(nowMs, zone))
        assertEquals(6, dayLetters(nowMs, zone).size)
    }
}
