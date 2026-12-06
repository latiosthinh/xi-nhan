package dev.xperia.aidock.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import dev.xperia.aidock.data.SessionState
import kotlin.math.cos

/**
 * U2 state glyphs: one custom view per icon, ONE shared ticker for all of
 * them (Mali-T720 animation budget). Pure model (icon selection, phase maths)
 * is JVM-tested; the view only draws and invalidates itself.
 */

/** The session-state glyphs (Done keeps its dot + word chip). */
enum class StateIcon(val word: String) {
    WORKING("Working"),
    BACKGROUND("Background"),
    IDLE("Idle"),
    NEEDS_YOU("Needs you"),
    ;
}

/** Icon for a session state; Waiting/Done have none (null — word chips stay). */
fun stateIconFor(state: SessionState): StateIcon? = when (state) {
    SessionState.WORKING -> StateIcon.WORKING
    SessionState.BACKGROUND -> StateIcon.BACKGROUND
    SessionState.IDLE -> StateIcon.IDLE
    SessionState.WAITING, SessionState.DONE -> null
}

/** The state tint (#7EE2A8 / #9CC2FF / #98A1AC / #FFFFFF). */
fun stateIconColor(icon: StateIcon): Int = when (icon) {
    StateIcon.WORKING -> CHIP_WORKING
    StateIcon.BACKGROUND -> CHIP_BACKGROUND
    StateIcon.IDLE -> CHIP_IDLE
    StateIcon.NEEDS_YOU -> CHIP_NEEDS_YOU
}

/** Whether [icon] animates continuously (needs the shared clock). */
private fun isAnimatedIcon(icon: StateIcon): Boolean =
    icon == StateIcon.WORKING || icon == StateIcon.BACKGROUND

// ------------------------------------------- animation phases (pure, uptime ms)

/** Working glyph: one slow turn per 2.4 s. */
const val WORKING_TURN_MS = 2400L

/** Working glyph redraw step: 10 redraws/s instead of one per vsync (perf). */
const val WORKING_STEP_MS = 100L

/** Terminal cursor: 1 Hz blink (500 ms on, 500 ms off). */
const val CURSOR_BLINK_MS = 500L

/** Rotation for [uptimeMs], 0..360 over one [WORKING_TURN_MS] turn. */
fun workingRotationDeg(uptimeMs: Long): Float =
    ((uptimeMs % WORKING_TURN_MS + WORKING_TURN_MS) % WORKING_TURN_MS) * 360f / WORKING_TURN_MS

/** Smooth 0.9..1.0 scale pulse on the same 2.4 s loop. */
fun workingScale(uptimeMs: Long): Float {
    val phase = 2.0 * Math.PI * ((uptimeMs % WORKING_TURN_MS + WORKING_TURN_MS) % WORKING_TURN_MS) / WORKING_TURN_MS
    return 0.95f + 0.05f * cos(phase).toFloat()
}

/** Terminal cursor visibility at [uptimeMs] (1 Hz blink). */
fun cursorOn(uptimeMs: Long): Boolean = ((uptimeMs / CURSOR_BLINK_MS) % 2L + 2L) % 2L == 0L

/** Next cursor flip strictly after [uptimeMs] (a blink boundary). */
fun cursorNextFlipUptime(uptimeMs: Long): Long =
    (uptimeMs / CURSOR_BLINK_MS + 1L) * CURSOR_BLINK_MS

/**
 * THE shared icon clock (hard budget: never one animator per view). Only
 * visibly-animating icons register: WORKING glyphs get one infinite
 * [ValueAnimator] frame loop, BACKGROUND cursors get a single wake-up posted at
 * their next blink boundary ([cursorNextFlipUptime]) — never per-frame polls.
 * Static glyphs (IDLE / NEEDS_YOU) never register, so a screen of them runs
 * zero clock callbacks and no animator at all.
 */
internal object StateIconTicker {

    private val working = ArrayList<StateIconView>(4)
    private val cursors = ArrayList<StateIconView>(4)
    private var animator: ValueAnimator? = null
    private val handler = Handler(Looper.getMainLooper())
    private var cursorWakeAt = 0L
    private var clockCount = 0L

    private val cursorWake = Runnable {
        cursorWakeAt = 0L
        val now = SystemClock.uptimeMillis()
        for (i in 0 until cursors.size) {
            clockCount++
            cursors[i].tick(now)
        }
        if (cursors.isNotEmpty()) scheduleCursorWake()
    }

    /** Test hook: icon-clock callbacks delivered to icons (no logging). */
    internal fun clockCallbacks(): Long = clockCount

    /** Test hook: uptime of the pending cursor blink wake, 0 when none. */
    internal fun nextCursorWakeUptime(): Long = cursorWakeAt

    fun register(v: StateIconView) {
        when (v.icon) {
            StateIcon.WORKING -> {
                if (!working.contains(v)) {
                    working.add(v)
                    if (working.size == 1) startFrames()
                }
            }
            StateIcon.BACKGROUND -> {
                if (!cursors.contains(v)) {
                    cursors.add(v)
                    if (cursors.size == 1) scheduleCursorWake()
                }
            }
            // Static glyphs never need the clock.
            StateIcon.IDLE, StateIcon.NEEDS_YOU -> Unit
        }
    }

    fun unregister(v: StateIconView) {
        val hadWorking = working.remove(v)
        val hadCursors = cursors.remove(v)
        if (hadWorking && working.isEmpty()) stopFrames()
        if (hadCursors && cursors.isEmpty()) {
            handler.removeCallbacks(cursorWake)
            cursorWakeAt = 0L
        }
    }

    /** Test hook: clock-registered icon count. */
    internal fun activeCount(): Int = working.size + cursors.size

    /** Test hook: whether the shared clock has any demand (frame loop or blink wake). */
    internal fun isRunning(): Boolean = animator != null || cursorWakeAt != 0L

    private fun startFrames() {
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = WORKING_TURN_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                for (i in 0 until working.size) {
                    clockCount++
                    working[i].tick(now)
                }
            }
            start()
        }
    }

    private fun stopFrames() {
        animator?.cancel()
        animator = null
    }

    private fun scheduleCursorWake() {
        val now = SystemClock.uptimeMillis()
        val at = cursorNextFlipUptime(now)
        cursorWakeAt = at
        handler.postDelayed(cursorWake, at - now)
    }
}

/**
 * One tinted state glyph. Draws the vector drawable for [icon]: WORKING
 * rotates one turn / 2.4 s and scale-pulses 0.9..1.0; BACKGROUND draws the
 * terminal plus its blinking `_` cursor (the vector has no `_`); IDLE and
 * NEEDS_YOU are static. Only visibly-animating icons join the shared
 * [StateIconTicker] (visible AND animated: static glyphs and hidden panes cost
 * zero clock callbacks) and un-register on window, ancestor, overlay (detach)
 * or lifecycle (window) visibility changes and on static glyph switches.
 * contentDescription carries the state word (or [desc] like "2 working").
 */
open class StateIconView @JvmOverloads constructor(
    context: Context,
    icon: StateIcon,
    color: Int = stateIconColor(icon),
    desc: String? = null,
    sizeDp: Int = 12,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val sizePx = Theme.dp(sizeDp, this)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cursorRect = RectF()

    /** The glyph shown; rebinds swap the drawable + a11y label. */
    var icon: StateIcon = icon
        set(value) {
            if (field == value) return
            field = value
            refreshGlyph()
            // Re-route the clock: static switches unregister, animated ones
            // re-register into the right bucket.
            if (registered) {
                registered = false
                StateIconTicker.unregister(this)
            }
            syncTicker()
        }

    /** Tint (state colour); rebinds re-tint the drawable. */
    var color: Int = color
        set(value) {
            if (field == value) return
            field = value
            refreshGlyph()
        }

    /** TalkBack label override (e.g. "2 working"); defaults to the state word. */
    var desc: String? = desc
        set(value) {
            if (field == value) return
            field = value
            contentDescription = value ?: icon.word
        }

    private var glyph: Drawable? = null
    private var cursorVisible = true
    private var workingStep = -1L
    private var registered = false
    private var windowHidden = false

    init {
        contentDescription = desc ?: icon.word
        refreshGlyph()
    }

    private fun refreshGlyph() {
        val res = when (icon) {
            StateIcon.WORKING -> dev.xperia.aidock.R.drawable.ic_state_working
            StateIcon.BACKGROUND -> dev.xperia.aidock.R.drawable.ic_state_background
            StateIcon.IDLE -> dev.xperia.aidock.R.drawable.ic_state_idle
            StateIcon.NEEDS_YOU -> dev.xperia.aidock.R.drawable.ic_state_needs_you
        }
        glyph = context.getDrawable(res)?.apply {
            setTint(color)
        }
        contentDescription = desc ?: icon.word
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(sizePx, widthMeasureSpec),
            resolveSize(sizePx, heightMeasureSpec),
        )
    }

    /** Join the shared clock only while visibly animating. */
    private fun syncTicker() {
        // isAttachedToWindow first: visibility callbacks can fire mid-construction.
        val should = isAttachedToWindow && isShown && !windowHidden && isAnimatedIcon(icon)
        if (should == registered) return
        registered = should
        if (should) {
            if (icon == StateIcon.BACKGROUND) {
                cursorVisible = cursorOn(SystemClock.uptimeMillis())
            }
            StateIconTicker.register(this)
        } else {
            StateIconTicker.unregister(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        if (registered) {
            registered = false
            StateIconTicker.unregister(this)
        }
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowHidden = visibility != View.VISIBLE
        syncTicker()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncTicker()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        syncTicker()
    }

    /** Shared-clock delivery (working frame / cursor blink wake). */
    fun tick(uptimeMs: Long) {
        when (icon) {
            StateIcon.WORKING -> {
                // Draw only when the 100 ms step changes (see WORKING_STEP_MS).
                val step = (uptimeMs % WORKING_TURN_MS) / WORKING_STEP_MS
                if (step != workingStep) {
                    workingStep = step
                    invalidate()
                }
            }
            StateIcon.BACKGROUND -> {
                val on = cursorOn(uptimeMs)
                if (on != cursorVisible) {
                    cursorVisible = on
                    invalidate()
                }
            }
            // Static — never redraws on the ticker.
            StateIcon.IDLE, StateIcon.NEEDS_YOU -> Unit
        }
    }

    override fun onDraw(canvas: Canvas) {
        val g = glyph ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        when (icon) {
            StateIcon.WORKING -> {
                val now = SystemClock.uptimeMillis()
                canvas.save()
                canvas.rotate(workingRotationDeg(now), w / 2f, h / 2f)
                val s = workingScale(now)
                canvas.scale(s, s, w / 2f, h / 2f)
                g.setBounds(0, 0, width, height)
                g.draw(canvas)
                canvas.restore()
            }
            StateIcon.BACKGROUND -> {
                g.setBounds(0, 0, width, height)
                g.draw(canvas)
                if (cursorVisible) {
                    // The missing `_` of the terminal glyph: a small bar in the
                    // icon's own tint, sized off the 24-unit viewport.
                    val u = w / 24f
                    paint.color = color
                    cursorRect.set(13.4f * u, 15.1f * u, 16.6f * u, 16.6f * u)
                    canvas.drawRect(cursorRect, paint)
                }
            }
            StateIcon.IDLE, StateIcon.NEEDS_YOU -> {
                g.setBounds(0, 0, width, height)
                g.draw(canvas)
            }
        }
    }
}
