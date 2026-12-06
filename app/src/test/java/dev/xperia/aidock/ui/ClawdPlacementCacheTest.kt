package dev.xperia.aidock.ui

import dev.xperia.aidock.data.ClawdManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/** [ClawdPlacement.Placer] memoization (JVM, no Android): zero per-draw rect allocation. */
class ClawdPlacementCacheTest {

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
    fun sameInputsComputeOnceAndReuseTheSamePlaced() {
        val p = ClawdPlacement.Placer()
        val before = ClawdPlacement.placementsComputed()
        val a = p.place(m, 180, 192, 3f, Placement.TILE, 0)
        val b = p.place(m, 180, 192, 3f, Placement.TILE, 0)
        val c = p.place(m, 180, 192, 3f, Placement.TILE, 0)
        assertSame(a, b)
        assertSame(a, c)
        // one rect set computed, nothing new per repeat draw
        assertEquals(1L, ClawdPlacement.placementsComputed() - before)
    }

    @Test
    fun everyFrameIndexComputesOnceThenReuses() {
        val p = ClawdPlacement.Placer()
        val before = ClawdPlacement.placementsComputed()
        val f0 = p.place(m, 180, 192, 3f, Placement.TILE, 0)
        val f3 = p.place(m, 180, 192, 3f, Placement.TILE, 3)
        assertEquals(2L, ClawdPlacement.placementsComputed() - before)
        assertSame(f0, p.place(m, 180, 192, 3f, Placement.TILE, 0))
        assertSame(f3, p.place(m, 180, 192, 3f, Placement.TILE, 3))
        assertEquals(2L, ClawdPlacement.placementsComputed() - before)
        assertEquals(PxRect(38, 26, 76, 52), f3.src) // frame cell unchanged
    }

    @Test
    fun changedBoundsOrDensityRecomputes() {
        val p = ClawdPlacement.Placer()
        val first = p.place(m, 180, 192, 3f, Placement.TILE, 0)
        val before = ClawdPlacement.placementsComputed()
        val resized = p.place(m, 180, 200, 3f, Placement.TILE, 0)
        assertEquals(1L, ClawdPlacement.placementsComputed() - before)
        assertNotSame(first, resized)
        val redensitied = p.place(m, 180, 200, 2f, Placement.TILE, 0)
        assertEquals(2L, ClawdPlacement.placementsComputed() - before)
        assertNotSame(resized, redensitied)
        // density moves the anchor line: 13 dp below centre at density 2
        val cy = redensitied.dst.top + m.anchor.y * redensitied.factor
        assertEquals(200 / 2f + 13f * 2f, cy, 0.5f)
    }

    @Test
    fun changedManifestOrModeRecomputes() {
        val p = ClawdPlacement.Placer()
        p.place(m, 180, 192, 3f, Placement.TILE, 0)
        val before = ClawdPlacement.placementsComputed()
        p.place(m.copy(frameCount = 8), 180, 192, 3f, Placement.TILE, 0)
        p.place(m, 180, 192, 3f, Placement.BANNER, 0)
        assertEquals(2L, ClawdPlacement.placementsComputed() - before)
    }

    @Test
    fun cachedPlacedMatchesUncachedPlace() {
        val p = ClawdPlacement.Placer()
        val cached = p.place(m, 180, 192, 3f, Placement.TILE, 3)
        val fresh = ClawdPlacement.place(m, 180, 192, 3f, Placement.TILE, 3)
        assertEquals(fresh, cached) // same src/dst/factor as the pure math
    }
}
