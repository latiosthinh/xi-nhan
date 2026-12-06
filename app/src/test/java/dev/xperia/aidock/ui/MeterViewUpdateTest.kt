package dev.xperia.aidock.ui

import dev.xperia.aidock.data.LimitKind
import dev.xperia.aidock.data.LimitWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

/**
 * MeterView redraw cost (finding 4): setters diff a normalised drawn state, so
 * an identical update and a countdown-only tick produce zero meter draws while
 * a real change invalidates exactly once. Glow bitmap bounds and cache are pure
 * here too — no Robolectric.
 */
class MeterViewUpdateTest {

    // 2027-01-15T12:26:00Z; resetsAt is 5 minutes out so the countdown shows
    // seconds and therefore ticks on every 1 s update.
    private val nowMs = Instant.parse("2027-01-15T12:26:00Z").toEpochMilli()
    private val zone = ZoneOffset.UTC

    private fun iso(deltaMs: Long): String = Instant.ofEpochMilli(nowMs + deltaMs).toString()

    private fun lim() = LimitWindow(
        kind = LimitKind.FIVE_HOUR,
        usedPercent = 42.0,
        resetsAt = iso(300_000),
        label = "5h",
        windowSeconds = 3_600.0,
        elapsedPercent = 30.0,
    )

    /** The only fields the meter paints (mirrors the LimitsView call sites). */
    private fun drawState(r: MeterRow): MeterDrawState = meterDrawState(
        r.usedPercent.toFloat(),
        r.projectedPercent?.toFloat(),
        r.pacePercent?.toFloat(),
        r.levelColor,
        r.hitsLimit,
    )

    // (a) an identical update does not invalidate

    @Test
    fun identicalUpdateDoesNotInvalidate() {
        val s = meterDrawState(42f, 100f, 30f, Theme.GREEN, true)
        val gate = DrawGate(s)
        assertFalse(gate.update(s))
        assertEquals(0, gate.invalidations)

        // On a cold gate the first update costs one; the repeat costs zero.
        val fresh = DrawGate<MeterDrawState>()
        fresh.update(s)
        fresh.update(meterDrawState(42f, 100f, 30f, Theme.GREEN, true))
        assertEquals(1, fresh.invalidations)
    }

    // (b) a countdown-only change does not invalidate

    @Test
    fun countdownOnlyChangeDoesNotInvalidate() {
        val window = lim()
        val before = meterRow(window, nowMs, zone)
        val after = meterRow(window, nowMs + 1_000, zone)
        assertNotEquals("countdown must tick", before.resetsText, after.resetsText)

        val gate = DrawGate(drawState(before))
        assertFalse(gate.update(drawState(after)))
        assertEquals("countdown-only tick must not redraw", 0, gate.invalidations)

        // The bind plan agrees: the tick writes only the resets cell.
        assertEquals(
            setOf(MeterWrite.RESETS_TEXT),
            meterWrites(meterFields(before), meterFields(after)),
        )
    }

    // (c) a real change invalidates exactly once

    @Test
    fun realChangeInvalidatesExactlyOnce() {
        val gate = DrawGate(meterDrawState(42f, 100f, 30f, Theme.GREEN, true))
        assertTrue(gate.update(meterDrawState(43f, 100f, 30f, Theme.GREEN, true)))
        assertEquals(1, gate.invalidations)
        // The identical follow-up stays silent.
        assertFalse(gate.update(meterDrawState(43f, 100f, 30f, Theme.GREEN, true)))
        assertEquals(1, gate.invalidations)
    }

    // ------------------------------------------- normalised drawn state

    @Test
    fun outOfRangeValuesNormaliseToTheSameDrawnState() {
        assertEquals(
            meterDrawState(100f, 100f, 100f, Theme.GREEN, false),
            meterDrawState(150f, 250f, 120f, Theme.GREEN, false),
        )
        assertEquals(
            meterDrawState(0f, null, null, Theme.GREEN, false),
            meterDrawState(-5f, null, null, Theme.GREEN, false),
        )
    }

    @Test
    fun realRowChangeInvalidatesExactlyOnce() {
        val window = lim()
        val before = meterRow(window, nowMs, zone)
        val after = meterRow(window.copy(usedPercent = 43.0), nowMs, zone)
        val gate = DrawGate(drawState(before))
        assertTrue(gate.update(drawState(after)))
        assertEquals(1, gate.invalidations)
    }

    // ------------------------------------------------- glow bitmap box

    @Test
    fun glowBoxCoversTheBlurSupportOnEverySide() {
        val radius = 72f // 24 dp at density 3
        val sigma = radius * 0.57735f + 0.5f
        val pad = kotlin.math.ceil(3.5f * sigma) + 1f
        val box = glowBox(inset = 7f, top = 72f, bottom = 90f, usedX = 300f, blurRadiusPx = radius)
        assertTrue(box.left <= 7f - pad)
        assertTrue(box.top <= 72f - pad)
        assertTrue(box.right >= 300f + pad)
        assertTrue(box.bottom >= 90f + pad)
        assertTrue(box.width > 0 && box.height > 0)
    }

    @Test
    fun glowBoxGrowsWithTheFillExtent() {
        val radius = 72f
        val narrow = glowBox(7f, 72f, 90f, 200f, radius)
        val wide = glowBox(7f, 72f, 90f, 300f, radius)
        assertTrue(wide.right > narrow.right)
        assertEquals(narrow.left, wide.left)
        assertEquals(narrow.top, wide.top)
        assertEquals(narrow.bottom, wide.bottom)
    }

    @Test
    fun glowCacheIsBoundedAndHonoursRecency() {
        val cache = BoundedLru<GlowKey, String>(2)
        val k1 = GlowKey(100, 40, 3, 0x407EE2A8.toInt(), 10)
        val k2 = GlowKey(100, 40, 3, 0x407EE2A8.toInt(), 20)
        val k3 = GlowKey(100, 40, 3, 0x407EE2A8.toInt(), 30)
        cache[k1] = "a"
        cache[k2] = "b"
        assertEquals("a", cache[k1]) // k1 now most recent
        cache[k3] = "c"
        assertEquals(2, cache.size)
        assertEquals("a", cache[k1])
        assertEquals(null, cache[k2]) // eldest evicted
        assertEquals("c", cache[k3])
    }
}
