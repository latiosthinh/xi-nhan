package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Limit-window ring gauge (U5): Canvas-drawn track + used-% arc with the big
 * tabular number in the centre and a thin pace marker at the elapsed-time
 * percent. No chart library. Pure severity/pace mapping lives in LimitsView.kt
 * (JVM-tested); this view only draws what it is told.
 */
class RingGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 0..100 used percent; G21 callers pass 0 for an expired window. */
    var usedPercent = 0f
        set(value) {
            field = value.coerceIn(0f, 100f)
            invalidate()
        }

    /** Ring fill colour (severity): green/amber/red. */
    var fillColor: Int = Theme.GREEN
        set(value) {
            field = value
            invalidate()
        }

    /** 0..100 elapsed-time percent; null draws no marker. */
    var markerPercent: Float? = null
        set(value) {
            field = value
            invalidate()
        }

    var markerColor: Int = PACE_GREY
        set(value) {
            field = value
            invalidate()
        }

    /** Centre label ("34%"); drawn in [Theme.TEXT], tabular. */
    var centerText: String = ""
        set(value) {
            field = value
            invalidate()
        }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Theme.BORDER // #1F232A
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Theme.TEXT
        fontFeatureSettings = "tnum"
        typeface = weight600()
    }
    private val oval = RectF()

    override fun onDraw(canvas: Canvas) {
        val ringW = dp(RING_STROKE_DP).toFloat()
        val markerW = dp(MARKER_STROKE_DP).toFloat()
        val markerLen = dp(MARKER_LEN_DP).toFloat()
        // Reserve room for the marker tick sticking out past the ring.
        val inset = ringW / 2f + markerLen
        val r = min(width, height) / 2f - inset
        if (r <= 0f) return
        oval.set(width / 2f - r, height / 2f - r, width / 2f + r, height / 2f + r)

        trackPaint.strokeWidth = ringW
        canvas.drawArc(oval, 0f, 360f, false, trackPaint)

        fillPaint.strokeWidth = ringW
        fillPaint.color = fillColor
        canvas.drawArc(oval, -90f, 360f * usedPercent / 100f, false, fillPaint)

        val marker = markerPercent
        if (marker != null) {
            val a = Math.toRadians((-90.0 + 360.0 * marker.coerceIn(0f, 100f) / 100.0))
            val cx = width / 2f
            val cy = height / 2f
            markerPaint.strokeWidth = markerW
            markerPaint.color = markerColor
            canvas.drawLine(
                cx + (r - ringW / 2f - markerLen) * cos(a).toFloat(),
                cy + (r - ringW / 2f - markerLen) * sin(a).toFloat(),
                cx + (r + ringW / 2f + markerLen) * cos(a).toFloat(),
                cy + (r + ringW / 2f + markerLen) * sin(a).toFloat(),
                markerPaint,
            )
        }

        if (centerText.isNotEmpty()) {
            textPaint.textSize = dp(TEXT_DP).toFloat()
            val y = height / 2f - (textPaint.ascent() + textPaint.descent()) / 2f
            canvas.drawText(centerText, width / 2f, y, textPaint)
        }
    }

    private fun dp(v: Int): Int = Theme.dp(v, this)

    // ponytail: weight 600 is exact on API 28+; API 26-27 renders bold 700 — drop fallback at minSdk 28.
    private fun weight600(): Typeface =
        if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, 600, false)
        else Typeface.DEFAULT_BOLD

    private companion object {
        const val RING_STROKE_DP = 9
        const val MARKER_STROKE_DP = 2
        const val MARKER_LEN_DP = 6
        const val TEXT_DP = 21 // 20-22 dp tabular, per spec
    }
}

/**
 * Horizontal slide pager (no ViewPager2/AndroidX): a HorizontalScrollView with
 * one full-width page per slide that settles to the nearest page after drags
 * and flings. It consumes all horizontal gestures itself (a horizontal swipe
 * never reaches the slides' taps); vertical drags pass to the pages. The
 * nearest page is reported while swiping so the dots track the finger.
 */
class SnapPager @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : HorizontalScrollView(context, attrs) {

    /** Fires when the nearest page changes (while swiping and on settle). */
    var onPageChanged: ((Int) -> Unit)? = null

    private val inner = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private var pageWidth = 0
    private var currentPage = 0
    private var dragging = false
    private var flung = false

    private val settle = Runnable {
        if (dragging || pageWidth <= 0) return@Runnable
        val page = nearestPage()
        smoothScrollTo(page * pageWidth, 0)
        notifyPage(page)
    }

    init {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(
            inner,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT),
        )
    }

    fun clearCards() {
        inner.removeAllViews()
    }

    fun addCard(v: View) {
        inner.addView(
            v,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    fun pageCount(): Int = inner.childCount

    /** Jump/settle to a page (clamped) without animation drift. */
    fun scrollToPage(page: Int) {
        removeCallbacks(settle)
        if (pageWidth > 0) {
            val p = clampSlide(page, inner.childCount)
            currentPage = p
            scrollTo(p * pageWidth, 0)
            onPageChanged?.invoke(p)
        } else {
            currentPage = clampSlide(page, inner.childCount)
            post(settle)
        }
    }

    /** Slide index under the scroll offset (prototype `cur()`): nearest page. */
    private fun nearestPage(): Int = slideIndex(scrollX, pageWidth, inner.childCount)

    private fun notifyPage(page: Int) {
        if (page != currentPage) {
            currentPage = page
            onPageChanged?.invoke(page)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (w > 0 && inner.childCount > 0) {
            for (i in 0 until inner.childCount) {
                (inner.getChildAt(i).layoutParams as LinearLayout.LayoutParams).width = w
            }
            pageWidth = w
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (pageWidth > 0 && l != oldl) {
            notifyPage(nearestPage())
            scheduleSettle()
        }
    }

    override fun fling(velocityX: Int) {
        flung = true
        super.fling(velocityX)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                flung = false
                removeCallbacks(settle)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                // A fling settles via the scroll-idle timer; a plain drag
                // settles right after release.
                if (!flung) scheduleSettle()
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun scheduleSettle() {
        removeCallbacks(settle)
        postDelayed(settle, SETTLE_MS)
    }

    private companion object {
        /** Quiet period after the last scroll change before snapping. */
        const val SETTLE_MS = 120L
    }
}
