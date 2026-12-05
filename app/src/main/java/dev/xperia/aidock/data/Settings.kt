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
}

/**
 * All user-tunable settings, persisted in MODE_PRIVATE SharedPreferences.
 */
class Settings(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("aidock_settings", Context.MODE_PRIVATE)

    var serverAddress: String
        get() = prefs.getString(KEY_ADDRESS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ADDRESS, value.trim()).apply()

    var serverPort: Int
        get() = prefs.getInt(KEY_PORT, 8765)
        set(value) = prefs.edit().putInt(KEY_PORT, value).apply()

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TOKEN, value).apply()

    var soundOn: Boolean
        get() = prefs.getBoolean(KEY_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_SOUND, value).apply()

    // ponytail: stub keeps Theme.applyOrientation compiling (Theme.kt locked this slice) — delete both when Theme.kt is editable.
    val orientationLock: Boolean get() = true

    var nightDimEnabled: Boolean
        get() = prefs.getBoolean(KEY_NIGHT_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_NIGHT_ENABLED, value).apply()

    /** "HH:mm" local time, default 23:00. */
    var nightDimStart: String
        get() = prefs.getString(KEY_NIGHT_START, "23:00") ?: "23:00"
        set(value) = prefs.edit().putString(KEY_NIGHT_START, value).apply()

    /** "HH:mm" local time, default 07:00. */
    var nightDimEnd: String
        get() = prefs.getString(KEY_NIGHT_END, "07:00") ?: "07:00"
        set(value) = prefs.edit().putString(KEY_NIGHT_END, value).apply()

    /** 0.05..1.0 window screen brightness during night dim. */
    var nightDimLevel: Float
        get() = prefs.getFloat(KEY_NIGHT_LEVEL, 0.3f)
        set(value) = prefs.edit().putFloat(KEY_NIGHT_LEVEL, value.coerceIn(0.05f, 1f)).apply()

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
    }
}
