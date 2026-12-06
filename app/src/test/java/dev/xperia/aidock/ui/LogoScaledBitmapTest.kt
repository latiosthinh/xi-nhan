package dev.xperia.aidock.ui

import dev.xperia.aidock.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F12: the pre-scaled logo path never yields a bitmap larger than its drawn
 * destination (source PNG is 128x128 drawable-nodpi; drawn at 40/3 dp = 40 px
 * and 14 dp = 42 px on the 480 dpi dock).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LogoScaledBitmapTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun scaledLogoYieldsBitmapNoLargerThanDrawnDestination() {
        for (dst in intArrayOf(13, 14, 27, 28, 40, 42)) {
            val bmp = LogoBitmaps.decode(app, R.drawable.codex_logo, dst, dst)
            assertTrue(
                "decoded ${bmp.width}x${bmp.height} must fit drawn ${dst}x$dst",
                bmp.width <= dst && bmp.height <= dst,
            )
            assertEquals(dst, bmp.width)
            assertEquals(dst, bmp.height)
        }
    }

    @Test
    fun scaledSizeNeverExceedsSourceOrDestination() {
        assertEquals(42 to 42, LogoBitmaps.scaledSize(128, 128, 42, 42))
        assertEquals(14 to 14, LogoBitmaps.scaledSize(128, 128, 14, 14))
        assertEquals(28 to 14, LogoBitmaps.scaledSize(128, 64, 28, 14))
        for (dst in 1..64) {
            val (w, h) = LogoBitmaps.scaledSize(128, 128, dst, dst)
            assertTrue("got ${w}x$h for dst $dst", w in 1..dst && h in 1..dst)
            val (sw, sh) = LogoBitmaps.scaledSize(4, 4, dst, dst)
            assertTrue("never above source", sw <= 4 && sh <= 4)
        }
    }
}
