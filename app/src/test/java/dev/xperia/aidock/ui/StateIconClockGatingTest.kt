package dev.xperia.aidock.ui

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * U2 icon clock gating: only visibly-animating icons join the shared
 * [StateIconTicker]. Static glyphs and hidden panes must cost ZERO clock
 * callbacks and zero redraws; BACKGROUND cursors wake at their blink boundary
 * instead of being polled every frame.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StateIconClockGatingTest {

    private val created = ArrayList<StateIconView>(4)

    @After
    fun tearDown() {
        // The ticker is a singleton: drop whatever this test left registered.
        for (v in created) StateIconTicker.unregister(v)
        created.clear()
        java.security.Security.removeProvider("Conscrypt")
        java.security.Security.removeProvider("BC")
    }

    /** Counts its own redraws so hidden icons can be proven silent. */
    private class CountingIconView(context: Context, icon: StateIcon) : StateIconView(context, icon) {
        var invalidations = 0
        override fun invalidate() {
            invalidations++
            super.invalidate()
        }
    }

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun icon(activity: Activity, icon: StateIcon): CountingIconView =
        CountingIconView(activity, icon).also { created.add(it) }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun staticOnlyScreenRunsZeroIconClockCallbacks() {
        val a = activity()
        val parent = FrameLayout(a)
        parent.addView(icon(a, StateIcon.IDLE))
        parent.addView(icon(a, StateIcon.NEEDS_YOU))
        a.setContentView(parent)

        val clock0 = StateIconTicker.clockCallbacks()
        idle(1_000)
        assertEquals("static glyphs must not tick the clock", 0, StateIconTicker.clockCallbacks() - clock0)
        assertEquals(0, StateIconTicker.activeCount())
        assertFalse(StateIconTicker.isRunning())
    }

    @Test
    fun hiddenWorkingIconProducesZeroCallbacksAndInvalidations() {
        val a = activity()
        val parent = FrameLayout(a)
        parent.visibility = View.GONE // hidden pane
        val v = icon(a, StateIcon.WORKING)
        parent.addView(v)
        a.setContentView(parent)
        settle()

        val clock0 = StateIconTicker.clockCallbacks()
        val inv0 = v.invalidations
        idle(500)
        assertEquals("hidden icon must not tick the clock", 0, StateIconTicker.clockCallbacks() - clock0)
        assertEquals("hidden icon must not redraw", 0, v.invalidations - inv0)
        assertEquals(0, StateIconTicker.activeCount())
        assertFalse(StateIconTicker.isRunning())
    }

    @Test
    fun workingIconTicksWhileVisibleAndZeroAfterVisibilityChange() {
        val a = activity()
        val parent = FrameLayout(a)
        val v = icon(a, StateIcon.WORKING)
        parent.addView(v)
        a.setContentView(parent)

        val clock0 = StateIconTicker.clockCallbacks()
        idle(100)
        assertTrue("visible working icon must tick", StateIconTicker.clockCallbacks() > clock0)

        parent.visibility = View.GONE // hidden pane
        val clock1 = StateIconTicker.clockCallbacks()
        idle(500)
        assertEquals("zero clock callbacks while hidden", 0, StateIconTicker.clockCallbacks() - clock1)

        parent.visibility = View.VISIBLE // visible again -> re-register
        val clock2 = StateIconTicker.clockCallbacks()
        idle(100)
        assertTrue("clock resumes when visible again", StateIconTicker.clockCallbacks() > clock2)
    }

    @Test
    fun detachUnregistersAndReattachReregisters() {
        val a = activity()
        val parent = FrameLayout(a)
        val v = icon(a, StateIcon.WORKING)
        parent.addView(v)
        a.setContentView(parent)

        val clock0 = StateIconTicker.clockCallbacks()
        idle(100)
        assertTrue(StateIconTicker.clockCallbacks() > clock0)

        parent.removeView(v) // detach (overlay / removal)
        val clock1 = StateIconTicker.clockCallbacks()
        idle(500)
        assertEquals("zero clock callbacks while detached", 0, StateIconTicker.clockCallbacks() - clock1)

        parent.addView(v) // attached again -> re-register
        val clock2 = StateIconTicker.clockCallbacks()
        idle(100)
        assertTrue("clock resumes after re-attach", StateIconTicker.clockCallbacks() > clock2)
    }

    @Test
    fun glyphSwitchToStaticUnregistersAndBackReRegisters() {
        val a = activity()
        val parent = FrameLayout(a)
        val v = icon(a, StateIcon.WORKING)
        parent.addView(v)
        a.setContentView(parent)

        val clock0 = StateIconTicker.clockCallbacks()
        idle(100)
        assertTrue(StateIconTicker.clockCallbacks() > clock0)

        v.icon = StateIcon.IDLE // static glyph -> off the clock
        val clock1 = StateIconTicker.clockCallbacks()
        idle(500)
        assertEquals("zero clock callbacks for a static glyph", 0, StateIconTicker.clockCallbacks() - clock1)

        v.icon = StateIcon.WORKING // animated again -> back on the clock
        val clock2 = StateIconTicker.clockCallbacks()
        idle(100)
        assertTrue("clock resumes for an animated glyph", StateIconTicker.clockCallbacks() > clock2)
    }

    @Test
    fun cursorWakesAtBlinkBoundaryNotEveryFrame() {
        val a = activity()
        val parent = FrameLayout(a)
        val v = icon(a, StateIcon.BACKGROUND)
        parent.addView(v)
        a.setContentView(parent)

        val now = SystemClock.uptimeMillis()
        val scheduled = StateIconTicker.nextCursorWakeUptime()
        assertEquals("wake scheduled at the blink boundary", cursorNextFlipUptime(now), scheduled)

        settle()
        val clock0 = StateIconTicker.clockCallbacks()
        val inv0 = v.invalidations
        idle(scheduled - SystemClock.uptimeMillis() - 1)
        assertEquals("no per-frame polls before the boundary", 0, StateIconTicker.clockCallbacks() - clock0)
        assertEquals(0, v.invalidations - inv0)

        idle(2)
        assertEquals("exactly one clock callback at the boundary", 1, StateIconTicker.clockCallbacks() - clock0)
        assertEquals("cursor flips once at the boundary", 1, v.invalidations - inv0)

        val next = StateIconTicker.nextCursorWakeUptime()
        assertEquals(cursorNextFlipUptime(scheduled), next)
        idle(next - SystemClock.uptimeMillis() + 1)
        assertEquals("one clock callback per blink boundary", 2, StateIconTicker.clockCallbacks() - clock0)
    }
}

/**
 * The shipped animation parameters must stay bit-identical: same 2.4 s loop,
 * same 1 Hz blink, same phase maths (no visual change from clock gating).
 */
class StateIconAnimationParamsTest {

    @Test
    fun rotationPulseAndBlinkParametersUnchanged() {
        assertEquals(2_400L, WORKING_TURN_MS)
        assertEquals(500L, CURSOR_BLINK_MS)
        assertEquals(0f, workingRotationDeg(0L), 0.001f)
        assertEquals(90f, workingRotationDeg(600L), 0.001f)
        assertEquals(180f, workingRotationDeg(1_200L), 0.001f)
        assertEquals(0f, workingRotationDeg(2_400L), 0.001f) // wraps
        assertEquals(1.0f, workingScale(0L), 0.001f)
        assertEquals(0.9f, workingScale(1_200L), 0.001f)
        for (ms in 0L..2_400L step 50L) {
            val s = workingScale(ms)
            assertTrue("scale $s at $ms out of range", s in 0.9f..1.0f)
        }
        assertTrue(cursorOn(0L))
        assertTrue(cursorOn(499L))
        assertFalse(cursorOn(500L))
        assertFalse(cursorOn(999L))
        assertTrue(cursorOn(1_000L))
    }

    @Test
    fun cursorNextFlipHitsBlinkBoundary() {
        assertEquals(500L, cursorNextFlipUptime(0L))
        assertEquals(500L, cursorNextFlipUptime(1L))
        assertEquals(500L, cursorNextFlipUptime(499L))
        assertEquals(1_000L, cursorNextFlipUptime(500L))
        assertEquals(1_500L, cursorNextFlipUptime(1_001L))
    }
}
