package dev.xperia.aidock.ui

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Provider tint glow geometry (gate E3): the elliptical pool must be strictly
 * interior to the slide, so its zero-alpha ring fades out before any edge and
 * no clip step can appear at the slide bounds.
 */
class LimitsGlowTest {

    private fun assertContained(w: Int, h: Int) {
        val (cx, cy, rx, ry) = tintGlowGeometry(w, h)
        val msg = "w=$w h=$h cx=$cx cy=$cy rx=$rx ry=$ry"
        assertTrue(msg, cx > 0f && cy > 0f && rx > 0f && ry > 0f)
        assertTrue(msg, rx < cx && cx < w - rx)
        assertTrue(msg, ry < cy && cy < h - ry)
    }

    @Test
    fun glowIsStrictlyContainedForSmallSizes() {
        assertContained(2, 2)
        assertContained(3, 2)
        assertContained(2, 5)
    }

    @Test
    fun glowIsStrictlyContainedForTypicalSlideSizes() {
        assertContained(48, 20)
        assertContained(1080, 480)
        assertContained(1920, 1080)
        assertContained(777, 123)
    }

    @Test
    fun marginsAreAboutOnePercent() {
        val w = 1000
        val h = 500
        val (cx, cy, rx, ry) = tintGlowGeometry(w, h)
        // 0.01w / 0.01h edge margins of the zero-alpha ring.
        assertTrue("left margin ${cx - rx}", kotlin.math.abs((cx - rx) - 0.01f * w) < 1e-3f)
        assertTrue("top margin ${cy - ry}", kotlin.math.abs((cy - ry) - 0.01f * h) < 1e-3f)
        assertTrue("right margin", kotlin.math.abs((w - rx - cx) - 0.45f * w) < 1e-3f)
        assertTrue("bottom margin", kotlin.math.abs((h - ry - cy) - 0.57f * h) < 1e-3f)
    }
}
