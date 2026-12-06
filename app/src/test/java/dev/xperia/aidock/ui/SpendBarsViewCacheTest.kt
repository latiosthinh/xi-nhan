package dev.xperia.aidock.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SpendBarsView redraw cost (finding 8): setters diff the displayed result and
 * skip unchanged updates, and onDraw reuses chart geometry, measured label
 * widths, the dash effect and per-bar shaders — recomputed only when size or
 * displayed data changes. All pure JVM.
 */
class SpendBarsViewCacheTest {

    private val costs = listOf(1.0, 2.0, null, 4.0, 5.0, 6.0, 7.0)
    private val labels = listOf("M", "T", "W", "T", "F", "S", "S")

    private fun state(today: String = "7.00") = BarsDrawState(
        dayCosts = costs,
        accent = Theme.TEXT,
        labels = labels,
        avgText = "avg 4.25",
        todayText = today,
    )

    /** Deterministic fake metrics; every layout test measures through it. */
    private fun measure(text: String, sizePx: Float, bold: Boolean): Float {
        val w = text.length * sizePx * 0.5f
        return if (bold) w + 1f else w
    }

    private fun layout(
        width: Int = 700,
        height: Int = 120,
        density: Float = 3f,
        state: BarsDrawState = state(),
    ): BarsLayout? = barsLayout(width, height, density, state, fontTop = -18f, fontBottom = 5f, measure = ::measure)

    // (a) an identical update does not invalidate

    @Test
    fun identicalUpdateDoesNotInvalidate() {
        val gate = DrawGate(state())
        assertFalse(gate.update(state())) // fresh lists, same content
        assertEquals(0, gate.invalidations)

        val fresh = DrawGate<BarsDrawState>()
        fresh.update(state())
        fresh.update(state())
        assertEquals(1, fresh.invalidations)
    }

    // (b) a countdown-only change does not invalidate

    @Test
    fun countdownOnlyChangeDoesNotInvalidate() {
        // "updated 2m ago" ticks once a minute; the bars' result is unchanged.
        val bars = BarsFields(costs, Theme.TEXT, labels, "avg 4.25", "7.00")
        val before = SlideFields("Claude", "Pro", "updated 2m ago", false, "7.00", "25.00", "avg 4.25", bars)
        val after = before.copy(updated = "updated 1m ago")
        assertEquals(setOf(SlideWrite.UPDATED_TEXT), slideWrites(before, after))

        val gate = DrawGate(BarsDrawState(bars.dayCosts, bars.accent, bars.labels, bars.avgText, bars.todayText))
        val next = after.bars
        assertFalse(gate.update(BarsDrawState(next.dayCosts, next.accent, next.labels, next.avgText, next.todayText)))
        assertEquals(0, gate.invalidations)
    }

    // (c) a real change invalidates exactly once

    @Test
    fun realChangeInvalidatesExactlyOnce() {
        val gate = DrawGate(state())
        assertTrue(gate.update(state(today = "8.00")))
        assertEquals(1, gate.invalidations)
        assertFalse(gate.update(state(today = "8.00")))
        assertEquals(1, gate.invalidations)
    }

    // ------------------------- chart geometry: recompute only on key change

    @Test
    fun chartGeometryRecomputesOnlyWhenSizeOrDisplayedDataChanges() {
        val cache = KeyedCache<BarsKey, BarsLayout?> { key ->
            barsLayout(
                width = key.widthPx,
                height = key.heightPx,
                density = Float.fromBits(key.densityBits),
                state = key.state,
                fontTop = -18f,
                fontBottom = 5f,
                measure = ::measure,
            )
        }
        val k = BarsKey(700, 120, 3f.toBits(), state())

        cache.get(k)
        cache.get(k)
        cache.get(k)
        assertEquals(1, cache.computes)

        cache.get(k.copy(heightPx = 130)) // size change
        cache.get(k.copy(heightPx = 130))
        assertEquals(2, cache.computes)

        cache.get(k.copy(state = state(today = "8.00"))) // displayed data change
        cache.get(k.copy(state = state(today = "8.00")))
        assertEquals(3, cache.computes)

        cache.get(k) // back to the original key: a real change again
        assertEquals(4, cache.computes)
    }

    @Test
    fun barShadersRebuildOnlyWhenRectOrColourChange() {
        val slots = ShaderSlots<BarShaderKey>(7)
        val key = BarShaderKey(10, 20, Theme.TAB_DISABLED)
        assertTrue(slots.needsRebuild(0, key))
        assertFalse(slots.needsRebuild(0, key))
        assertTrue(slots.needsRebuild(0, BarShaderKey(10, 30, Theme.TAB_DISABLED))) // height change
        assertFalse(slots.needsRebuild(0, BarShaderKey(10, 30, Theme.TAB_DISABLED)))
        assertTrue(slots.needsRebuild(0, BarShaderKey(10, 30, Theme.AMBER))) // colour change
        assertEquals(3, slots.rebuilds)
    }

    @Test
    fun labelOnlyChangeLeavesBarShaderKeysAlone() {
        // The static bars draw independently of the labels: a today-text change
        // must not move a bar rect or rebuild a fade shader.
        val before = layout(state = state(today = "7.00"))!!
        val after = layout(state = state(today = "8.00"))!!
        assertEquals(before.bars.map { it.box }, after.bars.map { it.box })

        fun key(b: BarBox) = BarShaderKey(
            b.top.toBits(),
            b.bottom.toBits(),
            b.color,
        )
        val slots = ShaderSlots<BarShaderKey>(7)
        before.bars.forEachIndexed { i, e -> slots.needsRebuild(i, key(e.box)) }
        val rebuilds = slots.rebuilds
        after.bars.forEachIndexed { i, e -> slots.needsRebuild(i, key(e.box)) }
        assertEquals(rebuilds, slots.rebuilds)
    }

    // -------------------------------------------------- cached layout shape

    @Test
    fun layoutMatchesTheSevenDayGeometry() {
        val l = layout()!!
        assertEquals(36f, l.top, 1e-3f) // TOP_DP 12 dp at density 3
        assertEquals(120f - 13.333f * 3f, l.base, 1e-3f) // BOTTOM_DP
        assertEquals(120f - 6f, l.labelBaseline, 1e-3f) // LABEL_BASE_DP
        assertEquals(100f, l.slot, 0f) // 700 / 7
        assertEquals(minOf(10.667f * 3f, 34f), l.barW, 1e-3f) // BAR_MAX_DP cap
        assertEquals(3.999f, l.dashA, 1e-3f) // DASH_A_DP
        assertEquals(8.001f, l.dashB, 1e-3f) // DASH_B_DP
        assertEquals(2.001f, l.lineWidth, 1e-3f) // LINE_W_DP

        assertEquals(7, l.bars.size)
        // Today is the tallest (7.0 of max 7.0): it reaches the chart top.
        assertEquals(l.top, l.bars[6].box.top, 1e-3f)
        assertEquals(Theme.TEXT, l.bars[6].box.color)
        assertEquals(Theme.TAB_DISABLED, l.bars[0].box.color)
        // Unpriced day draws the minimum bar.
        assertEquals(l.base - 1.333f * 3f, l.bars[2].box.top, 1e-3f)

        // avg (25/7 of max 7) sits mid-chart, with its pad and label.
        assertNotNull(l.avgY)
        assertEquals(l.base - (l.base - l.top) * (25f / 49f), l.avgY!!, 1e-3f)
        assertNotNull(l.avgPad)
        assertNotNull(l.avgText)
    }

    @Test
    fun measuredLabelWidthsArePartOfTheCachedLayout() {
        // Fake measure: len * size * 0.5, +1 when bold. Avg label "avg 4.25"
        // is not bold, at CHART_LABEL_DP (20 px at density 3).
        val l = layout()!!
        val tw = 8 * 20f * 0.5f
        val pad = 1.333f * 3f
        assertEquals(0f, l.avgPad!!.left, 0f)
        assertEquals(tw + 2 * pad, l.avgPad!!.right, 1e-4f)
        assertEquals(pad, l.avgText!!.x, 1e-4f)

        // Today's value is bold: its x is centred on the bar with the +1.
        val t = l.bars[6].valueText!!
        val cw = 4 * ((22f / 3f) * 3f) * 0.5f + 1f // CAPTION_DP 22/3 dp -> 22 px
        assertEquals(700f / 7f * 6.5f - cw / 2f, t.x, 1e-3f)
    }

    @Test
    fun degenerateSizesDrawNothing() {
        assertNull(layout(width = 0))
        assertNull(layout(height = 10)) // base <= top
    }
}
