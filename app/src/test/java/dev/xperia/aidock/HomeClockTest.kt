package dev.xperia.aidock

import android.os.Looper
import android.view.View
import android.widget.TextView
import dev.xperia.aidock.ui.HomeActivity
import dev.xperia.aidock.ui.homeWallNowMs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Header clock (Robolectric): the "HH:mm" clock keeps a visible box and shows
 * the current minute after the minute boundary passes, including after a
 * pause/resume. The main looper runs before the first layout, like on the
 * phone, so a width frozen from a too-early post would stay 0 and hide it.
 * Wall time is stepped through [homeWallNowMs]; the looper moves with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeClockTest {

    private val fmt = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

    /** Fake wall time, starting 30 s into a minute so a boundary is ahead. */
    private var fakeNowMs = (System.currentTimeMillis() / 60_000L) * 60_000L + 30_000L

    @After
    fun restoreClock() {
        homeWallNowMs = System::currentTimeMillis
    }

    private fun nowText(): String = fmt.format(Instant.ofEpochMilli(fakeNowMs))

    /** Ms until the next minute boundary, plus slack so the tick fires past it. */
    private fun untilNextMinuteMs(): Long = 60_000L - fakeNowMs % 60_000L + 500L

    /** Moves the fake wall clock and the main looper together by [ms]. */
    private fun advance(ms: Long) {
        fakeNowMs += ms
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)
    }

    private fun clockOf(activity: HomeActivity): TextView {
        val f = HomeActivity::class.java.getDeclaredField("clockText")
        f.isAccessible = true
        return f.get(activity) as TextView
    }

    private fun layoutAt(activity: HomeActivity) {
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, 1080, 1920)
    }

    @Test
    fun clockHasBoxAndAdvancesAcrossMinuteAndResume() {
        homeWallNowMs = { fakeNowMs }
        val ctl = Robolectric.buildActivity(HomeActivity::class.java).create()
        val activity = ctl.get()
        val clock = clockOf(activity)

        // Phone order: the first layout happens before the clock has text, so
        // the clock measures 0 wide; the posted work then runs.
        layoutAt(activity)
        ctl.start().resume().visible()
        shadowOf(Looper.getMainLooper()).idle()
        layoutAt(activity)
        layoutAt(activity)
        assertTrue("clock must keep a visible box, width=${clock.width}", clock.width > 0)
        assertEquals(nowText(), clock.text.toString())

        // The minute boundary passes while resumed: the tick must redraw.
        val first = clock.text.toString()
        advance(untilNextMinuteMs())
        assertEquals(nowText(), clock.text.toString())
        assertTrue("clock must change at the minute boundary", clock.text.toString() != first)

        // Pause across a minute boundary, then resume: the clock must be current.
        val beforePause = clock.text.toString()
        ctl.pause()
        advance(untilNextMinuteMs())
        ctl.resume()
        advance(1)
        assertEquals(nowText(), clock.text.toString())
        assertTrue("clock must change after pause/resume", clock.text.toString() != beforePause)
        layoutAt(activity)
        assertTrue("clock must still have a box after resume, width=${clock.width}", clock.width > 0)
    }
}
