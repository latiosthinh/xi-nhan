package dev.xperia.aidock.ui

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.TextView
import dev.xperia.aidock.data.Settings
import dev.xperia.aidock.kiosk.ChargingKeepAlive
import java.util.Calendar

/**
 * Dark theme palette + type scale (readable at ~1 m), night-dim window
 * brightness, and a bounded burn-in pixel shift for static elements.
 */
object Theme {

    const val BG = 0xFF0A0B0D.toInt()
    const val TEXT = 0xFFECEEF1.toInt()

    // Approved palette v6 (approved-ui-v6): the only colours new UI may use.
    const val SURFACE = 0xFF131519.toInt()
    /** G13 selected tile fill (#211C1B). */
    const val SURFACE_SELECTED = 0xFF211C1B.toInt()
    const val BORDER = 0xFF1F232A.toInt()
    /** G13 selected tile border (#D97757). */
    const val BORDER_SELECTED = 0xFFD97757.toInt()

    /** G13 selection orange (glow ring, left bar, current page dot). */
    const val ORANGE = 0xFFD97757.toInt()

    /** G15 tile name colour (#F5F6F8). */
    const val NAME = 0xFFF5F6F8.toInt()
    const val DIVIDER = 0xFF1A1D22.toInt()
    const val SECTION_RULE = 0xFF2A2F37.toInt()
    const val TEXT2 = 0xFF9AA3AE.toInt()
    const val TEXT3 = 0xFF6E7782.toInt()

    /** G8 dialog/sessions-button chrome (#2E333B border, #1C2026 button). */
    const val BORDER_SOFT = 0xFF2E333B.toInt()
    const val BTN_SURFACE = 0xFF1C2026.toInt()

    /** G8 end dialog card (#171A1F) and power-icon circle (#2A1A1C). */
    const val DIALOG_BG = 0xFF171A1F.toInt()
    const val RED_BG = 0xFF2A1A1C.toInt()

    /** Limits >= 90% and the offline/dead link dot only. */
    const val RED = 0xFFF0716B.toInt()

    /** Live link dot and the working state glyph (#7EE2A8). */
    const val GREEN = 0xFF7EE2A8.toInt()

    /** Link dot while trying (ConnState.CONNECTING / RECONNECTING). */
    const val AMBER = 0xFFE5B567.toInt()

    /** Codex provider accent (#9CC2FF, limits-proto); old #10A37F matched no token. */
    const val CODEX_ACCENT = 0xFF9CC2FF.toInt()

    /** #C9CED4 accents (G8 dialog body text; not a v2 token). */
    const val TEXT_X = 0xFFC9CED4.toInt()

    /** v3 rail "End on PC" button (#1C1517 bg, #3A2A2C border). */
    const val END_BG = 0xFF1C1517.toInt()
    const val END_BORDER = 0xFF3A2A2C.toInt()

    /** G26 v46 panel surface (panel-v46): ramp #241A16 → #15110F (34%) → #0E0F11. */
    const val PANEL_GRADIENT_TOP = 0xFF241A16.toInt()
    const val PANEL_GRADIENT_MID = 0xFF15110F.toInt()
    const val PANEL_GRADIENT_BOTTOM = 0xFF0E0F11.toInt()

    /** G26 v46 panel chrome: warm border, stats top rule, row dividers. */
    const val PANEL_BORDER = 0xFF3A2A24.toInt()
    const val PANEL_TOP_RULE = 0xFF33261F.toInt()
    const val PANEL_ROW_DIVIDER = 0xFF221C19.toInt()

    /** G27 tab strip: disabled tab label (#4A515B). */
    const val TAB_DISABLED = 0xFF4A515B.toInt()

    /** G27 running rows: #1A1614 fill, #2A211D border, #7EE2A8 dot, #D9A58C model. */
    const val BG_ROW = 0xFF1A1614.toInt()
    const val BG_ROW_BORDER = 0xFF2A211D.toInt()
    const val BG_DOT = 0xFF7EE2A8.toInt()
    const val BG_MODEL = 0xFFD9A58C.toInt()

    // Legacy v1 palette: pre-v2 views only, removed when later slices migrate.
    const val CARD = 0xFF161B22.toInt()
    const val TEXT_DIM = 0xFF8B949E.toInt()
    const val OK = 0xFF3FB950.toInt()
    const val WARN = 0xFFD29922.toInt()
    const val ERR = 0xFFF85149.toInt()
    const val IDLE = 0xFF6E7681.toInt()
    const val ACCENT = 0xFF58A6FF.toInt()

    fun toneColor(t: Format.Tone): Int = when (t) {
        Format.Tone.ACTIVE -> ACCENT
        Format.Tone.WARN -> WARN
        Format.Tone.IDLE -> IDLE
        Format.Tone.DONE -> OK
        Format.Tone.ERR -> ERR
        Format.Tone.PLAIN -> TEXT
    }

    /** Stable per-provider accent (logo/pet tint fallback). */
    fun providerAccent(providerId: String): Int = when (providerId) {
        "claude" -> 0xFFD97757.toInt()
        "codex" -> CODEX_ACCENT
        else -> ACCENT
    }

    fun dp(v: Int, view: View): Int = (v * view.resources.displayMetrics.density + 0.5f).toInt()

    // ------------------------------------------------------------ night dim

    /** Whether the night-dim window covers [nowMs] (local time). */
    fun nightNow(settings: Settings, nowMs: Long = System.currentTimeMillis()): Boolean {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return NightDim.inWindow(settings.nightDimEnabled, settings.nightDimStart, settings.nightDimEnd, mins)
    }

    /**
     * Night dim (time window) and room-light dim (light sensor, [roomDark])
     * share one brightness level. Writes the window only when it changes, so
     * it is cheap to call from the tick.
     */
    fun applyNightDim(
        window: Window,
        settings: Settings,
        nowMs: Long = System.currentTimeMillis(),
        roomDark: Boolean = false,
    ) {
        val attrs = window.attributes
        val target = NightDim.target(
            nightNow = nightNow(settings, nowMs),
            roomDark = roomDark && settings.lightDimEnabled,
            level = settings.nightDimLevel,
        )
        if (attrs.screenBrightness != target) {
            attrs.screenBrightness = target
            window.attributes = attrs
        }
    }

    /** "HH:mm" → minutes since midnight; garbage → 0. */
    fun parseHm(s: String): Int = NightDim.parseHm(s)

    /** Landscape lock per settings (dashboard is landscape). */
    fun applyOrientation(activity: Activity, settings: Settings) {
        activity.requestedOrientation = if (settings.orientationLock)
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR
    }

    // ---------------------------------------------------------- burn-in guard

    /**
     * Subtle bounded pixel shift (±[maxShift] px) for static text — slow timer,
     * stops with the view. Call [attach] once per static element.
     */
    class BurnInGuard(private val maxShift: Int = 3, private val intervalMs: Long = 30_000) {
        private val handler = Handler(Looper.getMainLooper())
        private val views = ArrayList<View>(4)
        private var step = 0
        private val offsets = intArrayOf(0, 1, 2, 3, 2, 1, -1, -2, -3, -2, -1, 0)

        private val tick = object : Runnable {
            override fun run() {
                val o = offsets[step % offsets.size].coerceIn(-maxShift, maxShift)
                step++
                for (v in views) {
                    if (v.isAttachedToWindow) {
                        v.translationX = o.toFloat()
                        v.translationY = (-o / 2).toFloat()
                    }
                }
                handler.postDelayed(this, intervalMs)
            }
        }

        fun attach(v: View) {
            if (views.size >= 8) return
            views.add(v)
            if (views.size == 1) handler.postDelayed(tick, intervalMs)
        }

        fun detachAll() {
            handler.removeCallbacks(tick)
            for (v in views) {
                v.translationX = 0f
                v.translationY = 0f
            }
            views.clear()
        }
    }

    /**
     * Screen wake for banner events: FLAG_TURN_SCREEN_ON (window-add case)
     * plus a ~[holdMs] wake lock (ACQUIRE_CAUSES_WAKEUP | ON_AFTER_RELEASE)
     * so an already-attached window wakes a dimmed screen on API 26. After
     * the hold, KEEP_SCREEN_ON is re-derived from charging state instead of
     * blindly cleared, so ChargingKeepAlive's dock flag survives.
     */
    fun pulseScreenOn(window: Window, holdMs: Long = 10_000) {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        // "Keep screen on: never" must not set the flag, not even for a pulse.
        if (Settings(window.context).keepScreenOn != dev.xperia.aidock.data.KeepScreenOn.NEVER) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        runCatching {
            window.context.getSystemService(android.os.PowerManager::class.java)
                ?.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        android.os.PowerManager.ON_AFTER_RELEASE,
                    "aidock:banner",
                )?.acquire(holdMs)
        }
        Handler(Looper.getMainLooper()).postDelayed({
            ChargingKeepAlive.applyState(window)
        }, holdMs)
    }

    /** Convenience: set TextView text only when changed (no layout thrash). */
    fun setText(tv: TextView, s: String) {
        if (tv.text?.toString() != s) tv.text = s
    }
}
