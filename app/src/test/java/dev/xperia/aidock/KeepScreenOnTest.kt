package dev.xperia.aidock

import android.app.Activity
import android.content.Context
import android.view.WindowManager
import dev.xperia.aidock.data.KeepScreenOn
import dev.xperia.aidock.data.Settings
import dev.xperia.aidock.kiosk.ChargingKeepAlive
import android.view.ViewGroup
import android.widget.TextView
import dev.xperia.aidock.ui.KeepScreenOnToggle
import dev.xperia.aidock.ui.LimitsView
import dev.xperia.aidock.ui.Theme
import dev.xperia.aidock.ui.keepScreenOnDescription
import dev.xperia.aidock.ui.keepScreenOnLabel
import dev.xperia.aidock.ui.labelOrigin
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * "Keep screen on" option: the mode x charging truth table, the window flag
 * it drives, the persisted setting, the top-bar toggle (icon state, tap,
 * toast) and the limits page no longer carrying a footer row.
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
    fun toggleSwitchesAlwaysAndChargingAndNeverGoesToAlways() {
        assertEquals(KeepScreenOn.ALWAYS, KeepScreenOn.CHARGING.toggled())
        assertEquals(KeepScreenOn.CHARGING, KeepScreenOn.ALWAYS.toggled())
        assertEquals(KeepScreenOn.ALWAYS, KeepScreenOn.NEVER.toggled())
    }

    @Test
    fun iconIsLitOnlyForAlways() {
        assertTrue(KeepScreenOn.ALWAYS.iconLit)
        assertFalse(KeepScreenOn.CHARGING.iconLit)
        assertFalse(KeepScreenOn.NEVER.iconLit)
    }

    @Test
    fun labelAndDescriptionFollowTheMode() {
        assertEquals("Screen always on", keepScreenOnLabel(KeepScreenOn.ALWAYS))
        assertEquals("On while charging", keepScreenOnLabel(KeepScreenOn.CHARGING))
        assertEquals("System timeout", keepScreenOnLabel(KeepScreenOn.NEVER))
        assertEquals("Keep screen on: never", keepScreenOnDescription(KeepScreenOn.NEVER))
    }

    @Test
    fun tapShowsTheLabelForTwoAndAHalfSecondsAndANewTapResetsIt() {
        val toggle = KeepScreenOnToggle(app)
        assertFalse(toggle.labelShown)

        toggle.performClick() // charging -> always
        assertTrue(toggle.labelShown)
        assertEquals("Screen always on", toggle.labelText)
        ShadowLooper.idleMainLooper(2_400, TimeUnit.MILLISECONDS)
        assertTrue(toggle.labelShown)
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertFalse(toggle.labelShown)

        toggle.performClick() // always -> charging, timer restarts
        assertEquals("On while charging", toggle.labelText)
        ShadowLooper.idleMainLooper(2_000, TimeUnit.MILLISECONDS)
        toggle.performClick() // charging -> always, a fresh 2.5 s
        assertEquals("Screen always on", toggle.labelText)
        ShadowLooper.idleMainLooper(2_000, TimeUnit.MILLISECONDS)
        assertTrue(toggle.labelShown)
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS)
        assertFalse(toggle.labelShown)
    }

    @Test
    fun labelIsDroppedWhenTheToggleDetaches() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val toggle = KeepScreenOnToggle(app)
        val parent = android.widget.FrameLayout(app)
        activity.setContentView(parent)
        parent.addView(toggle)
        toggle.performClick()
        assertTrue(toggle.labelShown)
        // Detaching cancels the pending hide; nothing fires afterwards.
        parent.removeView(toggle)
        assertFalse(toggle.labelShown)
        ShadowLooper.idleMainLooper(5_000, TimeUnit.MILLISECONDS)
        assertFalse(toggle.labelShown)
    }

    @Test
    fun topBarToggleShowsLitStateAndTapToggles() {
        val toggle = KeepScreenOnToggle(app)
        val seen = mutableListOf<KeepScreenOn>()
        toggle.onToggle = { seen += it }

        toggle.mode = KeepScreenOn.ALWAYS
        assertEquals(Theme.ACCENT, toggle.tintColor)

        toggle.mode = KeepScreenOn.CHARGING
        assertEquals(Theme.TEXT3, toggle.tintColor)

        toggle.mode = KeepScreenOn.NEVER // dim, and a tap goes to always
        assertEquals(Theme.TEXT3, toggle.tintColor)
        toggle.performClick()
        assertEquals(listOf(KeepScreenOn.ALWAYS), seen)
        assertEquals(Theme.ACCENT, toggle.tintColor)

        toggle.performClick() // always -> charging
        assertEquals(listOf(KeepScreenOn.ALWAYS, KeepScreenOn.CHARGING), seen)
        assertEquals(Theme.TEXT3, toggle.tintColor)
        assertEquals(keepScreenOnDescription(KeepScreenOn.CHARGING), toggle.contentDescription.toString())
    }

    @Test
    fun topBarToggleIsClickableForTouchAndTalkBack() {
        val toggle = KeepScreenOnToggle(app)
        // HomeActivity sizes the strip item 48 dp x 48 dp (layout, not
        // asserted here); the view must be clickable and focusable.
        assertTrue(toggle.isClickable)
        assertTrue(toggle.isFocusable)
    }

    @Test
    fun labelSitsRightOfTheGlyphAndCentredOnItsMiddle() {
        // glyph 14 px at (100, 50); label 60 x 20; gap 5 px; screen 640 wide
        val (x, y) = labelOrigin(100, 50, 14, 14, 60, 20, screenWidth = 640, gapPx = 5)
        assertEquals(119, x) // glyph right edge 114 + gap 5
        assertEquals(47, y) // glyph centre 57, minus half the label height (10)
    }

    @Test
    fun labelFlipsToTheLeftWhenTheRightSideRunsOffScreen() {
        val (x, y) = labelOrigin(600, 50, 14, 14, 60, 20, screenWidth = 640, gapPx = 5)
        assertEquals(535, x) // glyph left 600 - gap 5 - label 60
        assertEquals(47, y)
    }

    @Test
    fun flippedLabelNeverStartsOffTheLeftEdge() {
        val (x, _) = labelOrigin(10, 50, 14, 14, 700, 20, screenWidth = 640, gapPx = 5)
        assertEquals(0, x)
    }

    @Test
    fun limitsPageHasNoKeepScreenOnFooter() {
        val view = LimitsView(app)
        assertNull(findText(view, "Screen on"))
    }

    private fun findText(root: android.view.View, prefix: String): TextView? {
        if (root is TextView && root.text?.toString()?.startsWith(prefix) == true) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findText(root.getChildAt(i), prefix)?.let { return it }
            }
        }
        return null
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

}
