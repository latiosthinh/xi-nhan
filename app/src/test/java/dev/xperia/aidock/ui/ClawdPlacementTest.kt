package dev.xperia.aidock.ui

import dev.xperia.aidock.data.ClawdManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs

/** G20/G11 placement math (JVM, no Android): see [ClawdPlacement]. */
class ClawdPlacementTest {

    /** clawd-idle-living numbers: scale 2, 38x26 frame, torso centre (19, 13). */
    private val m = ClawdManifest(
        frameWidth = 38,
        frameHeight = 26,
        fps = 20,
        frameCount = 4,
        columns = 2,
        loop = true,
        atlas = "frames.png",
        scale = 2,
        body = ClawdManifest.Body(4, 6, 30, 18),
        crop = ClawdManifest.Crop(-2f, 3f, 19f, 13f),
        anchor = ClawdManifest.Anchor(19f, 13f),
    )

    @Test
    fun tileDrawFactorIsFivePxPerArtUnit() {
        val f = ClawdPlacement.drawFactor(m, 3f, Placement.TILE)
        assertEquals(2.5f, f, 0f) // 5 device px per art unit / scale 2 per render px
        // G11: torso (11 art units) is 55 device px wide at TILE, scale 2
        assertEquals(55f, ClawdPlacement.TORSO_WIDTH_UNITS * m.scale * f, 0f)
    }

    @Test
    fun bannerFactorSevenGives154pxTorso() {
        val f = ClawdPlacement.drawFactor(m, 3f, Placement.BANNER)
        assertEquals(7f, f, 0f) // round(52dp * 3 / (11 * 2)) = round(7.09)
        // the banner keeps its larger creature: 11 * 2 * 7 = 154 px torso
        assertEquals(154f, ClawdPlacement.TORSO_WIDTH_UNITS * m.scale * f, 0f)
    }

    @Test
    fun bannerFactorNeverBelowOne() {
        val big = m.copy(scale = 200)
        assertEquals(1f, ClawdPlacement.drawFactor(big, 1f, Placement.BANNER), 0f)
    }

    @Test
    fun tileTorsoCentreLandsThirteenDpBelowCentre() {
        // 60 dp creature area at density 3 = 180 px, 64 dp tile = 192 px.
        val p = ClawdPlacement.place(m, 180, 192, 3f, Placement.TILE, 0)
        val cx = p.dst.left + m.anchor.x * p.factor
        val cy = p.dst.top + m.anchor.y * p.factor
        assertTrue("torso x $cx", abs(cx - 180 / 2f) <= 0.5f) // whole-px dest rounding
        assertTrue("torso y $cy", abs(cy - (192 / 2f + 13f * 3f)) <= 0.5f)
    }

    @Test
    fun tileDestRectIsWholePixels() {
        val p = ClawdPlacement.place(m, 180, 192, 3f, Placement.TILE, 0)
        // dest width = frameWidth * 5 / scale, integral for whole-unit crops
        assertEquals(95, p.dst.width) // 38 * 2.5
        assertEquals(65, p.dst.height) // 26 * 2.5
        assertEquals(p.dst.left + p.dst.width, p.dst.right)
        assertEquals(p.dst.top + p.dst.height, p.dst.bottom)
        assertEquals(2.5f, p.factor, 0f)
    }

    @Test
    fun srcRectIsTheFrameCell() {
        val p = ClawdPlacement.place(m, 180, 192, 3f, Placement.TILE, 3)
        // frame 3 of 4 across 2 columns: col 1, row 1
        assertEquals(PxRect(38, 26, 76, 52), p.src)
    }

    @Test
    fun tileNonIntegralDestThrows() {
        // 10 px frame at scale 3: 10 * 5 / 3 is not whole pixels
        val bad = m.copy(frameWidth = 10, frameHeight = 10, scale = 3)
        try {
            ClawdPlacement.place(bad, 180, 192, 3f, Placement.TILE, 0)
            fail("expected IllegalArgumentException for non-integral TILE dest")
        } catch (expected: IllegalArgumentException) {
            // ok
        }
    }

    @Test
    fun bannerTorsoCentreLandsTwoDpBelowCentre() {
        // prototype banner creature box: 72x56 dp at density 3 = 216x168 px.
        val b = ClawdManifest(
            frameWidth = 50,
            frameHeight = 50,
            fps = 20,
            frameCount = 4,
            columns = 2,
            loop = true,
            atlas = "frames.png",
            scale = 2,
            body = ClawdManifest.Body(6, 6, 30, 18),
            crop = ClawdManifest.Crop(-2f, -8f, 25f, 25f),
            anchor = ClawdManifest.Anchor(19f, 35f),
        )
        val p = ClawdPlacement.place(b, 216, 168, 3f, Placement.BANNER, 0)
        assertEquals(7f, p.factor, 0f)
        val cx = p.dst.left + b.anchor.x * p.factor
        val cy = p.dst.top + b.anchor.y * p.factor
        assertEquals(216 / 2f, cx, 0.5f)
        assertEquals(168 / 2f + 2f * 3f, cy, 0.5f)
    }
}
