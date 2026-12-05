package dev.xperia.aidock.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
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

// ------------------------------------------- animation phases (pure, uptime ms)

/** Working glyph: one slow turn per 2.4 s. */
const val WORKING_TURN_MS = 2400L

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

/**
 * THE shared icon ticker (hard budget: never one animator per view). A single
 * infinite [ValueAnimator] drives every attached [StateIconView] through this
 * attach-registry: started on the first attach, cancelled on the last detach;
 * each view unregisters on its own detach.
 */
internal object StateIconTicker {

    private val views = ArrayList<StateIconView>(8)
    private var animator: ValueAnimator? = null

    fun register(v: StateIconView) {
        views.add(v)
        if (views.size == 1) start()
    }

    fun unregister(v: StateIconView) {
        views.remove(v)
        if (views.isEmpty()) stop()
    }

    /** Test hook: attached icon count. */
    internal fun activeCount(): Int = views.size

    /** Test hook: whether the one shared animator is running. */
    internal fun isRunning(): Boolean = animator != null

    private fun start() {
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = WORKING_TURN_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                for (i in 0 until views.size) views[i].tick(now)
            }
            start()
        }
    }

    private fun stop() {
        animator?.cancel()
        animator = null
    }
}

/**
 * One tinted state glyph. Draws the vector drawable for [icon]: WORKING
 * rotates one turn / 2.4 s and scale-pulses 0.9..1.0; BACKGROUND draws the
 * terminal plus its blinking `_` cursor (the vector has no `_`); IDLE and
 * NEEDS_YOU are static. Only this view (and its icon peers) invalidate per frame, all off
 * the one shared [StateIconTicker]. contentDescription carries the state word
 * (or [desc] like "2 working").
 */
class StateIconView @JvmOverloads constructor(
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        StateIconTicker.register(this)
    }

    override fun onDetachedFromWindow() {
        StateIconTicker.unregister(this)
        super.onDetachedFromWindow()
    }

    /** Shared-ticker frame: update only what the icon animates. */
    fun tick(uptimeMs: Long) {
        when (icon) {
            StateIcon.WORKING -> invalidate()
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
