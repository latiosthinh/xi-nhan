package dev.xperia.aidock.ui

import dev.xperia.aidock.data.Bucket
import dev.xperia.aidock.data.Counts
import dev.xperia.aidock.data.Freshness
import dev.xperia.aidock.data.LimitKind
import dev.xperia.aidock.data.LimitWindow
import dev.xperia.aidock.data.Provider
import dev.xperia.aidock.data.ProviderState
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.data.Source
import dev.xperia.aidock.data.Totals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * F6 bar bind planning: LimitsBarView applies EXACTLY the writes these plans
 * return — a quiet delta is proof of zero view writes, and the group keys
 * (provider ids) are the only structure.
 */
class LimitsBarBindPlanTest {

    private val nowMs = Instant.parse("2027-01-15T12:26:00Z").toEpochMilli()
    private val zone: ZoneId = ZoneId.of("Asia/Ho_Chi_Minh")

    private fun iso(deltaMs: Long): String = Instant.ofEpochMilli(nowMs + deltaMs).toString()

    private fun lim(
        label: String = "5h",
        used: Double = 40.0,
        resetsAt: String? = iso(3_600_000),
        kind: LimitKind = LimitKind.FIVE_HOUR,
    ) = LimitWindow(
        kind = kind,
        usedPercent = used,
        resetsAt = resetsAt,
        label = label,
    )

    private fun sess(id: String) = Session(
        opaqueId = id,
        project = "p",
        state = SessionState.WORKING,
        lastActivity = "",
        model = null,
        tokens = null,
    )

    private fun provider(
        id: String,
        limits: List<LimitWindow> = listOf(lim()),
        sessions: List<Session> = emptyList(),
        lastSuccessAt: String? = iso(-45 * 60_000),
    ) = Provider(
        id = id,
        displayName = id.replaceFirstChar { it.uppercase() },
        logoKey = id,
        petKey = id,
        sources = listOf(
            Source(
                id = "usage_api",
                label = "usage",
                freshness = Freshness(
                    lastSuccessAt = lastSuccessAt,
                    lastAttemptAt = lastSuccessAt,
                    stale = false,
                    error = null,
                ),
            ),
        ),
        limits = limits,
        totals = Totals(
            today = Bucket(1, 2, 3, 4, 12.5),
            sevenDay = Bucket(1, 2, 3, 4, 70.0),
        ),
        todayByModel = emptyList(),
        sessions = sessions,
        sessionTotal = null,
        planLabel = "Max",
        state = ProviderState.OK,
        petState = null,
        counts = Counts(0, 0, 0),
    )

    /** The exact fields pipeline the bar bind uses. */
    private fun groupFields(p: Provider): BarGroupFields = barGroupFields(
        barGroup(p.displayName, p.limits, nowMs, providerLimitsStatus(p, nowMs), zone),
    )

    // ------------------------------------- unchanged data -> zero writes

    @Test
    fun unchangedGroupProducesQuietDelta() {
        val f = groupFields(provider("claude"))
        val delta = barGroupWrites(f, f)
        assertTrue("unchanged group must write nothing", delta.quiet)
    }

    @Test
    fun firstBindRebuildsThenStaysSilent() {
        val f = groupFields(provider("claude"))
        val first = barGroupWrites(null, f)
        assertTrue(first.rebuild)
        assertTrue(barGroupWrites(f, f.copy()).quiet)
    }

    // ------------------------------------- single field -> only that write

    @Test
    fun changedSingleFieldWritesOnlyThatField() {
        val f = groupFields(provider("claude", limits = listOf(lim(used = 40.0))))
        val changed = f.copy(
            cells = listOf(f.cells[0].copy(value = "41%")),
        )
        val delta = barGroupWrites(f, changed)
        assertTrue(!delta.rebuild)
        assertTrue(delta.row.isEmpty())
        assertEquals(setOf(BarCellWrite.VALUE), delta.cells[0])

        val descOnly = f.copy(desc = "Claude 5h 41% 1h")
        assertEquals(setOf(BarWrite.DESC), barGroupWrites(f, descOnly).row)
    }

    @Test
    fun cellCountChangeIsAStructuralChange() {
        val f = groupFields(provider("claude", limits = listOf(lim())))
        val two = groupFields(provider("claude", limits = listOf(lim(), lim(label = "Week", kind = LimitKind.WEEKLY))))
        assertTrue(barGroupWrites(f, two).rebuild)
    }

    // ------------------- session-only update -> zero bar structure changes

    @Test
    fun sessionOnlyUpdateCausesZeroBarWritesAndNoStructureChange() {
        val a = provider("claude", sessions = listOf(sess("s1")))
        val b = provider("claude", sessions = listOf(sess("s1"), sess("s2")))
        assertEquals(listOf(a.id), listOf(b.id)) // keys identical -> no structure work
        assertTrue(
            "session-only update must write nothing",
            barGroupWrites(groupFields(a), groupFields(b)).quiet,
        )
    }

    // ------------------------- fresh timestamp, displayed value unchanged

    @Test
    fun freshTimestampWithUnchangedDisplayWritesNothing() {
        // Both observations render the same "as of 19:15" marker (minute
        // precision) although the raw timestamps differ.
        val a = groupFields(provider("claude", lastSuccessAt = iso(-45 * 60_000)))
        val b = groupFields(provider("claude", lastSuccessAt = iso(-45 * 60_000 + 20_000)))
        assertEquals(a.asOf, b.asOf)
        assertTrue("displayed-equal timestamp must write nothing", barGroupWrites(a, b).quiet)
    }

    // ----------------------------------------- expiry flip -> applied once

    @Test
    fun expiryFlipIsAppliedOnce() {
        val resetMs = nowMs + 5_000
        val running = barTickPlan(alreadyExpired = false, lastCountdown = null, resetMs = resetMs, nowMs = nowMs)
        assertEquals(false, running.expire)

        // Flip: styling is applied exactly once.
        val flip = barTickPlan(alreadyExpired = false, lastCountdown = running.countdown, resetMs = resetMs, nowMs = nowMs + 6_000)
        assertEquals(true, flip.expire)

        // Every later tick is silent.
        val again = barTickPlan(alreadyExpired = true, lastCountdown = RESET_NOTE, resetMs = resetMs, nowMs = nowMs + 7_000)
        assertEquals(false, again.expire)
        assertEquals(null, again.countdown)
    }

    @Test
    fun unchangedCountdownIsNotRewritten() {
        val resetMs = nowMs + 3_600_000
        val first = barTickPlan(false, null, resetMs, nowMs)
        assertEquals(limitCountdown(resetMs, nowMs), first.countdown)
        val repeat = barTickPlan(false, first.countdown, resetMs, nowMs)
        assertEquals(false, repeat.expire)
        assertEquals(null, repeat.countdown)
    }
}
