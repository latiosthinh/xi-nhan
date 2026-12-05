package dev.xperia.aidock.ui

import dev.xperia.aidock.data.SessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** U2 icon model: state -> icon, tints, and the animation phase maths (pure). */
class StateIconsTest {

    @Test
    fun iconPerStateWaitingAndDoneKeepWords() {
        assertEquals(StateIcon.WORKING, stateIconFor(SessionState.WORKING))
        assertEquals(StateIcon.BACKGROUND, stateIconFor(SessionState.BACKGROUND))
        assertEquals(StateIcon.IDLE, stateIconFor(SessionState.IDLE))
        assertNull(stateIconFor(SessionState.WAITING))
        assertNull(stateIconFor(SessionState.DONE))
    }

    @Test
    fun iconTintsAreTheStateColours() {
        assertEquals(0xFF7EE2A8.toInt(), stateIconColor(StateIcon.WORKING))
        assertEquals(0xFF9CC2FF.toInt(), stateIconColor(StateIcon.BACKGROUND))
        assertEquals(0xFF98A1AC.toInt(), stateIconColor(StateIcon.IDLE))
        assertEquals(CHIP_NEEDS_YOU, stateIconColor(StateIcon.NEEDS_YOU))
        assertEquals(0xFFFFFFFF.toInt(), stateIconColor(StateIcon.NEEDS_YOU))
    }

    @Test
    fun iconWordsCarryTheStateWord() {
        assertEquals("Working", StateIcon.WORKING.word)
        assertEquals("Background", StateIcon.BACKGROUND.word)
        assertEquals("Idle", StateIcon.IDLE.word)
        assertEquals("Needs you", StateIcon.NEEDS_YOU.word)
    }

    @Test
    fun workingTurnsOncePer2400ms() {
        assertEquals(0f, workingRotationDeg(0L), 0.001f)
        assertEquals(180f, workingRotationDeg(1_200L), 0.001f)
        assertEquals(0f, workingRotationDeg(2_400L), 0.001f) // wraps
        assertEquals(90f, workingRotationDeg(600L), 0.001f)
    }

    @Test
    fun workingScalePulsesSmoothlyBetween09And1() {
        assertEquals(1.0f, workingScale(0L), 0.001f)
        assertEquals(0.9f, workingScale(1_200L), 0.001f)
        assertEquals(1.0f, workingScale(2_400L), 0.001f)
        for (ms in 0L..2_400L step 50L) {
            val s = workingScale(ms)
            assertTrue("scale $s at $ms out of range", s in 0.9f..1.0f)
        }
    }

    @Test
    fun cursorBlinksAt1Hz() {
        assertTrue(cursorOn(0L))
        assertTrue(cursorOn(499L))
        assertFalse(cursorOn(500L))
        assertFalse(cursorOn(999L))
        assertTrue(cursorOn(1_000L))
    }
}

/**
 * The animation budget's attach-registry: ONE shared ticker for every icon
 * view, started on first register, stopped on last unregister.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StateIconTickerTest {

    @org.junit.After
    fun restoreJdkTlsProviders() {
        java.security.Security.removeProvider("Conscrypt")
        java.security.Security.removeProvider("BC")
    }

    @Test
    fun oneSharedTickerStartsOnFirstAndStopsOnLast() {
        val app = RuntimeEnvironment.getApplication()
        val a = StateIconView(app, StateIcon.WORKING)
        val b = StateIconView(app, StateIcon.BACKGROUND, desc = "2 background")
        assertEquals("Working", a.contentDescription)
        assertEquals("2 background", b.contentDescription)

        StateIconTicker.register(a)
        assertTrue(StateIconTicker.isRunning())
        StateIconTicker.register(b)
        assertTrue(StateIconTicker.isRunning())
        assertEquals(2, StateIconTicker.activeCount())

        StateIconTicker.unregister(a)
        assertTrue("ticker runs while one view is attached", StateIconTicker.isRunning())
        assertEquals(1, StateIconTicker.activeCount())

        StateIconTicker.unregister(b)
        assertFalse("ticker stops with the last view", StateIconTicker.isRunning())
        assertEquals(0, StateIconTicker.activeCount())
    }
}
