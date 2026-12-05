package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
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
 * Frame clock: ONE process-wide [ClawdTicker] advances every attached+visible
 * view and requests draws via postInvalidateOnAnimation(), so all clawd draws
 * batch into a single vsync traversal instead of N independent Handler timers
 * at N separate phases. A view only invalidates when its frame index actually
 * changes, so the shipped fps/frame counts are unchanged. All draw objects
 * are preallocated.
 */
class ClawdView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val paint = Paint().apply { isFilterBitmap = false }
    private val srcRect = Rect()
    private val dstRect = Rect()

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
    private var lastFrameIndex = -1

    /**
     * Animation-phase offset within the 20 fps frame period: spreads per-view
     * frame changes across ticks so one vsync never redraws every clawd at
     * once (fps and frame counts unchanged). Assigned at first attach.
     */
    internal var phaseMs = 0L

    /** Switch to the animation under assets/clawd/<stem>. Cached stems swap instantly. */
    fun setAnimation(newStem: String) {
        if (newStem == stem && entry != null) return
        stem = newStem
        entry = null
        elapsedMs = 0L
        lastFrameIndex = -1
        val loaded = ClawdFrameCache.get(context, newStem) { e ->
            if (newStem == stem) {
                entry = e
                elapsedMs = 0L
                lastFrameIndex = -1
                e?.bitmap?.prepareToDraw() // perf U7: upload off the draw frame
                postInvalidateOnAnimation()
            }
        }
        if (loaded != null) {
            entry = loaded
            loaded.bitmap.prepareToDraw() // perf U7: upload off the draw frame
        }
        postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ lifecycle

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateClock()
    }

    override fun onDetachedFromWindow() {
        stopClock()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateClock()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateClock()
    }

    private fun updateClock() {
        if (isAttachedToWindow && windowVisibility == VISIBLE && isShown) startClock() else stopClock()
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
        val placed = ClawdPlacement.place(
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
}

/**
 * Process-wide clawd frame clock: a single Choreographer callback advancing
 * every running [ClawdView] on each vsync (main thread only). Self-stops when
 * no view runs. Perf (U7): vsync-driven so frame changes quantise onto real
 * frame boundaries — a Handler tick beats against the 16.7 ms vsync and
 * occasionally lands two redraws back-to-back, which queue on the GPU and
 * cost double (the measured 13-15 ms jank cluster).
 */
private object ClawdTicker {

    private val choreographer = Choreographer.getInstance()
    private val views = ArrayList<ClawdView>(16)
    private var lastNanos = 0L
    private var running = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (views.isEmpty()) {
                running = false
                return
            }
            val deltaMs = if (lastNanos == 0L) 0L else (frameTimeNanos - lastNanos) / 1_000_000L
            lastNanos = frameTimeNanos
            for (i in views.indices) views[i].advanceClock(deltaMs)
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
