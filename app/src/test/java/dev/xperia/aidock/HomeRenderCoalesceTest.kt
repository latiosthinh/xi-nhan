package dev.xperia.aidock

import dev.xperia.aidock.ui.BindGate
import dev.xperia.aidock.ui.HomePresentation
import dev.xperia.aidock.ui.RenderCoalescer
import dev.xperia.aidock.ui.StateIcon
import dev.xperia.aidock.ui.VisibilityGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F6 render coalescing + summary segment planning (pure). The activity posts
 * exactly one render when [RenderCoalescer.request] says so, and the summary
 * strip applies exactly the planned writes.
 */
class HomeRenderCoalesceTest {

    // ------------------------------------------------- render coalescer

    @Test
    fun snapshotBurstSchedulesOneRender() {
        val c = RenderCoalescer()
        assertTrue("first request posts", c.request())
        assertFalse("second request is absorbed", c.request())
        assertFalse("tenth request is absorbed", c.request())
        c.fired()
        assertTrue("next burst posts again", c.request())
    }

    @Test
    fun gestureFlushDropsThePendingRender() {
        val c = RenderCoalescer()
        c.request()
        assertTrue("flush cancels the pending post", c.flush())
        assertFalse("nothing left to cancel", c.flush())
        // The gesture render itself happened; a new snapshot may post again.
        assertTrue(c.request())
    }

    @Test
    fun connectionCallbackDoesNotStackRenders() {
        val c = RenderCoalescer()
        assertTrue(c.request()) // snapshot
        assertFalse(c.request()) // connection flap in the same burst
        assertFalse(c.request()) // second connection flap
    }

    // ------------------------------------------------- summary segments

    private fun group(icon: StateIcon?, text: String, desc: String = text) =
        HomePresentation.SummaryGroup(icon, text, desc)

    @Test
    fun unchangedSummaryIsSilent() {
        val groups = listOf(group(StateIcon.WORKING, "2", "2 working"))
        val plan = HomePresentation.summaryPlan(groups, groups)
        assertFalse(plan.rebuild)
        assertTrue(plan.textWrites.isEmpty())
        assertTrue(plan.descWrites.isEmpty())
    }

    @Test
    fun countChangeTouchesOnlyThatSegmentsText() {
        val prev = listOf(
            group(StateIcon.WORKING, "2", "2 working"),
            group(StateIcon.IDLE, "5", "5 idle"),
        )
        val next = listOf(
            group(StateIcon.WORKING, "3", "3 working"),
            group(StateIcon.IDLE, "5", "5 idle"),
        )
        val plan = HomePresentation.summaryPlan(prev, next)
        assertFalse("a count change must not recreate icons/labels", plan.rebuild)
        assertEquals(setOf(0), plan.textWrites)
        assertEquals(setOf(0), plan.descWrites)
    }

    @Test
    fun iconShapeChangeRebuilds() {
        val prev = listOf(group(StateIcon.WORKING, "2"))
        val next = listOf(
            group(StateIcon.WORKING, "2"),
            group(StateIcon.IDLE, "1"),
        )
        assertTrue(HomePresentation.summaryPlan(prev, next).rebuild)

        val swapped = listOf(group(StateIcon.IDLE, "2"))
        assertTrue(HomePresentation.summaryPlan(prev, swapped).rebuild)
    }

    // ------------------------------------------------------ bind gate (F2)

    @Test
    fun projectTapInsideTheFormer950msGateIsNotSuppressed() {
        val gate = BindGate(950L)
        assertTrue("a data bind lands", gate.allowData(1_000L))
        assertFalse("a second data bind inside the 950 ms gap is coalesced", gate.allowData(1_500L))
        // The project drill-in is an interaction: it consumes the latest state
        // at once, even inside the gap the data binds see.
        assertTrue("the project tap is never suppressed", gate.allowNav(1_600L))
        assertTrue("navigation stays immediate on the next gesture too", gate.allowNav(1_620L))
        assertFalse("data binds are coalesced again after the navigation", gate.allowData(1_700L))
    }

    // ------------------------------------------------ visibility gate (F11)

    @Test
    fun expiryWhileAPaneIsHiddenDoesNotWriteHiddenViews() {
        val gate = VisibilityGate()
        assertFalse("first activation has nothing to catch up", gate.setVisible(true))
        assertTrue("a visible render writes", gate.allowRender())
        gate.setVisible(false) // paused home / pane away
        assertFalse("an expiry while hidden must not write hidden views", gate.allowRender())
        assertFalse("a second hidden event stays silent too", gate.allowRender())
        assertTrue("returning fires exactly one catch-up render", gate.setVisible(true))
        assertFalse("the catch-up is never doubled", gate.setVisible(true))
        assertTrue("and the next render writes again", gate.allowRender())
    }
}
