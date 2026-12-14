package dev.xperia.aidock

import dev.xperia.aidock.kiosk.FaceDownDetector
import dev.xperia.aidock.kiosk.RoomLightDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockSensorsTest {

    @Test
    fun faceDownNeedsTheHold() {
        val d = FaceDownDetector(holdMs = 1_500)
        assertFalse(d.onAccel(0.2f, -0.1f, -9.7f, 0))
        assertFalse(d.onAccel(0.2f, -0.1f, -9.7f, 1_000))
        assertFalse(d.faceDown)
        assertTrue(d.onAccel(0.2f, -0.1f, -9.7f, 1_600))
        assertTrue(d.faceDown)
    }

    @Test
    fun bumpResetsTheHold() {
        val d = FaceDownDetector(holdMs = 1_500)
        d.onAccel(0f, 0f, -9.7f, 0)
        d.onAccel(0f, 0f, 9.7f, 1_000) // flipped back up
        assertFalse(d.onAccel(0f, 0f, -9.7f, 1_600))
        assertFalse(d.faceDown)
        assertTrue(d.onAccel(0f, 0f, -9.7f, 3_200))
    }

    @Test
    fun tiltedIsNotFaceDown() {
        val d = FaceDownDetector(holdMs = 0)
        assertFalse(d.onAccel(6f, 0f, -8.5f, 0)) // leaning on its side
        assertFalse(d.faceDown)
        assertFalse(d.onAccel(0f, 0f, 9.8f, 10)) // face up on the desk
        assertFalse(d.faceDown)
    }

    @Test
    fun liftingEndsFaceDownAtOnce() {
        val d = FaceDownDetector(holdMs = 0)
        assertTrue(d.onAccel(0f, 0f, -9.8f, 0))
        assertFalse(d.onAccel(0f, 0f, -7f, 10)) // still mostly down: hysteresis
        assertTrue(d.faceDown)
        assertTrue(d.onAccel(0f, 5f, -2f, 20))
        assertFalse(d.faceDown)
    }

    @Test
    fun roomGoesDarkAfterHoldAndBackWithHysteresis() {
        val r = RoomLightDetector(darkLux = 5f, brightLux = 15f, holdMs = 3_000)
        assertFalse(r.onLux(2f, 0))
        assertTrue(r.pending)
        assertFalse(r.onLux(2f, 2_000))
        assertTrue(r.onLux(2f, 3_000))
        assertTrue(r.dark)
        // Between the two thresholds nothing changes.
        assertFalse(r.onLux(10f, 4_000))
        assertFalse(r.pending)
        assertFalse(r.onLux(10f, 9_000))
        assertTrue(r.dark)
        // Bright again only above brightLux, after the hold.
        assertFalse(r.onLux(100f, 10_000))
        assertTrue(r.onLux(100f, 13_000))
        assertFalse(r.dark)
    }

    @Test
    fun flickerDoesNotFlip() {
        val r = RoomLightDetector(darkLux = 5f, brightLux = 15f, holdMs = 3_000)
        r.onLux(1f, 0)
        r.onLux(50f, 1_000) // light back on: the dark hold resets
        assertFalse(r.onLux(1f, 3_500))
        assertFalse(r.dark)
    }
}
