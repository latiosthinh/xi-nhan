package dev.xperia.aidock.ui

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import android.widget.FrameLayout
import dev.xperia.aidock.data.ClawdManifest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Clawd clock gating (Robolectric): only visible, drawable, advancing
 * creatures join [ClawdTicker] — hidden or fully-covered ones cost ZERO
 * clock callbacks and zero invalidations. Also pins the frame index sequence
 * and the 25 ms phase split (views.size % 2) and the banner rule: a showing
 * banner animates, a hidden banner contributes zero clock callbacks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClawdClockGatingTest {

    private val created = ArrayList<ClawdView>(4)

    @After
    fun tearDown() {
        // The ticker is a singleton: drop whatever this test left registered.
        for (v in created) ClawdTicker.detach(v)
        created.clear()
    }

    /** Counts its own redraws so hidden/covered creatures can be proven silent. */
    private class CountingClawd(context: Context) : ClawdView(context) {
        var invalidations = 0
        override fun postInvalidateOnAnimation() {
            invalidations++
            super.postInvalidateOnAnimation()
        }
    }

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    /** clawd-idle-living numbers (scale 2, 38x26, torso (19, 13)) without the asset decode. */
    private fun entry(loop: Boolean = true, frames: Int = 4): ClawdFrameCache.Entry {
        val m = ClawdManifest(
            frameWidth = 38,
            frameHeight = 26,
            fps = 20,
            frameCount = frames,
            columns = 2,
            loop = loop,
            atlas = "frames.png",
            scale = 2,
            body = ClawdManifest.Body(4, 6, 30, 18),
            crop = ClawdManifest.Crop(-2f, 3f, 19f, 13f),
            anchor = ClawdManifest.Anchor(19f, 13f),
        )
        return ClawdFrameCache.Entry(Bitmap.createBitmap(76, 52, Bitmap.Config.ARGB_8888), m)
    }

    private fun layout(root: View, w: Int, h: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
    }

    private fun creature(a: Activity): CountingClawd = CountingClawd(a).also { created.add(it) }

    @Test
    fun hiddenCreatureProducesZeroCallbacksAndInvalidations() {
        val a = activity()
        val root = FrameLayout(a)
        root.visibility = View.GONE // hidden pane
        val clawd = creature(a)
        root.addView(clawd)
        a.setContentView(root)
        layout(root, 200, 200)
        clawd.onEntryReady(entry())

        assertEquals(0, ClawdTicker.registeredParticipants())
        val c0 = ClawdTicker.clockCallbacks()
        val inv0 = clawd.invalidations
        ClawdTicker.advanceForTest(50)
        ClawdTicker.advanceForTest(50)
        assertEquals(0L, ClawdTicker.clockCallbacks() - c0)
        assertEquals(inv0, clawd.invalidations)
        assertFalse(ClawdTicker.isRunning()) // self-stops with no participant
    }

    @Test
    fun coveredCreatureProducesZeroCallbacksAndInvalidations() {
        val a = activity()
        val root = FrameLayout(a)
        val clawd = creature(a)
        root.addView(clawd)
        val cover = View(a).apply { setBackgroundColor(Color.RED) }
        root.addView(cover, FrameLayout.LayoutParams(200, 200)) // later child draws on top
        a.setContentView(root)
        layout(root, 200, 200)
        clawd.onEntryReady(entry())

        assertEquals(0, ClawdTicker.registeredParticipants())
        val c0 = ClawdTicker.clockCallbacks()
        val inv0 = clawd.invalidations
        ClawdTicker.advanceForTest(50)
        ClawdTicker.advanceForTest(50)
        assertEquals(0L, ClawdTicker.clockCallbacks() - c0)
        assertEquals(inv0, clawd.invalidations)
    }

    @Test
    fun partiallyVisibleCreatureBehindBannerKeepsAnimating() {
        val a = activity()
        val root = FrameLayout(a)
        val clawd = creature(a)
        root.addView(clawd)
        // banner-sized strip: covers only the top of the creature
        val cover = View(a).apply { setBackgroundColor(Color.RED) }
        root.addView(cover, FrameLayout.LayoutParams(200, 50))
        a.setContentView(root)
        layout(root, 200, 200)
        clawd.onEntryReady(entry())

        assertEquals(1, ClawdTicker.registeredParticipants())
        val c0 = ClawdTicker.clockCallbacks()
        ClawdTicker.advanceForTest(50)
        assertEquals(1L, ClawdTicker.clockCallbacks() - c0)
    }

    @Test
    fun translucentCoverDoesNotPauseTheCreature() {
        val a = activity()
        val root = FrameLayout(a)
        val clawd = creature(a)
        root.addView(clawd)
        val fade = View(a).apply {
            setBackgroundColor(Color.RED)
            alpha = 0.5f // banner mid-fade: creature is partially visible
        }
        root.addView(fade, FrameLayout.LayoutParams(200, 200))
        a.setContentView(root)
        layout(root, 200, 200)
        clawd.onEntryReady(entry())

        assertEquals(1, ClawdTicker.registeredParticipants())
        val c0 = ClawdTicker.clockCallbacks()
        ClawdTicker.advanceForTest(50)
        assertEquals(1L, ClawdTicker.clockCallbacks() - c0)
    }

    @Test
    fun visibleCreatureTicksWhileVisibleAndStopsWhenCoveredOrDetached() {
        val a = activity()
        val root = FrameLayout(a)
        val clawd = creature(a)
        root.addView(clawd)
        val cover = View(a).apply {
            visibility = View.GONE
            setBackgroundColor(Color.RED)
        }
        root.addView(cover, FrameLayout.LayoutParams(200, 200))
        a.setContentView(root)
        layout(root, 200, 200)
        clawd.onEntryReady(entry())

        // visible: one delivery per clock pass, redraw on frame change only
        assertEquals(1, ClawdTicker.registeredParticipants())
        val inv0 = clawd.invalidations
        val c0 = ClawdTicker.clockCallbacks()
        ClawdTicker.advanceForTest(0) // frame 0
        ClawdTicker.advanceForTest(10) // still frame 0 at 20 fps
        ClawdTicker.advanceForTest(40) // frame 1
        assertEquals(3L, ClawdTicker.clockCallbacks() - c0)
        assertEquals(2, clawd.invalidations - inv0)

        // covered by a full-screen overlay: zero callbacks, zero invalidations
        cover.visibility = View.VISIBLE
        layout(root, 200, 200) // GONE children size up only on the next layout pass
        root.viewTreeObserver.dispatchOnGlobalLayout() // overlay appeared -> layout pass
        assertEquals(0, ClawdTicker.registeredParticipants())
        val c1 = ClawdTicker.clockCallbacks()
        val inv1 = clawd.invalidations
        ClawdTicker.advanceForTest(50)
        ClawdTicker.advanceForTest(50)
        assertEquals(0L, ClawdTicker.clockCallbacks() - c1)
        assertEquals(inv1, clawd.invalidations)
        assertFalse(ClawdTicker.isRunning())

        // overlay hides: resumes
        cover.visibility = View.GONE
        root.viewTreeObserver.dispatchOnGlobalLayout()
        assertEquals(1, ClawdTicker.registeredParticipants())
        val c2 = ClawdTicker.clockCallbacks()
        ClawdTicker.advanceForTest(50)
        assertEquals(1L, ClawdTicker.clockCallbacks() - c2)

        // detached: stops for good
        root.removeView(clawd)
        assertEquals(0, ClawdTicker.registeredParticipants())
        val c3 = ClawdTicker.clockCallbacks()
        ClawdTicker.advanceForTest(50)
        assertEquals(0L, ClawdTicker.clockCallbacks() - c3)
    }

    @Test
    fun terminalFrameLeavesTheClock() {
        val a = activity()
        val root = FrameLayout(a)
        val clawd = creature(a)
        root.addView(clawd)
        a.setContentView(root)
        layout(root, 200, 200)
        clawd.onEntryReady(entry(loop = false, frames = 2))

        ClawdTicker.advanceForTest(0) // frame 0
        ClawdTicker.advanceForTest(50) // frame 1 = terminal: redraws once, then leaves
        assertEquals(1, clawd.lastFrameIndex)
        assertEquals(0, ClawdTicker.registeredParticipants())
        assertFalse(ClawdTicker.isRunning())
        val c0 = ClawdTicker.clockCallbacks()
        val inv0 = clawd.invalidations
        ClawdTicker.advanceForTest(50)
        ClawdTicker.advanceForTest(50)
        assertEquals(0L, ClawdTicker.clockCallbacks() - c0) // terminal frame not visited
        assertEquals(inv0, clawd.invalidations)
    }

    @Test
    fun frameIndexSequenceUnchanged() {
        val a = activity()
        val root = FrameLayout(a)
        val clawd = creature(a)
        root.addView(clawd)
        a.setContentView(root)
        layout(root, 200, 200)
        clawd.onEntryReady(entry())
        assertEquals(0L, clawd.phaseMs) // first participant: phase group 0

        ClawdTicker.advanceForTest(0)
        assertEquals(0, clawd.lastFrameIndex)
        // 20 fps x 4 looping frames, sampled every 50 ms: unchanged shipped sequence
        val seq = intArrayOf(1, 2, 3, 0, 1, 2, 3, 0)
        for (i in seq.indices) {
            ClawdTicker.advanceForTest(50)
            assertEquals("frame at ${i * 50 + 50} ms", seq[i], clawd.lastFrameIndex)
        }
    }

    @Test
    fun phaseSplit25msUnchanged() {
        val a = activity()
        val root = FrameLayout(a)
        val v1 = creature(a)
        val v2 = creature(a)
        root.addView(v1)
        root.addView(v2)
        a.setContentView(root)
        layout(root, 200, 200)
        v1.onEntryReady(entry())
        v2.onEntryReady(entry())
        // two phase groups 25 ms apart: views.size % 2 * 25 ms
        assertEquals(0L, v1.phaseMs)
        assertEquals(25L, v2.phaseMs)

        ClawdTicker.advanceForTest(0)
        assertEquals(0, v1.lastFrameIndex)
        assertEquals(0, v2.lastFrameIndex) // frameAt(25 ms) is still frame 0
        val v1Seq = intArrayOf(0, 1, 1, 2, 2, 3, 3, 0)
        val v2Seq = intArrayOf(1, 1, 2, 2, 3, 3, 0, 0) // half-frame offset at 20 fps
        for (i in v1Seq.indices) {
            ClawdTicker.advanceForTest(25)
            assertEquals("v1 at tick $i", v1Seq[i], v1.lastFrameIndex)
            assertEquals("v2 at tick $i", v2Seq[i], v2.lastFrameIndex)
        }
    }

    @Test
    fun hiddenBannerContributesZeroClockCallbacks() {
        val a = activity()
        val host = FrameLayout(a)
        a.setContentView(host)
        val banner = Banner(a, host) {}
        layout(host, 480, 800)
        banner.clawd.onEntryReady(entry())

        // the banner view starts GONE (hidden banner): its creature stays off the clock
        assertEquals(0, ClawdTicker.registeredParticipants())
        val c0 = ClawdTicker.clockCallbacks()
        ClawdTicker.advanceForTest(50)
        ClawdTicker.advanceForTest(50)
        assertEquals(0L, ClawdTicker.clockCallbacks() - c0)
        assertFalse(ClawdTicker.isRunning())
    }

    @Test
    fun showingBannerAnimatesAndHiddenBannerStops() {
        val a = activity()
        val host = FrameLayout(a)
        a.setContentView(host)
        val banner = Banner(a, host) {}
        val bannerView = banner.clawd.parent as View
        bannerView.visibility = View.VISIBLE // what show() sets
        layout(host, 480, 800) // GONE children are laid out only now
        banner.clawd.onEntryReady(entry())

        // showing banner animates
        assertEquals(1, ClawdTicker.registeredParticipants())
        val c0 = ClawdTicker.clockCallbacks()
        ClawdTicker.advanceForTest(50)
        assertEquals(1L, ClawdTicker.clockCallbacks() - c0)

        bannerView.visibility = View.GONE // what the fade-out end sets
        val c1 = ClawdTicker.clockCallbacks()
        ClawdTicker.advanceForTest(50)
        ClawdTicker.advanceForTest(50)
        assertEquals(0L, ClawdTicker.clockCallbacks() - c1) // hidden banner: zero
        assertEquals(0, ClawdTicker.registeredParticipants())
        assertFalse(ClawdTicker.isRunning())
    }
}
