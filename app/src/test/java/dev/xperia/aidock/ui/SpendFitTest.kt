package dev.xperia.aidock.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** K6: the spend shrink rule is pure width-to-size math (no Android views). */
class SpendFitTest {

    @Test
    fun fitsAtBaseSizeKeepsBase() {
        assertEquals(72f, SpendFit.fittedSize(72f, 180f, 200f), 0.001f)
        assertEquals(72f, SpendFit.fittedSize(72f, 200f, 200f), 0.001f)
    }

    @Test
    fun tooWideScalesProportionally() {
        // 90% of the width available -> 90% of the base size (above the floor).
        assertEquals(72f * 0.9f, SpendFit.fittedSize(72f, 200f, 180f), 0.001f)
    }

    @Test
    fun neverShrinksBelowSixtyPercent() {
        assertEquals(72f * 0.6f, SpendFit.fittedSize(72f, 200f, 50f), 0.001f)
        assertEquals(72f * 0.6f, SpendFit.fittedSize(72f, 200f, 0f), 0.001f)
        assertEquals(72f * 0.6f, SpendFit.fittedSize(72f, 200f, -10f), 0.001f)
    }

    @Test
    fun zeroWidthTextKeepsBase() {
        assertEquals(72f, SpendFit.fittedSize(72f, 0f, 10f), 0.001f)
    }

    @Test
    fun minimumIsAFloorNotAStep() {
        assertEquals(72f * 0.6f, SpendFit.fittedSize(72f, 200f, 110f), 0.001f)
        assertEquals(72f * 0.7f, SpendFit.fittedSize(72f, 200f, 140f), 0.001f)
    }
}
