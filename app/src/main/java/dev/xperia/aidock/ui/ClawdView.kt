package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.xperia.aidock.data.frameAt

/**
 * Plays one clawd atlas animation (assets/clawd/<stem>/). Draws the current
 * frame per the [ClawdPlacement] rules (G20/G11): [Placement.TILE] draws at
 * the ONE G20 scale — exactly 5 device px per art unit (5/manifest.scale
 * device px per render px) — so every tile animation shows the crab at the
 * same size and no effect is ever clipped; [Placement.BANNER] (default)
 * keeps the banner's larger creature at an integer draw factor. Dest rects
 * are whole pixels and positioned so the manifest `anchor` (canonical torso
 * centre) lands at the rule's target; the effects overflow and the host tile
 * clips them at its edge. `isFilterBitmap` stays false (nearest-neighbour).
 * No background is painted: the host tile colour shows through the
 * transparent atlas cells.
 *
 * Frame clock: ONE process-wide [ClawdTicker] advances every VISIBLE,
 * DRAWABLE and ADVANCING participant — shown, atlas-ready, non-terminal, and
 * not fully occluded — and requests draws via postInvalidateOnAnimation(), so
 * all clawd draws batch into a single vsync traversal instead of N
 * independent Handler timers at N separate phases. A view only invalidates
 * when its frame index actually changes, so the shipped fps/frame counts are
 * unchanged. Creatures under an opaque overlay (e.g. the modal banner) leave
 * the clock and cost zero callbacks; a merely translucent or partial cover
 * keeps them animating. Placement geometry is memoized ([ClawdPlacement.Placer])
 * so draws allocate nothing. All draw objects are preallocated.
 */
open class ClawdView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint().apply { isFilterBitmap = false }
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val placer = ClawdPlacement.Placer()
    private val locBuf = IntArray(2)

    /** G20/G11 placement rule; set to [Placement.TILE] in the grid's tiles. */
    var placement: Placement = Placement.BANNER

    /**
     * Optional right clip in view-local px (fix round 1): stops the frame art
     * before it can draw behind the tile's text column. Set by the grid; null
     * = no clip (banner/rail callers unchanged). Upward/downward/left overflow
     * is unaffected — the host tile clips it at its edge.
     */
    var clipRightPx: Int? = null

    private var stem: String = ""
    private var entry: ClawdFrameCache.Entry? = null
    private var elapsedMs = 0L
    private var running = false
    private var windowHidden = false

    /** Current animation frame, -1 until the first advance/draw (test-readable). */
    internal var lastFrameIndex = -1

    /**
     * Animation-phase offset within the 20 fps frame period: spreads per-view
     * frame changes across ticks so one vsync never redraws every clawd at
     * once (fps and frame counts unchanged). Assigned at first attach.
     */
    internal var phaseMs = 0L

    private var treeObserver: ViewTreeObserver? = null

    /**
     * Coverage re-check triggers: an overlay showing/hiding or scrolling under
     * a creature can fully occlude it without any visibility change on the
     * creature itself (banner fades are swept via [refreshAttachedClocks]).
     */
    private val treeListener = object : ViewTreeObserver.OnGlobalLayoutListener,
        ViewTreeObserver.OnScrollChangedListener {
        override fun onGlobalLayout() = updateClock()
        override fun onScrollChanged() = updateClock()
    }

    /** Switch to the animation under assets/clawd/<stem>. Cached stems swap instantly. */
    fun setAnimation(newStem: String) {
        if (newStem == stem && entry != null) return
        stem = newStem
        entry = null
        elapsedMs = 0L
        lastFrameIndex = -1
        updateClock() // drop the clock while the atlas decodes (or joins below)
        val loaded = ClawdFrameCache.get(context, newStem) { e ->
            if (newStem == stem) onEntryReady(e)
        }
        if (loaded != null) onEntryReady(loaded)
        postInvalidateOnAnimation()
    }

    /** Atlas entry ready (or failed): bind it and re-evaluate clock participation. */
    internal fun onEntryReady(e: ClawdFrameCache.Entry?) {
        entry = e
        elapsedMs = 0L
        lastFrameIndex = -1
        e?.bitmap?.prepareToDraw() // perf U7: upload off the draw frame
        updateClock()
        postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ lifecycle

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached.add(this)
        val obs = viewTreeObserver
        treeObserver = obs
        obs.addOnGlobalLayoutListener(treeListener)
        obs.addOnScrollChangedListener(treeListener)
        updateClock()
    }

    override fun onDetachedFromWindow() {
        stopClock()
        attached.remove(this)
        val obs = treeObserver
        treeObserver = null
        obs?.removeOnGlobalLayoutListener(treeListener)
        obs?.removeOnScrollChangedListener(treeListener)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowHidden = visibility != VISIBLE
        updateClock()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateClock()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateClock()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateClock()
    }

    /**
     * Clock participant while visible, drawable and advancing: shown, with an
     * atlas entry and a non-zero size, on a non-terminal frame, and not fully
     * occluded. Waiting-for-decode, hidden, covered and finished creatures
     * cost zero clock callbacks.
     */
    private fun wantsClock(): Boolean {
        if (!isAttachedToWindow || windowHidden || !isShown) return false
        val e = entry ?: return false
        if (width <= 0 || height <= 0) return false
        val m = e.manifest
        if (!m.loop && lastFrameIndex >= m.frameCount - 1) return false
        return !isFullyCovered()
    }

    private fun updateClock() {
        if (wantsClock()) startClock() else stopClock()
    }

    private fun startClock() {
        if (running) return
        running = true
        ClawdTicker.attach(this)
    }

    private fun stopClock() {
        if (!running) return
        running = false
        ClawdTicker.detach(this)
    }

    /** Ticker-driven: advance the animation clock; redraw on frame change only. */
    internal fun advanceClock(deltaMs: Long) {
        elapsedMs += deltaMs
        val e = entry ?: return
        val m = e.manifest
        val index = frameAt(elapsedMs + phaseMs, m.fps, m.frameCount, m.loop)
        if (index != lastFrameIndex) {
            lastFrameIndex = index
            postInvalidateOnAnimation()
        }
        if (!m.loop && index == m.frameCount - 1) updateClock() // terminal frame leaves the clock
    }

    /**
     * True when some later-drawn view in the tree fully hides this one.
     * A candidate covers only when it paints an opaque background over the
     * whole creature AND is fully opaque (alpha 1 on it and its subtree):
     * a translucent banner fade leaves the creature partially visible and it
     * must keep animating. Later children draw on top (no custom child order
     * or elevation in this app), so the walk checks later siblings at each
     * ancestor level. Children are clipped to their parent by default, so a
     * subtree that does not contain the creature cannot cover it.
     */
    private fun isFullyCovered(): Boolean {
        if (width <= 0 || height <= 0) return false
        getLocationInWindow(locBuf)
        val l = locBuf[0]
        val t = locBuf[1]
        val r = l + width
        val b = t + height
        var child: View = this
        var parent = parent
        while (parent is ViewGroup) {
            for (i in parent.childCount - 1 downTo parent.indexOfChild(child) + 1) {
                if (subtreeCovers(parent.getChildAt(i), l, t, r, b, locBuf)) return true
            }
            child = parent
            parent = parent.parent
        }
        return false
    }

    private fun subtreeCovers(v: View, l: Int, t: Int, r: Int, b: Int, loc: IntArray): Boolean {
        if (v.visibility != VISIBLE || v.alpha != 1f) return false
        v.getLocationInWindow(loc)
        val contains = loc[0] <= l && loc[1] <= t &&
            loc[0] + v.width >= r && loc[1] + v.height >= b
        if (v.background != null && contains) return true
        if (v is ViewGroup) {
            if (!contains) return false
            for (i in 0 until v.childCount) {
                if (subtreeCovers(v.getChildAt(i), l, t, r, b, loc)) return true
            }
        }
        return false
    }

    // ---------------------------------------------------------------- draw

    override fun onDraw(canvas: Canvas) {
        val e = entry ?: return
        val m = e.manifest
        if (width <= 0 || height <= 0) return

        val index = frameAt(elapsedMs + phaseMs, m.fps, m.frameCount, m.loop)

        // G20/G11: the placement rule owns the scale and the anchor — one
        // G20 scale for every tile animation, whole-pixel dest rects, torso
        // centre on the rule's target. Effects overflow and clip at the tile.
        // Placer memoizes the geometry: no rect allocation per draw.
        val placed = placer.place(
            m, width, height, resources.displayMetrics.density, placement, index,
        )
        srcRect.set(placed.src.left, placed.src.top, placed.src.right, placed.src.bottom)
        dstRect.set(placed.dst.left, placed.dst.top, placed.dst.right, placed.dst.bottom)

        val clipRight = clipRightPx
        if (clipRight != null) {
            canvas.save()
            canvas.clipRect(0, 0, clipRight, height)
        }
        canvas.drawBitmap(e.bitmap, srcRect, dstRect, paint)
        if (clipRight != null) canvas.restore()
    }

    companion object {
        /** Every attached creature; the ticker itself only holds participants. */
        private val attached = ArrayList<ClawdView>(16)

        /**
         * Re-check clock participation of every attached creature (e.g. when
         * a banner overlay turns opaque or fades out and coverage flips).
         */
        internal fun refreshAttachedClocks() {
            for (i in attached.indices) attached[i].updateClock()
        }
    }
}

/**
 * Process-wide clawd frame clock: a single Choreographer callback advancing
 * every participating [ClawdView] on each vsync (main thread only). Self-stops
 * when no participant remains. Perf (U7): vsync-driven so frame changes
 * quantise onto real frame boundaries — a Handler tick beats against the
 * 16.7 ms vsync and occasionally lands two redraws back-to-back, which queue
 * on the GPU and cost double (the measured 13-15 ms jank cluster).
 */
internal object ClawdTicker {

    private val choreographer = Choreographer.getInstance()
    private val views = ArrayList<ClawdView>(16)
    private val scratch = ArrayList<ClawdView>(16)
    private var lastNanos = 0L
    private var running = false
    private var clockCount = 0L

    /** Test hook: advanceClock deliveries made to participants (no logging). */
    internal fun clockCallbacks(): Long = clockCount

    /** Test hook: participants currently on the clock. */
    internal fun registeredParticipants(): Int = views.size

    /** Test hook: whether a Choreographer frame callback is pending. */
    internal fun isRunning(): Boolean = running

    /** Test hook: one clock pass with a synthetic delta (no Choreographer). */
    internal fun advanceForTest(deltaMs: Long) = advanceAll(deltaMs)

    private fun advanceAll(deltaMs: Long) {
        // Snapshot: a participant may leave mid-pass (terminal frame).
        scratch.clear()
        scratch.addAll(views)
        for (i in scratch.indices) {
            clockCount++
            scratch[i].advanceClock(deltaMs)
        }
        scratch.clear()
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (views.isEmpty()) {
                running = false
                return
            }
            val deltaMs = if (lastNanos == 0L) 0L else (frameTimeNanos - lastNanos) / 1_000_000L
            lastNanos = frameTimeNanos
            advanceAll(deltaMs)
            if (views.isEmpty()) {
                running = false
                return
            }
            choreographer.postFrameCallback(this)
        }
    }

    fun attach(v: ClawdView) {
        if (views.contains(v)) return
        if (views.isEmpty()) {
            lastNanos = 0L
            running = true
            choreographer.postFrameCallback(frameCallback)
        }
        // Perf (U7): two phase groups 25 ms apart. Both groups keep 20 fps per
        // view while the group redraws interleave one vsync apart; measured on
        // the dock this beat both the fine spread (back-to-back redraws queue
        // on the GPU) and full lockstep (single heavy frames), landing the
        // calm windows at 2-3% janky. fps, frame counts, integer drawing,
        // body centring and clipping are all unchanged.
        v.phaseMs = (views.size % 2) * 25L
        views.add(v)
    }

    fun detach(v: ClawdView) {
        views.remove(v)
        if (views.isEmpty() && running) {
            running = false
            choreographer.removeFrameCallback(frameCallback)
        }
    }
}
