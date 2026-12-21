package dev.xperia.aidock.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Pinned project names (G12/G13). Pure logic + a tiny persistence hook, so
 * the round-trip is JVM-testable; [Settings.pins] wires it to SharedPreferences.
 * API: [isPinned] / [toggle] / [set].
 */
class ProjectPins(
    initial: Set<String> = emptySet(),
    private val save: (Set<String>) -> Unit = {},
) {
    private val names = java.util.TreeSet(initial)

    fun isPinned(project: String): Boolean = project in names

    /** Toggle and persist; returns the new pinned state. */
    fun toggle(project: String): Boolean {
        val now = !isPinned(project)
        set(project, now)
        return now
    }

    fun set(project: String, pinned: Boolean) {
        if (pinned) names.add(project) else names.remove(project)
        save(names.toSet())
    }

    fun snapshot(): Set<String> = names.toSet()

    /**
     * Multi-PC keys are `host/project`. Pins saved while only one PC was in
     * view were plain project names: they belong to the hub's own PC [host].
     */
    fun migrateToHost(host: String) {
        if (host.isEmpty() || names.none { !it.contains('/') }) return
        val migrated = names.map { if (it.contains('/')) it else "$host/$it" }
        names.clear()
        names.addAll(migrated)
        save(names.toSet())
    }
}

/**
 * "Keep screen on" mode (phone setting, also pushed from the PC as
 * `keep_screen_on`). [CHARGING] is the default: the flag only while charging.
 * [ALWAYS] sets it whenever the dock is in front. [NEVER] never sets it, so
 * the system screen timeout applies. Night dim applies in every mode.
 */
enum class KeepScreenOn(val key: String) {
    CHARGING("charging"),
    ALWAYS("always"),
    NEVER("never");

    /** Whether FLAG_KEEP_SCREEN_ON should be set for this mode and charge state. */
    fun keepsOn(charging: Boolean): Boolean = when (this) {
        CHARGING -> charging
        ALWAYS -> true
        NEVER -> false
    }

    /**
     * Top-bar toggle target: always <-> charging. [NEVER] (PC-only) taps to
     * [ALWAYS].
     */
    fun toggled(): KeepScreenOn = if (this == ALWAYS) CHARGING else ALWAYS

    /** Top-bar icon is lit only for [ALWAYS]; charging and never show dim. */
    val iconLit: Boolean get() = this == ALWAYS

    companion object {
        /** Unknown or missing stored value -> [CHARGING] (today's behaviour). */
        fun parse(stored: String?): KeepScreenOn =
            entries.firstOrNull { it.key == stored } ?: CHARGING
    }
}

/**
 * All user-tunable settings, persisted in MODE_PRIVATE SharedPreferences.
 */
class Settings(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("aidock_settings", Context.MODE_PRIVATE)

    /**
     * F12: touch every key on a WORKER thread so the prefs file load (disk
     * read + XML parse) happens there — the first main-thread get would block
     * on it. Later gets are memory-only.
     */
    fun warm() {
        @Suppress("UNUSED_EXPRESSION")
        prefs.all
    }

    // F12: persistence is skipped when the effective value is unchanged —
    // a no-op set never schedules a disk write.

    var serverAddress: String
        get() = prefs.getString(KEY_ADDRESS, "") ?: ""
        set(value) {
            val v = value.trim()
            if (v != serverAddress) prefs.edit().putString(KEY_ADDRESS, v).apply()
        }

    var serverPort: Int
        get() = prefs.getInt(KEY_PORT, 8765)
        set(value) {
            if (value != serverPort) prefs.edit().putInt(KEY_PORT, value).apply()
        }

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) {
            if (value != token) prefs.edit().putString(KEY_TOKEN, value).apply()
        }

    var soundOn: Boolean
        get() = prefs.getBoolean(KEY_SOUND, true)
        set(value) {
            if (value != soundOn) prefs.edit().putBoolean(KEY_SOUND, value).apply()
        }

    // ponytail: stub keeps Theme.applyOrientation compiling (Theme.kt locked this slice) — delete both when Theme.kt is editable.
    val orientationLock: Boolean get() = true

    var nightDimEnabled: Boolean
        get() = prefs.getBoolean(KEY_NIGHT_ENABLED, false)
        set(value) {
            if (value != nightDimEnabled) prefs.edit().putBoolean(KEY_NIGHT_ENABLED, value).apply()
        }

    /** "HH:mm" local time, default 23:00. */
    var nightDimStart: String
        get() = prefs.getString(KEY_NIGHT_START, "23:00") ?: "23:00"
        set(value) {
            if (value != nightDimStart) prefs.edit().putString(KEY_NIGHT_START, value).apply()
        }

    /** "HH:mm" local time, default 07:00. */
    var nightDimEnd: String
        get() = prefs.getString(KEY_NIGHT_END, "07:00") ?: "07:00"
        set(value) {
            if (value != nightDimEnd) prefs.edit().putString(KEY_NIGHT_END, value).apply()
        }

    /** 0.05..1.0 window screen brightness during night dim. */
    var nightDimLevel: Float
        get() = prefs.getFloat(KEY_NIGHT_LEVEL, 0.3f)
        set(value) {
            val v = value.coerceIn(0.05f, 1f)
            if (v != nightDimLevel) prefs.edit().putFloat(KEY_NIGHT_LEVEL, v).apply()
        }

    /** Blink the camera flash when an agent needs you; off by default. */
    var flashOnNeedsYou: Boolean
        get() = prefs.getBoolean(KEY_FLASH, false)
        set(value) {
            if (value != flashOnNeedsYou) prefs.edit().putBoolean(KEY_FLASH, value).apply()
        }

    /** Dim to [nightDimLevel] while the room is dark (light sensor); off by default. */
    var lightDimEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIGHT_DIM, false)
        set(value) {
            if (value != lightDimEnabled) prefs.edit().putBoolean(KEY_LIGHT_DIM, value).apply()
        }

    /** Silence alerts (sound, flash, screen wake) while the phone lies face down; on by default. */
    var faceDownSnooze: Boolean
        get() = prefs.getBoolean(KEY_FACE_DOWN, true)
        set(value) {
            if (value != faceDownSnooze) prefs.edit().putBoolean(KEY_FACE_DOWN, value).apply()
        }

    /**
     * UI language: "auto" (follow the phone), "en" or "vi". Also pushed from
     * the PC as `language`. Unknown stored values read as "auto".
     */
    var language: String
        get() = prefs.getString(KEY_LANGUAGE, LANGUAGE_AUTO)?.takeIf { it in LANGUAGES } ?: LANGUAGE_AUTO
        set(value) {
            val v = value.takeIf { it in LANGUAGES } ?: LANGUAGE_AUTO
            if (v != language) prefs.edit().putString(KEY_LANGUAGE, v).apply()
        }

    /** Keep-screen-on mode; default [KeepScreenOn.CHARGING]. */
    var keepScreenOn: KeepScreenOn
        get() = KeepScreenOn.parse(prefs.getString(KEY_KEEP_SCREEN_ON, null))
        set(value) {
            if (value != keepScreenOn) prefs.edit().putString(KEY_KEEP_SCREEN_ON, value.key).apply()
        }

    /** G12/G13 pinned project names, kept across restarts and data refreshes. */
    val pins: ProjectPins by lazy {
        val saved = prefs.getStringSet(KEY_PINS, emptySet())?.toSet() ?: emptySet()
        ProjectPins(saved) { names -> prefs.edit().putStringSet(KEY_PINS, names).apply() }
    }

    companion object {
        private const val KEY_ADDRESS = "server_address"
        private const val KEY_PORT = "server_port"
        private const val KEY_TOKEN = "token"
        private const val KEY_SOUND = "sound_on"
        private const val KEY_NIGHT_ENABLED = "night_dim_enabled"
        private const val KEY_NIGHT_START = "night_dim_start"
        private const val KEY_NIGHT_END = "night_dim_end"
        private const val KEY_NIGHT_LEVEL = "night_dim_level"
        private const val KEY_PINS = "pinned_projects"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_FLASH = "flash_on_needs_you"
        private const val KEY_LIGHT_DIM = "light_dim_enabled"
        private const val KEY_FACE_DOWN = "face_down_snooze"
        private const val KEY_LANGUAGE = "language"

        const val LANGUAGE_AUTO = "auto"

        /** Stored `language` values, in Settings-screen order. */
        val LANGUAGES = listOf(LANGUAGE_AUTO, "en", "vi")
    }
}
