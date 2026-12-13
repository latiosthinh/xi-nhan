package dev.xperia.aidock

import android.app.Activity
import android.content.Context
import android.view.WindowManager
import dev.xperia.aidock.data.KeepScreenOn
import dev.xperia.aidock.data.Settings
import dev.xperia.aidock.kiosk.ChargingKeepAlive
import dev.xperia.aidock.ui.LimitsView
import dev.xperia.aidock.ui.keepScreenOnLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * "Keep screen on" option: the mode x charging truth table, the window flag
 * it drives, the persisted setting, and the limits footer toggle wiring.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepScreenOnTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun truthTableMatchesTheThreeModes() {
        // charging: only while charging (today's behaviour)
        assertTrue(KeepScreenOn.CHARGING.keepsOn(charging = true))
        assertFalse(KeepScreenOn.CHARGING.keepsOn(charging = false))
        // always: whenever the dock is in front
        assertTrue(KeepScreenOn.ALWAYS.keepsOn(charging = true))
        assertTrue(KeepScreenOn.ALWAYS.keepsOn(charging = false))
        // never: the system timeout applies, charging or not
        assertFalse(KeepScreenOn.NEVER.keepsOn(charging = true))
        assertFalse(KeepScreenOn.NEVER.keepsOn(charging = false))
    }

    @Test
    fun unknownOrMissingValueFallsBackToCharging() {
        assertEquals(KeepScreenOn.CHARGING, KeepScreenOn.parse(null))
        assertEquals(KeepScreenOn.CHARGING, KeepScreenOn.parse(""))
        assertEquals(KeepScreenOn.CHARGING, KeepScreenOn.parse("sometimes"))
        assertEquals(KeepScreenOn.ALWAYS, KeepScreenOn.parse("always"))
        assertEquals(KeepScreenOn.NEVER, KeepScreenOn.parse("never"))
    }

    @Test
    fun toggleCyclesChargingAlwaysNeverAndBack() {
        assertEquals(KeepScreenOn.ALWAYS, KeepScreenOn.CHARGING.next())
        assertEquals(KeepScreenOn.NEVER, KeepScreenOn.ALWAYS.next())
        assertEquals(KeepScreenOn.CHARGING, KeepScreenOn.NEVER.next())
    }

    @Test
    fun windowFlagFollowsModeAndChargeState() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val window = activity.window
        fun flagSet(mode: KeepScreenOn, charging: Boolean): Boolean {
            ChargingKeepAlive.applyState(window, mode, charging)
            return (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        }
        assertTrue(flagSet(KeepScreenOn.CHARGING, charging = true))
        assertFalse(flagSet(KeepScreenOn.CHARGING, charging = false))
        assertTrue(flagSet(KeepScreenOn.ALWAYS, charging = true))
        assertTrue(flagSet(KeepScreenOn.ALWAYS, charging = false))
        assertFalse(flagSet(KeepScreenOn.NEVER, charging = true))
        assertFalse(flagSet(KeepScreenOn.NEVER, charging = false))
    }

    @Test
    fun settingDefaultsToChargingAndPersists() {
        app.getSharedPreferences("aidock_settings", Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(KeepScreenOn.CHARGING, Settings(app).keepScreenOn)

        Settings(app).keepScreenOn = KeepScreenOn.ALWAYS
        assertEquals(KeepScreenOn.ALWAYS, Settings(app).keepScreenOn)
        assertEquals(
            "always",
            app.getSharedPreferences("aidock_settings", Context.MODE_PRIVATE)
                .getString("keep_screen_on", null),
        )

        Settings(app).keepScreenOn = KeepScreenOn.NEVER
        assertEquals(KeepScreenOn.NEVER, Settings(app).keepScreenOn)
    }

    @Test
    fun limitsFooterShowsModeAndTapInvokesToggle() {
        val view = LimitsView(app)
        var taps = 0
        view.onKeepScreenOnTap = { taps++ }

        view.setKeepScreenOn(KeepScreenOn.NEVER)
        assertEquals(keepScreenOnLabel(KeepScreenOn.NEVER), view.keepScreenOnRow.text.toString())
        assertEquals("Screen on: never ›", view.keepScreenOnRow.text.toString())

        view.keepScreenOnRow.performClick()
        assertEquals(1, taps)
    }
}
