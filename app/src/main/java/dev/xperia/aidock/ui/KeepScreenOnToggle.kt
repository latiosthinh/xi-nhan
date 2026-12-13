package dev.xperia.aidock.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import dev.xperia.aidock.R
import dev.xperia.aidock.data.KeepScreenOn

/** Label shown beside the icon after a tap; the new mode decides the wording. */
fun keepScreenOnLabel(mode: KeepScreenOn): String = when (mode) {
    KeepScreenOn.ALWAYS -> "Screen always on"
    KeepScreenOn.CHARGING -> "On while charging"
    KeepScreenOn.NEVER -> "System timeout"
}

/** TalkBack label for the top-bar toggle, e.g. "Keep screen on: always". */
fun keepScreenOnDescription(mode: KeepScreenOn): String = "Keep screen on: ${mode.key}"

/**
 * Screen origin of the label beside the glyph: [gapPx] right of the glyph's
 * right edge, vertically centred on the glyph's middle. When the right side
 * would run past [screenWidth], the label goes left of the glyph instead,
 * with the same gap. Pure so it can be unit-tested.
 */
fun labelOrigin(
    glyphLeft: Int,
    glyphTop: Int,
    glyphWidth: Int,
    glyphHeight: Int,
    labelWidth: Int,
    labelHeight: Int,
    screenWidth: Int,
    gapPx: Int,
): Pair<Int, Int> {
    val y = glyphTop + glyphHeight / 2 - labelHeight / 2
    val rightX = glyphLeft + glyphWidth + gapPx
    val x = if (rightX + labelWidth <= screenWidth) {
        rightX
    } else {
        (glyphLeft - gapPx - labelWidth).coerceAtLeast(0)
    }
    return x to y
}

/**
 * Top-bar keep-screen-on toggle. A 48 dp hit target around a 14 dp screen
 * glyph (same size as the link icon). Lit (accent) for [KeepScreenOn.ALWAYS];
 * dim for charging and never. A tap moves always <-> charging (never goes to
 * always), updates the icon at once, shows [keepScreenOnLabel] to the right of
 * the icon for [LABEL_MS] and reports the new mode via [onToggle].
 *
 * The label is shown in a [PopupWindow], not as a child view, so no parent
 * (the top-bar strip, this toggle) can clip it. It takes no space in the
 * strip, so the counts do not move. Saving the setting and applying the window
 * flag is the owner's job.
 */
class KeepScreenOnToggle(context: Context) : FrameLayout(context) {

    private val icon = ImageView(context).apply {
        setImageResource(R.drawable.ic_keep_screen_on)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    /** Content of the popup; never added as a child of this view. */
    private val label = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        setTextColor(Theme.TEXT2)
        maxLines = 1
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        // No side padding: the gap to the glyph is the only space, so the
        // visible text sits exactly LABEL_GAP_DP from the glyph.
        setPadding(0, dpPx(2), 0, dpPx(2))
    }

    private val popup = PopupWindow(label, WRAP, WRAP).apply {
        isFocusable = false
        isTouchable = false
        isOutsideTouchable = false
        isClippingEnabled = true
        animationStyle = 0
        setBackgroundDrawable(ColorDrawable(Theme.BG))
    }

    /** True from a tap until the label has hidden (2.5 s, then a short fade). */
    var labelShown: Boolean = false
        private set

    /** Text of the label; empty before the first tap. */
    val labelText: String get() = label.text?.toString().orEmpty()

    private val handler = Handler(Looper.getMainLooper())

    private val hideLabel = Runnable {
        labelShown = false
        label.animate().cancel()
        label.animate()
            .alpha(0f)
            .setDuration(FADE_MS)
            .withEndAction { if (!labelShown) dismissPopup() }
            .start()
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
        addView(icon)
        setOnClickListener {
            mode = mode.toggled()
            showLabel(keepScreenOnLabel(mode))
            onToggle?.invoke(mode)
        }
        render()
    }

    private fun showLabel(text: String) {
        handler.removeCallbacks(hideLabel)
        label.animate().cancel()
        label.text = text
        label.alpha = 1f
        labelShown = true
        handler.postDelayed(hideLabel, LABEL_MS)
        presentPopup()
    }

    /**
     * Puts the label right of the glyph, vertically centred on it. Uses screen
     * coordinates of the glyph itself (not the 48 dp box, not window-relative),
     * so status bar and cutout insets do not shift it. Needs an attached view
     * with a window token; otherwise it does nothing (the state fields above
     * still update).
     */
    private fun presentPopup() {
        if (!isAttachedToWindow || windowToken == null) return
        label.measure(
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val lw = label.measuredWidth
        val lh = label.measuredHeight
        val loc = IntArray(2)
        icon.getLocationOnScreen(loc)
        val (x, y) = labelOrigin(
            glyphLeft = loc[0],
            glyphTop = loc[1],
            glyphWidth = icon.width,
            glyphHeight = icon.height,
            labelWidth = lw,
            labelHeight = lh,
            screenWidth = resources.displayMetrics.widthPixels,
            gapPx = dpPx(LABEL_GAP_DP),
        )
        if (popup.isShowing) {
            popup.update(x, y, lw, lh, true)
        } else {
            popup.showAtLocation(this, Gravity.TOP or Gravity.START, x, y)
        }
    }

    private fun dismissPopup() {
        if (popup.isShowing) popup.dismiss()
        label.alpha = 1f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(dpPx(48), widthMeasureSpec),
            resolveSize(dpPx(48), heightMeasureSpec),
        )
        // The glyph keeps its 14 dp in the 48 dp hit target.
        icon.measure(
            MeasureSpec.makeMeasureSpec(dpPx(14), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dpPx(14), MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val cx = width / 2
        val cy = height / 2
        val iw = icon.measuredWidth
        val ih = icon.measuredHeight
        icon.layout(cx - iw / 2, cy - ih / 2, cx - iw / 2 + iw, cy - ih / 2 + ih)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(hideLabel)
        label.animate().cancel()
        labelShown = false
        dismissPopup()
        super.onDetachedFromWindow()
    }

    private fun render() {
        icon.imageTintList = ColorStateList.valueOf(if (mode.iconLit) Theme.ACCENT else Theme.TEXT3)
        contentDescription = keepScreenOnDescription(mode)
    }

    private fun dpPx(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val LABEL_MS = 2_500L
        const val FADE_MS = 250L
        const val LABEL_GAP_DP = 5
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
