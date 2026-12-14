package dev.xperia.aidock

import android.content.Context
import android.content.SharedPreferences
import dev.xperia.aidock.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F12: settings persistence is skipped when the effective value is unchanged
 * — a no-op set never schedules a disk write (counted via the shared prefs
 * change listener).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsPersistenceTest {

    @Test
    fun skipsPersistWhenValueUnchanged() {
        val app = RuntimeEnvironment.getApplication()
        val settings = Settings(app)
        val prefs: SharedPreferences =
            app.getSharedPreferences("aidock_settings", Context.MODE_PRIVATE)
        val writes = mutableListOf<String>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != null) writes += key
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)

        settings.serverAddress = "192.168.1.10"
        assertEquals(listOf("server_address"), writes)
        settings.serverAddress = "192.168.1.10" // unchanged — no write
        settings.serverAddress = " 192.168.1.10 " // trims to the same — no write
        assertEquals(listOf("server_address"), writes)

        settings.soundOn = false
        settings.soundOn = false // unchanged — no write
        assertEquals(listOf("server_address", "sound_on"), writes)

        // A value equal to its default leaves the effective state untouched.
        settings.nightDimStart = "23:00"
        assertTrue(writes.none { it == "night_dim_start" })

        // A real change still persists.
        settings.nightDimStart = "22:00"
        assertEquals("night_dim_start", writes.last())
    }

    @Test
    fun alertAndSensorSettingsDefaultsAndPersist() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("aidock_settings", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = Settings(app)
        assertEquals(false, settings.flashOnNeedsYou)
        assertEquals(false, settings.lightDimEnabled)
        assertEquals(true, settings.faceDownSnooze)

        settings.flashOnNeedsYou = true
        settings.lightDimEnabled = true
        settings.faceDownSnooze = false
        val again = Settings(app)
        assertEquals(true, again.flashOnNeedsYou)
        assertEquals(true, again.lightDimEnabled)
        assertEquals(false, again.faceDownSnooze)
    }
}
