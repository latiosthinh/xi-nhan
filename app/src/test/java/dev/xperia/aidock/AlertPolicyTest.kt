package dev.xperia.aidock

import dev.xperia.aidock.data.NotificationKind
import dev.xperia.aidock.ui.AlertPolicy
import dev.xperia.aidock.ui.NightDim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertPolicyTest {

    @Test
    fun flashOnlyForNeedsYouWhenEnabledAwakeAndFaceUp() {
        assertTrue(AlertPolicy.flash(NotificationKind.WAITING, true, faceDown = false, nightNow = false))
        assertFalse(AlertPolicy.flash(NotificationKind.FINISHED, true, faceDown = false, nightNow = false))
        assertFalse(AlertPolicy.flash(NotificationKind.WAITING, false, faceDown = false, nightNow = false))
        assertFalse(AlertPolicy.flash(NotificationKind.WAITING, true, faceDown = true, nightNow = false))
        assertFalse(AlertPolicy.flash(NotificationKind.WAITING, true, faceDown = false, nightNow = true))
    }

    @Test
    fun faceDownSilencesSoundAndWake() {
        assertTrue(AlertPolicy.sound(soundOn = true, faceDown = false))
        assertFalse(AlertPolicy.sound(soundOn = true, faceDown = true))
        assertFalse(AlertPolicy.sound(soundOn = false, faceDown = false))
        assertTrue(AlertPolicy.wake(faceDown = false))
        assertFalse(AlertPolicy.wake(faceDown = true))
    }

    @Test
    fun nightWindowWrapsPastMidnight() {
        assertTrue(NightDim.inWindow(true, "23:00", "07:00", 23 * 60))
        assertTrue(NightDim.inWindow(true, "23:00", "07:00", 3 * 60))
        assertFalse(NightDim.inWindow(true, "23:00", "07:00", 7 * 60))
        assertFalse(NightDim.inWindow(true, "23:00", "07:00", 12 * 60))
        assertTrue(NightDim.inWindow(true, "13:00", "14:00", 13 * 60 + 30))
        assertFalse(NightDim.inWindow(false, "23:00", "07:00", 23 * 60))
    }

    @Test
    fun dimTargetFromNightOrDarkRoom() {
        assertEquals(NightDim.NONE, NightDim.target(nightNow = false, roomDark = false, level = 0.3f), 0f)
        assertEquals(0.3f, NightDim.target(nightNow = true, roomDark = false, level = 0.3f), 0f)
        assertEquals(0.3f, NightDim.target(nightNow = false, roomDark = true, level = 0.3f), 0f)
        assertEquals(0.05f, NightDim.target(nightNow = true, roomDark = true, level = 0f), 0f)
    }

    @Test
    fun parseHmRejectsGarbage() {
        assertEquals(23 * 60 + 5, NightDim.parseHm(" 23:05 "))
        assertEquals(0, NightDim.parseHm("25:00"))
        assertEquals(0, NightDim.parseHm("nope"))
    }
}
