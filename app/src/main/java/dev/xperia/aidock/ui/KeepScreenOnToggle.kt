package dev.xperia.aidock.ui

import android.content.Context
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import dev.xperia.aidock.R
import dev.xperia.aidock.data.KeepScreenOn

/**
 * Label shown beside the icon after a tap. Only ALWAYS has wording; charging
 * and never show nothing.
 */
fun keepScreenOnLabel(mode: KeepScreenOn): String = when (mode) {
    KeepScreenOn.ALWAYS -> I18n.t.screenAlwaysOn
    KeepScreenOn.CHARGING -> ""
    KeepScreenOn.NEVER -> ""
}

/** TalkBack label for the top-bar toggle, e.g. "Keep screen on: always". */
fun keepScreenOnDescription(mode: KeepScreenOn): String = I18n.t.keepScreenOn(mode.key)

/**
 * Top-bar keep-screen-on toggle. A 48 dp x bar-height hit target around a 14 dp
 * screen glyph (same size as the link icon). Lit (accent) for
 * [KeepScreenOn.ALWAYS]; dim for charging and never. A tap moves always <->
 * charging (never goes to always), updates the icon at once and reports the
 * new mode via [onToggle].
 *
 * The label is a normal [TextView] child of this view, placed right of the
 * glyph with [LABEL_GAP_DP] between them. The toggle is as tall as the bar and
 * the label takes the same height, so its text centre is the bar centre, which
 * is also the glyph centre. The label does not take space in the strip and
 * does not move the glyph. The toggle does not clip children so the label can
 * sit past its 48 dp box. Saving the setting and applying the window flag is
 * the owner's job.
 */
class KeepScreenOnToggle(context: Context) : FrameLayout(context) {

    private val icon = ImageView(context).apply {
        setImageResource(R.drawable.ic_keep_screen_on)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }

    /** "Screen always on" after an ALWAYS tap; hidden (and empty) otherwise. */
    private val label = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        setTextColor(Theme.TEXT2)
        maxLines = 1
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        // Opaque so the label covers whatever is under it (the count strip).
        setBackgroundColor(Theme.BG)
        visibility = GONE
    }

    /** True from an ALWAYS tap until the label starts to fade (2.5 s). */
    var labelShown: Boolean = false
        private set

    /** Text of the label while it is shown; empty when nothing is shown. */
    val labelText: String get() = if (labelShown) label.text?.toString().orEmpty() else ""

    private val handler = Handler(Looper.getMainLooper())

    private val hideLabel = Runnable {
        labelShown = false
        label.animate().cancel()
        label.animate()
            .alpha(0f)
            .setDuration(FADE_MS)
            .withEndAction { if (!labelShown) hideLabelView() }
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
        clipChildren = false
        isClickable = true
        isFocusable = true
        addView(icon)
        addView(label)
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
        if (text.isEmpty()) {
            labelShown = false
            hideLabelView()
            return
        }
        label.text = text
        label.alpha = 1f
        label.visibility = VISIBLE
        labelShown = true
        handler.postDelayed(hideLabel, LABEL_MS)
    }

    private fun hideLabelView() {
        label.animate().cancel()
        label.alpha = 1f
        label.text = ""
        label.visibility = GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(dpPx(48), widthMeasureSpec),
            resolveSize(dpPx(48), heightMeasureSpec),
        )
        // The glyph keeps its 14 dp in the hit target.
        icon.measure(
            MeasureSpec.makeMeasureSpec(dpPx(GLYPH_DP), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dpPx(GLYPH_DP), MeasureSpec.EXACTLY),
        )
        // The label is as tall as this view (the bar); its width is its text.
        label.measure(
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            MeasureSpec.makeMeasureSpec(measuredHeight, MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val cx = width / 2
        val cy = height / 2
        val iw = icon.measuredWidth
        val ih = icon.measuredHeight
        val glyphRight = cx + iw / 2
        icon.layout(cx - iw / 2, cy - ih / 2, glyphRight, cy - ih / 2 + ih)
        val lx = glyphRight + dpPx(LABEL_GAP_DP)
        label.layout(lx, 0, lx + label.measuredWidth, height)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(hideLabel)
        label.animate().cancel()
        labelShown = false
        hideLabelView()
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
        const val GLYPH_DP = 14
        const val LABEL_GAP_DP = 6
    }
}
