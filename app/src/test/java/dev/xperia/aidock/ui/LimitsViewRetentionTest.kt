package dev.xperia.aidock.ui

import android.view.MotionEvent
import android.view.View
import dev.xperia.aidock.data.Bucket
import dev.xperia.aidock.data.Counts
import dev.xperia.aidock.data.Freshness
import dev.xperia.aidock.data.LimitWindow
import dev.xperia.aidock.data.Provider
import dev.xperia.aidock.data.ProviderState
import dev.xperia.aidock.data.Source
import dev.xperia.aidock.data.Totals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant

/**
 * F1/F6/F10 view behaviour: keyed cards/rows/groups are RETAINED across
 * rebinds (a data update never rebuilds and never jumps the pager), provider
 * membership changes reconcile structure while preserving the selected
 * provider, and a snapshot arriving mid-drag leaves the drag alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LimitsViewRetentionTest {

    private val nowMs = Instant.parse("2027-01-15T12:26:00Z").toEpochMilli()
    private val app get() = RuntimeEnvironment.getApplication()

    private fun iso(deltaMs: Long): String = Instant.ofEpochMilli(nowMs + deltaMs).toString()

    private fun lim(used: Double = 40.0, resetsAt: String? = iso(3_600_000)) = LimitWindow(
        kind = dev.xperia.aidock.data.LimitKind.FIVE_HOUR,
        usedPercent = used,
        resetsAt = resetsAt,
        label = "5h",
    )

    private fun provider(id: String, used: Double = 40.0) = Provider(
        id = id,
        displayName = id.replaceFirstChar { it.uppercase() },
        logoKey = id,
        petKey = id,
        sources = listOf(
            Source(
                id = "usage_api",
                label = "usage",
                freshness = Freshness(
                    lastSuccessAt = iso(-120_000),
                    lastAttemptAt = iso(-120_000),
                    stale = false,
                    error = null,
                ),
            ),
        ),
        limits = listOf(lim(used)),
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
        counts = Counts(0, 0, 0),
    )

    private fun limitsView(providers: List<Provider>): LimitsView =
        LimitsView(app).also { bind(it, providers) }

    private fun bind(view: LimitsView, providers: List<Provider>, atMs: Long = nowMs) {
        view.bind(providers, atMs, false)
        relayout(view)
    }

    private fun relayout(view: View) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, WIDTH, HEIGHT)
    }

    private fun motion(action: Int, x: Float, y: Float = HEIGHT / 2f, time: Long = 1_000L): MotionEvent =
        MotionEvent.obtain(time, time, action, x, y, 0)

    // ------------------------- unchanged data -> no rebuild, no view writes

    @Test
    fun rebindingSameProvidersKeepsEveryCardAndRow() {
        val view = limitsView(listOf(provider("claude"), provider("codex")))
        val cards = view.cardViews()
        val rows = view.rowViews("claude")

        // A data update (used% moved) + a pure rebind: structure is retained.
        bind(view, listOf(provider("claude", used = 55.0), provider("codex")))
        assertEquals(listOf("claude", "codex"), view.cardOrder())
        for (i in cards.indices) assertSame(cards[i], view.cardViews()[i])
        for (i in rows.indices) assertSame(rows[i], view.rowViews("claude")[i])

        bind(view, listOf(provider("claude", used = 55.0), provider("codex")))
        for (i in cards.indices) assertSame(cards[i], view.cardViews()[i])
    }

    // ------------- provider add/remove/reorder -> reconcile + page kept

    @Test
    fun providerReorderPreservesSelectedProviderAndItsViews() {
        val a = provider("claude")
        val b = provider("codex")
        val c = provider("gemini")
        val view = limitsView(listOf(a, b, c))
        val cardsById = view.cardOrder().zip(view.cardViews()).toMap()

        // Select the last provider (page 2), then reorder the providers.
        view.snapPager().scrollToPage(2)
        relayout(view)
        assertEquals(2, view.currentPage())

        bind(view, listOf(c, a, b))
        // Structure reconciled, but the SELECTED provider ("gemini") stayed:
        // it is now on page 0 and its card view was reused, not rebuilt.
        assertEquals(listOf("gemini", "claude", "codex"), view.cardOrder())
        assertEquals(0, view.currentPage())
        assertEquals(0, view.snapPager().scrollX)
        assertSame(cardsById["gemini"], view.cardViews()[0])
        assertSame(cardsById["claude"], view.cardViews()[1])
        assertSame(cardsById["codex"], view.cardViews()[2])
    }

    @Test
    fun providerInsertAndRemoveReconcileStructure() {
        val a = provider("claude")
        val b = provider("codex")
        val c = provider("gemini")
        val view = limitsView(listOf(a, b))
        val aCard = view.cardViews()[0]
        val bCard = view.cardViews()[1]

        // Insert: old cards kept, page keeps the selection.
        bind(view, listOf(a, b, c))
        assertEquals(listOf("claude", "codex", "gemini"), view.cardOrder())
        assertSame(aCard, view.cardViews()[0])
        assertSame(bCard, view.cardViews()[1])
        assertEquals(0, view.currentPage())

        // Remove the selection: page clamps, kept views survive.
        view.snapPager().scrollToPage(1)
        relayout(view)
        bind(view, listOf(a, c))
        assertEquals(listOf("claude", "gemini"), view.cardOrder())
        assertSame(aCard, view.cardViews()[0])
        assertEquals(1, view.currentPage())
    }

    @Test
    fun dataUpdateNeverRestoresThePage() {
        val view = limitsView(listOf(provider("claude"), provider("codex")))
        view.snapPager().scrollToPage(1)
        relayout(view)
        val scrollBefore = view.snapPager().scrollX
        assertEquals(1, view.currentPage())

        // Ordinary data update: page and scroll position are untouched —
        // and NOTHING is posted that could jump the pager.
        bind(view, listOf(provider("claude", used = 80.0), provider("codex", used = 10.0)))
        assertEquals(1, view.currentPage())
        assertEquals(scrollBefore, view.snapPager().scrollX)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals(scrollBefore, view.snapPager().scrollX)
    }

    // ------------------- update during a drag -> no interruption, no jump

    @Test
    fun snapshotDuringDragDoesNotInterruptOrJump() {
        val pager = limitsView(listOf(provider("claude"), provider("codex"))).snapPager()
        val downTime = System.nanoTime() / 1_000_000

        // Start a drag toward page 2 (finger moves left -> scroll grows).
        pager.onTouchEvent(motion(MotionEvent.ACTION_DOWN, 600f, time = downTime))
        pager.onTouchEvent(motion(MotionEvent.ACTION_MOVE, 400f, time = downTime + 30))
        val midScroll = pager.scrollX
        assertTrue("drag must scroll", midScroll > 0)

        // A snapshot lands mid-drag: no jump, no posted restore.
        val view = pager.parent as LimitsView
        bind(view, listOf(provider("claude", used = 77.0), provider("codex")))
        assertEquals(midScroll, pager.scrollX)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals("no posted jump while dragging", midScroll, pager.scrollX)

        // The drag itself is still live: the finger keeps moving.
        pager.onTouchEvent(motion(MotionEvent.ACTION_MOVE, 200f, time = downTime + 60))
        assertTrue("drag must continue", pager.scrollX > midScroll)

        // Release arms the ONE idle settle (drag/fling semantics kept).
        pager.onTouchEvent(motion(MotionEvent.ACTION_UP, 200f, time = downTime + 90))
        assertTrue(pager.isSettlePending())
    }

    // ------------------------------- bar group rows retained (F6)

    @Test
    fun barGroupRowsSurviveFieldOnlyUpdates() {
        val bar = LimitsBarView(app)
        val providers = listOf(provider("claude"), provider("codex"))
        bar.bind(providers, nowMs)
        val rows = bar.groupRowViews()

        // Single displayed field change + a session-only update: same rows.
        bar.bind(listOf(provider("claude", used = 61.0), provider("codex")), nowMs)
        assertEquals(listOf("claude", "codex"), bar.groupIds())
        for (i in rows.indices) assertSame(rows[i], bar.groupRowViews()[i])

        // Mode text + stroke write once (F6): no work when unchanged.
        bar.setLimitsMode(true)
        assertEquals("‹ Sessions", findText(bar, "‹ Sessions")?.text?.toString())
        bar.setLimitsMode(true)
        for (i in rows.indices) assertSame(rows[i], bar.groupRowViews()[i])
    }

    @Test
    fun barExpiryStylingIsAppliedOnce() {
        val bar = LimitsBarView(app)
        // A window whose reset passes between the two ticks.
        val p = provider("claude").copy(limits = listOf(lim(used = 40.0, resetsAt = iso(500))))
        bar.bind(listOf(p), nowMs)
        val value = findText(bar, "40%")
        assertTrue("pre-flip value shown", value != null)

        // The flip restyles the RETAINED cell in place.
        bar.tick(nowMs + 1_000)
        assertEquals("0%", value!!.text.toString())
        assertTrue(findText(bar, RESET_NOTE) != null)

        // Later ticks hold the frozen styling (applied exactly once).
        bar.tick(nowMs + 2_000)
        assertEquals("0%", value.text.toString())
        assertTrue(findText(bar, RESET_NOTE) != null)
    }

    private fun findText(root: View, s: String): android.widget.TextView? {
        if (root is android.widget.TextView && root.text?.toString() == s) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findText(root.getChildAt(i), s)?.let { return it }
            }
        }
        return null
    }

    private companion object {
        const val WIDTH = 640
        const val HEIGHT = 360
    }
}
