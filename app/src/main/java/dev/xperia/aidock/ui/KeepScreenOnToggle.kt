package dev.xperia.aidock.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import dev.xperia.aidock.R
import dev.xperia.aidock.data.KeepScreenOn

/** Toast shown after a tap; the new mode decides the wording. */
fun keepScreenOnToast(mode: KeepScreenOn): String =
    if (mode == KeepScreenOn.ALWAYS) "Screen stays on" else "Screen stays on while charging"

/** TalkBack label for the top-bar toggle, e.g. "Keep screen on: always". */
fun keepScreenOnDescription(mode: KeepScreenOn): String = "Keep screen on: ${mode.key}"

/**
 * Top-bar keep-screen-on toggle. A 48 dp hit target around a 14 dp screen
 * glyph (same size as the link icon). Lit (accent) for [KeepScreenOn.ALWAYS];
 * dim for charging and never. A tap moves always <-> charging (never goes to
 * always), updates the icon at once and reports the new mode via [onToggle].
 * Saving the setting and applying the window flag is the owner's job.
 */
class KeepScreenOnToggle(context: Context) : FrameLayout(context) {

    private val icon = ImageView(context).apply {
        setImageResource(R.drawable.ic_keep_screen_on)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    /** Current mode; setting it re-renders the icon. */
    var mode: KeepScreenOn = KeepScreenOn.CHARGING
        set(value) {
            field = value
            render()
        }

    /** Called after a tap with the new mode (already shown on the icon). */
    var onToggle: ((KeepScreenOn) -> Unit)? = null

    /** Colour the glyph is tinted with right now (lit accent or dim). */
    val tintColor: Int get() = icon.imageTintList?.defaultColor ?: 0

    init {
        isClickable = true
        isFocusable = true
        addView(
            icon,
            LayoutParams(dpPx(14), dpPx(14), Gravity.CENTER),
        )
        setOnClickListener {
            mode = mode.toggled()
            onToggle?.invoke(mode)
        }
        render()
    }

    private fun render() {
        icon.imageTintList = ColorStateList.valueOf(if (mode.iconLit) Theme.ACCENT else Theme.TEXT3)
        contentDescription = keepScreenOnDescription(mode)
    }

    private fun dpPx(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
