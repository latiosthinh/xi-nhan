package dev.xperia.aidock.ui

import android.view.WindowManager
import dev.xperia.aidock.data.NotificationKind

/**
 * Which parts of an alert fire. Pure, so every combination is JVM-testable.
 * Face down silences the sound, the flash and the screen wake (the banner
 * still shows, for when the phone is turned back over). The flash is only
 * for "needs you", and stays off during the night-dim window.
 */
object AlertPolicy {

    fun sound(soundOn: Boolean, faceDown: Boolean): Boolean = soundOn && !faceDown

    fun wake(faceDown: Boolean): Boolean = !faceDown

    fun flash(
        kind: NotificationKind,
        flashEnabled: Boolean,
        faceDown: Boolean,
        nightNow: Boolean,
    ): Boolean = flashEnabled && kind == NotificationKind.WAITING && !faceDown && !nightNow
}

/** Night-dim and room-light brightness rules (pure). */
object NightDim {

    /** Window brightness meaning "follow the system" (-1f). */
    const val NONE = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    /** "HH:mm" -> minutes since midnight; garbage -> 0. */
    fun parseHm(s: String): Int {
        val parts = s.trim().split(':')
        if (parts.size != 2) return 0
        val h = parts[0].toIntOrNull() ?: return 0
        val m = parts[1].toIntOrNull() ?: return 0
        if (h !in 0..23 || m !in 0..59) return 0
        return h * 60 + m
    }

    /** Whether [minuteOfDay] falls in the [start, end) window; wraps past midnight. */
    fun inWindow(enabled: Boolean, start: String, end: String, minuteOfDay: Int): Boolean {
        if (!enabled) return false
        val s = parseHm(start)
        val e = parseHm(end)
        return if (s <= e) minuteOfDay in s until e else minuteOfDay >= s || minuteOfDay < e
    }

    /**
     * Target window brightness: [level] (0.05..1) when the night window is
     * on or the light sensor says the room is dark, else [NONE].
     */
    fun target(nightNow: Boolean, roomDark: Boolean, level: Float): Float =
        if (nightNow || roomDark) level.coerceIn(0.05f, 1f) else NONE
}
