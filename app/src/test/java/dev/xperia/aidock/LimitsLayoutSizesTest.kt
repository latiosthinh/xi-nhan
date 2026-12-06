package dev.xperia.aidock

import dev.xperia.aidock.ui.AVG_LINE_DP
import dev.xperia.aidock.ui.BIG_PCT_DP
import dev.xperia.aidock.ui.CAPTION_DP
import dev.xperia.aidock.ui.CAPTION_TOP_DP
import dev.xperia.aidock.ui.CHART_LABEL_DP
import dev.xperia.aidock.ui.COL_GAP_DP
import dev.xperia.aidock.ui.END_DOT_DP
import dev.xperia.aidock.ui.END_OUTER_DP
import dev.xperia.aidock.ui.HEADER_PAD_BOTTOM_DP
import dev.xperia.aidock.ui.LIMIT_NAME_DP
import dev.xperia.aidock.ui.METER_BOTTOM_OVER_DP
import dev.xperia.aidock.ui.METER_GLOW_PAD_DP
import dev.xperia.aidock.ui.METER_HEIGHT_DP
import dev.xperia.aidock.ui.CAPTION_HANG_DP
import dev.xperia.aidock.ui.METER_BOTTOM_TRIM_DP
import dev.xperia.aidock.ui.METER_TOP_DP
import dev.xperia.aidock.ui.METER_TRACK_DP
import dev.xperia.aidock.ui.METER_TRACK_TOP_DP
import dev.xperia.aidock.ui.PACE_TICK_H_DP
import dev.xperia.aidock.ui.PACE_TICK_W_DP
import dev.xperia.aidock.ui.PCT_COL_DP
import dev.xperia.aidock.ui.PCT_SIGN_DP
import dev.xperia.aidock.ui.PCT_TEXT_GAP_DP
import dev.xperia.aidock.ui.PLAN_DP
import dev.xperia.aidock.ui.RESET_TEXT_DP
import dev.xperia.aidock.ui.SLIDE_PAD_H_DP
import dev.xperia.aidock.ui.SLIDE_PAD_TOP_DP
import dev.xperia.aidock.ui.SLIDE_ROOT_ALPHA
import dev.xperia.aidock.ui.SPEND_FIGURE_DP
import dev.xperia.aidock.ui.SPEND_LABEL_DP
import dev.xperia.aidock.ui.SLIDE_TITLE_DP
import dev.xperia.aidock.ui.STATUS_DP
import dev.xperia.aidock.ui.UPDATED_TEXT_DIM
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * B1 size spec lock: every limits-page size constant is the device-px value
 * from the B1 table divided by 3 (1 dp = 3 px on the 480 dpi dock).
 */
class LimitsLayoutSizesTest {

    private fun px(dp: Float): Int = (dp * 3).roundToInt()

    private fun assertPx(name: String, dp: Float, devicePx: Int) {
        assertEquals("$name must be ${devicePx}px/3 dp", devicePx, px(dp))
    }

    @Test
    fun b1ConstantsAreDevicePxOverThree() {
        assertPx("BIG_PCT_DP", BIG_PCT_DP, 88)
        assertPx("PCT_SIGN_DP", PCT_SIGN_DP, 34)
        assertPx("SLIDE_TITLE_DP", SLIDE_TITLE_DP, 38)
        assertPx("PLAN_DP", PLAN_DP, 26)
        assertPx("LIMIT_NAME_DP", LIMIT_NAME_DP, 28)
        assertPx("STATUS_DP", STATUS_DP, 25)
        assertPx("RESET_TEXT_DP", RESET_TEXT_DP, 24)
        assertPx("CAPTION_DP", CAPTION_DP, 22)
        assertPx("SPEND_FIGURE_DP", SPEND_FIGURE_DP, 72)
        assertPx("SPEND_LABEL_DP", SPEND_LABEL_DP, 24)
        assertPx("AVG_LINE_DP", AVG_LINE_DP, 24)
        assertPx("CHART_LABEL_DP", CHART_LABEL_DP, 20)
        assertPx("METER_TRACK_DP", METER_TRACK_DP, 18)
        assertPx("PACE_TICK_W_DP", PACE_TICK_W_DP, 9)
        assertPx("PACE_TICK_H_DP", PACE_TICK_H_DP, 27)
        assertPx("END_DOT_DP", END_DOT_DP, 42)
        assertPx("SLIDE_PAD_H_DP", SLIDE_PAD_H_DP, 16)
        assertPx("SLIDE_PAD_TOP_DP", SLIDE_PAD_TOP_DP, 36)
        assertPx("COL_GAP_DP", COL_GAP_DP, 88)
        assertPx("PCT_COL_DP", PCT_COL_DP, 208)
    }

    @Test
    fun extraPrototypeGeometryIsDevicePxOverThree() {
        assertPx("PCT_TEXT_GAP_DP", PCT_TEXT_GAP_DP, 36) // 18 CSS
        assertPx("HEADER_PAD_BOTTOM_DP", HEADER_PAD_BOTTOM_DP, 28) // 14 CSS
    }

    /** D3: prototype gaps are derived from the canvas geometry, not raw margins. */
    @Test
    fun meterGapsAreDerivedFromCanvasGeometry() {
        // G1: the meter canvas grows by the glow pad on each side and the
        // layout margins shrink by the same pad, so the name line and caption
        // keep their positions and the meter line cannot move.
        val meterTopMargin = METER_TOP_DP - METER_GLOW_PAD_DP
        val trackTopInView = METER_GLOW_PAD_DP + METER_TRACK_TOP_DP
        val meterBottomMargin = -METER_BOTTOM_TRIM_DP
        val captionTopMargin = CAPTION_TOP_DP - METER_GLOW_PAD_DP + METER_BOTTOM_TRIM_DP
        val trackBottomInView = trackTopInView + METER_TRACK_DP
        // Name line -> caption box top = 60 px, with the meter block trimmed.
        assertEquals(
            "name-line -> caption top must be 60px",
            60,
            px(meterTopMargin + METER_HEIGHT_DP + 2 * METER_GLOW_PAD_DP + meterBottomMargin + captionTopMargin),
        )
        // The meter block (name line excluded) is 72 px, so the row block keeps 110 px.
        assertEquals(
            "meter block after the name line must be 72px",
            72,
            px(meterTopMargin + METER_HEIGHT_DP + 2 * METER_GLOW_PAD_DP + meterBottomMargin),
        )
        // name-line box bottom -> TRACK top = 20 + 10 (room for the 27 px tick).
        assertEquals(
            "name-line -> track top must be 30px",
            30,
            px(meterTopMargin + trackTopInView),
        )
        // Bar centre sits 19 px below the content top.
        assertEquals(
            "bar centre must be at 19px",
            19,
            px(METER_TRACK_TOP_DP + METER_TRACK_DP / 2f),
        )
        // TRACK bottom -> caption box top = 12 px.
        assertEquals(
            "track bottom -> caption top must be 12px",
            12,
            px(METER_HEIGHT_DP + 2 * METER_GLOW_PAD_DP - trackBottomInView + meterBottomMargin + captionTopMargin),
        )
        // Content box is fixed at 28 px.
        assertEquals("meter content box must be 28px", 28, px(METER_HEIGHT_DP))
        // G1: the view canvas = content + glow room on each side (24 dp pad).
        assertEquals(
            "meter canvas must be content + 2 x glow pad",
            172,
            px(METER_HEIGHT_DP + 2 * METER_GLOW_PAD_DP),
        )
    }

    /** The end dot (dot + ring) is fully drawn at 0% and 100%, inside the meter view. */
    @Test
    fun endDotFitsInsideTheMeterAtBothEnds() {
        val density = 3f // 1 dp = 3 px
        val textWidth = 791f // track width between the text edges, px
        val inset = END_OUTER_DP * density
        // The view is the text width plus one inset on each side.
        val viewWidth = textWidth + 2 * inset
        val usable = viewWidth - 2 * inset
        for ((percent, name) in listOf(0f to "0%", 100f to "100%")) {
            val endX = inset + usable * percent / 100f
            val left = endX - inset
            val right = endX + inset
            assertTrue("end dot at $name must start inside the view", left >= 0f)
            assertTrue("end dot at $name must end inside the view", right <= viewWidth + 1e-3f)
        }
        // At 100% the track end is the text edge (the view's inner edge).
        assertEquals(textWidth + inset, inset + usable, 1e-3f)
        assertEquals(25.5f, inset, 1e-3f)
    }

    /** The caption hangs 18 px below the block; the meter trim makes room for it. */
    @Test
    fun captionHangIsTheGrowthAndTheTrimMatchesIt() {
        // name bottom -> caption top: 6 + 28 + 8 = 42 px before, 60 px now (+18).
        assertEquals("caption hang must be the 18px growth", 18, px(CAPTION_HANG_DP))
        assertEquals("meter bottom trim must be 48px", 48, px(METER_BOTTOM_TRIM_DP))
    }

    /** D1: the slide is never washed out; the 0.55 dim stays a named constant. */
    @Test
    fun slideRootAlphaIsAlwaysOne() {
        assertEquals("slide root alpha must be 1.0", 1f, SLIDE_ROOT_ALPHA, 0f)
        assertEquals("updated-text dim must stay 0.55", 0.55f, UPDATED_TEXT_DIM, 0f)
    }
}
