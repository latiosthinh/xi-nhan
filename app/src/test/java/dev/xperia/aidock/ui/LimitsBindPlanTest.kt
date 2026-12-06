package dev.xperia.aidock.ui

import dev.xperia.aidock.data.Bucket
import dev.xperia.aidock.data.Freshness
import dev.xperia.aidock.data.LimitKind
import dev.xperia.aidock.data.LimitWindow
import dev.xperia.aidock.data.Provider
import dev.xperia.aidock.data.ProviderState
import dev.xperia.aidock.data.Source
import dev.xperia.aidock.data.Totals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * F1/F10 bind planning: the LimitsView applies EXACTLY the writes these plans
 * return — so an empty plan is proof of zero view writes and a stable
 * structure plan is proof of zero rebuilds.
 */
class LimitsBindPlanTest {

    // 2027-01-15T12:26:00Z = 19:26 in Asia/Ho_Chi_Minh; a Friday.
    private val nowMs = Instant.parse("2027-01-15T12:26:00Z").toEpochMilli()

    private fun iso(deltaMs: Long): String = Instant.ofEpochMilli(nowMs + deltaMs).toString()

    private fun lim(
        label: String = "5h",
        used: Double = 40.0,
        resetsAt: String? = iso(3_600_000),
        elapsed: Double? = 50.0,
        windowSeconds: Double? = 18_000.0,
        kind: LimitKind = LimitKind.FIVE_HOUR,
    ) = LimitWindow(
        kind = kind,
        usedPercent = used,
        resetsAt = resetsAt,
        label = label,
        windowSeconds = windowSeconds,
        elapsedPercent = elapsed,
    )

    private fun fields(window: LimitWindow, atMs: Long = nowMs): MeterFields =
        meterFields(meterRow(window, atMs))

    private fun provider(
        id: String,
        limits: List<LimitWindow> = listOf(lim()),
        lastSuccessAt: String? = iso(-120_000),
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
            dayCosts = listOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0),
        ),
        todayByModel = emptyList(),
        sessions = emptyList(),
        sessionTotal = null,
        planLabel = "Max",
        state = ProviderState.OK,
        petState = null,
        counts = dev.xperia.aidock.data.Counts(0, 0, 0),
    )

    // ------------------------------------- unchanged data -> zero writes

    @Test
    fun unchangedDataProducesNoStructuralChangeAndNoViewWrites() {
        // F1: same providers -> cards retained, page untouched.
        val structure = slideStructure(listOf("a", "b"), listOf("a", "b"), "b", 1)
        assertFalse("same providers must not reconcile", structure.changed)
        assertEquals(1, structure.page)

        // F1: same windows -> rows retained.
        val rows = reconcileRows(listOf("k1", "k2"), listOf("k1", "k2"))
        assertFalse(rows.changed)
        assertTrue(rows.drop.isEmpty())

        // F1: identical row fields -> zero writes.
        val f = fields(lim())
        assertTrue("unchanged row must write nothing", meterWrites(f, f).isEmpty())

        // F1: identical slide fields -> zero writes.
        val p = provider("a")
        val s = slideFields(p, nowMs, dimUpdated = false)
        assertTrue("unchanged slide must write nothing", slideWrites(s, s).isEmpty())
    }

    // ------------------------------------- single field -> only that write

    @Test
    fun changedSingleFieldWritesOnlyThatField() {
        val f = fields(lim(used = 40.0))
        assertEquals(
            setOf(MeterWrite.USED_TEXT),
            meterWrites(f, f.copy(usedText = "99")),
        )
        assertEquals(
            setOf(MeterWrite.LEVEL_COLOR),
            meterWrites(f, f.copy(levelColor = Theme.RED)),
        )
        assertEquals(
            setOf(MeterWrite.RESETS_TEXT),
            meterWrites(f, f.copy(resetsText = "resets 22:00 · 1h")),
        )
        assertEquals(
            setOf(MeterWrite.CAP_RIGHT),
            meterWrites(f, f.copy(capRight = "~55% at reset")),
        )
        // A display flip touching several coupled fields lists exactly those.
        assertEquals(
            setOf(MeterWrite.USED_TEXT, MeterWrite.USED_PERCENT, MeterWrite.LEVEL_COLOR),
            meterWrites(f, f.copy(usedText = "99", usedPercent = 99f, levelColor = Theme.RED)),
        )

        val s = slideFields(provider("a"), nowMs, dimUpdated = false)
        assertEquals(setOf(SlideWrite.TODAY), slideWrites(s, s.copy(todayText = "$1.00")))
        assertEquals(
            setOf(SlideWrite.UPDATED_DIM),
            slideWrites(s, s.copy(updatedDim = true)),
        )
    }

    // --------------------- provider add/remove/reorder -> reconcile + page

    @Test
    fun providerReorderReconcilesAndPreservesSelectedProvider() {
        // Selected "b" on page 1 survives a reorder to its new index.
        val r = slideStructure(listOf("a", "b", "c"), listOf("c", "b", "a"), "b", 1)
        assertTrue(r.changed)
        assertEquals(1, r.page)

        val r2 = slideStructure(listOf("a", "b", "c"), listOf("c", "a", "b"), "c", 2)
        assertEquals(0, r2.page)
    }

    @Test
    fun providerInsertAndRemoveReconcileAndClampThePage() {
        // Insert keeps the selection's index.
        val add = slideStructure(listOf("a", "b"), listOf("a", "b", "c"), "c", 1)
        assertTrue(add.changed)
        assertEquals(2, add.page)

        // Remove: the selection survives at its new index.
        val remove = slideStructure(listOf("a", "b", "c"), listOf("b", "c"), "b", 2)
        assertEquals(0, remove.page)

        // Selection gone: clamp the old page.
        val gone = slideStructure(listOf("a", "b", "c"), listOf("a", "c"), "b", 2)
        assertEquals(1, gone.page)

        // Window insert/remove reconciles rows by identity, keeping the rest.
        val insert = reconcileRows(listOf("k1", "k2"), listOf("k1", "k2", "k3"))
        assertTrue(insert.changed)
        assertTrue(insert.drop.isEmpty())
        assertEquals(listOf("k1", "k2", "k3"), insert.order)

        val drop = reconcileRows(listOf("k1", "k2", "k3"), listOf("k1", "k3"))
        assertTrue(drop.changed)
        assertEquals(listOf("k2"), drop.drop)
        assertEquals(listOf("k1", "k3"), drop.order)
    }

    // ----------------------------------------- expiry flip -> applied once

    @Test
    fun expiryFlipIsWrittenOnceAndThenSilent() {
        val window = lim(resetsAt = iso(10_000))
        val before = fields(window, nowMs)
        val flip = fields(window, nowMs + 11_000)

        // The flip is a real displayed change and lands exactly once.
        val writes = meterWrites(before, flip)
        assertTrue(writes.contains(MeterWrite.USED_TEXT))
        assertTrue(writes.contains(MeterWrite.STATUS_TEXT))
        assertTrue(writes.contains(MeterWrite.RESETS_TEXT))
        val again = meterWrites(flip, fields(window, nowMs + 12_000))
        assertTrue("expired styling must not reapply", again.isEmpty())
    }

    @Test
    fun tickingCountdownTouchesOnlyTheResetsCell() {
        val window = lim(resetsAt = iso(3_600_000))
        assertEquals(
            setOf(MeterWrite.RESETS_TEXT),
            meterWrites(fields(window, nowMs), fields(window, nowMs + 1_000)),
        )
    }

    // ------------------------- fresh timestamp, displayed value unchanged

    @Test
    fun freshTimestampWithUnchangedDisplayWritesNothing() {
        // "updated 2m ago" for both observations: only the RAW timestamp moved.
        val a = slideFields(provider("a", lastSuccessAt = iso(-120_000)), nowMs, false)
        val b = slideFields(provider("a", lastSuccessAt = iso(-135_000)), nowMs, false)
        assertEquals(a.updated, b.updated)
        assertTrue(slideWrites(a, b).isEmpty())
    }

    // ------------------------------------- window identity (row keying)

    @Test
    fun windowIdentitiesAreStableAndDeduplicated() {
        val l1 = lim(label = "5h")
        val l2 = lim(label = "Week", kind = LimitKind.WEEKLY)
        val l3 = lim(label = "5h") // same kind+label as l1
        val ids = windowIdentities(listOf(l1, l2, l3))
        assertEquals(3, ids.toSet().size)
        assertEquals(windowIdentity(l1), ids[0])
        assertEquals(windowIdentity(l2), ids[1])
        // Rebinding the same windows yields the same keys (rows retained).
        assertEquals(ids, windowIdentities(listOf(l1.copy(), l2.copy(), l3.copy())))
    }
}
