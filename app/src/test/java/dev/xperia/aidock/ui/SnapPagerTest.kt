package dev.xperia.aidock.ui

import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * F10 SnapPager mechanics: child widths apply ONLY on a width or membership
 * change (onMeasure used to rewrite every child every measure), and exactly
 * ONE idle-settle is armed across a scroll burst (scroll changes never remove
 * + re-enqueue it).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SnapPagerTest {

    private fun pager(cards: Int = 2): SnapPager =
        SnapPager(RuntimeEnvironment.getApplication()).also { p ->
            repeat(cards) { p.addCard(View(RuntimeEnvironment.getApplication())) }
            p.measure(
                View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
            )
            p.layout(0, 0, WIDTH, HEIGHT)
        }

    private fun childWidth(p: SnapPager, i: Int): Int {
        val inner = p.getChildAt(0) as LinearLayout
        return (inner.getChildAt(i).layoutParams as LinearLayout.LayoutParams).width
    }

    private fun motion(action: Int, x: Float, time: Long): MotionEvent =
        MotionEvent.obtain(time, time, action, x, HEIGHT / 2f, 0)

    // ------------------------- widths: real width/membership changes only

    @Test
    fun childWidthsApplyOnWidthAndMembershipChangesOnly() {
        val p = pager()
        assertEquals(WIDTH, childWidth(p, 0))
        assertEquals(WIDTH, childWidth(p, 1))

        // Same width, same membership: a re-measure must NOT rewrite the
        // children (the marker survives — old onMeasure reset it).
        val inner = p.getChildAt(0) as LinearLayout
        (inner.getChildAt(0).layoutParams as LinearLayout.LayoutParams).width = 123
        p.measure(
            View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
        )
        assertEquals("same-width measure rewrites nothing", 123, childWidth(p, 0))

        // A REAL width change re-applies every child width.
        p.measure(
            View.MeasureSpec.makeMeasureSpec(WIDTH + 100, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
        )
        assertEquals(WIDTH + 100, childWidth(p, 0))
        assertEquals(WIDTH + 100, childWidth(p, 1))

        // A membership change re-applies too.
        (inner.getChildAt(0).layoutParams as LinearLayout.LayoutParams).width = 77
        p.addCard(View(RuntimeEnvironment.getApplication()))
        p.measure(
            View.MeasureSpec.makeMeasureSpec(WIDTH + 100, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY),
        )
        assertEquals(WIDTH + 100, childWidth(p, 0))
    }

    // ------------------------------- ONE settle across a scroll burst

    @Test
    fun scrollBurstKeepsOneIdleSettleArmed() {
        val p = pager()
        val downTime = 1_000L

        p.onTouchEvent(motion(MotionEvent.ACTION_DOWN, 600f, downTime))
        p.onTouchEvent(motion(MotionEvent.ACTION_MOVE, 400f, downTime + 10))
        assertTrue(p.isSettlePending())

        // More scroll changes while the settle is armed: it is never removed
        // and re-enqueued — still exactly the one pending settle.
        repeat(8) { i ->
            p.onTouchEvent(motion(MotionEvent.ACTION_MOVE, 380f - 20 * i, downTime + 20 + i))
            assertTrue("settle stays armed through the burst", p.isSettlePending())
        }
        p.onTouchEvent(motion(MotionEvent.ACTION_UP, 200f, downTime + 200))
        assertTrue(p.isSettlePending())

        // Quiet period passes -> the settle runs once and disarms.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertFalse(p.isSettlePending())
    }

    @Test
    fun dragStartCancelsTheSettleAndNoJumpLandsDuringTheDrag() {
        val p = pager()
        p.scrollToPage(1)
        p.layout(0, 0, WIDTH, HEIGHT)
        assertEquals(WIDTH, p.scrollX)

        // A pending settle from the restore must never fire mid-drag.
        p.onTouchEvent(motion(MotionEvent.ACTION_DOWN, 300f, 2_000L))
        p.onTouchEvent(motion(MotionEvent.ACTION_MOVE, 500f, 2_010L))
        val mid = p.scrollX
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals("no settle jump under the finger", mid, p.scrollX)
    }

    private companion object {
        const val WIDTH = 400
        const val HEIGHT = 200
    }
}
