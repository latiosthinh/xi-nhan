package dev.xperia.aidock.ui

import dev.xperia.aidock.data.ClawdManifest
import kotlin.math.roundToInt

/**
 * Where the creature view sits (G20/G11): [TILE] is the 60 dp creature area
 * at a tile's left edge, [BANNER] is the banner/rail creature that keeps its
 * larger size ("other sizes unchanged", G20).
 */
enum class Placement { TILE, BANNER }

/** Integer pixel rect; Android-free so [ClawdPlacement] is JVM-testable. */
data class PxRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * Pure placement math for one clawd atlas frame (G20/G11). Given the
 * manifest, the view size in device px, the density and the [Placement]
 * mode, it returns the atlas source cell and the whole-pixel destination
 * rect that lands the CANONICAL torso centre (manifest `anchor`, art
 * (7.5, 9.5)) at the rule's target:
 *
 * - TILE: torso centre at (viewWidth/2, viewHeight/2 + 13 dp), drawn at
 *   EXACTLY 5 device px per art unit (the one G20 scale for every tile
 *   animation — no per-animation step-down), i.e. 5 / manifest.scale
 *   device px per render px (2.5 for the shipped scale 2). Dest width =
 *   frameWidth * 5 / scale must be integral (whole-unit crops make it so).
 * - BANNER: same rule but +2 dp below the centre, and an INTEGER draw
 *   factor k = max(1, round(52 dp / (11 * manifest.scale))) device px per
 *   render px, i.e. a ~52 dp torso.
 *
 * Dest origins are rounded to whole pixels; `isFilterBitmap` stays false
 * (nearest-neighbour) in the view.
 */
object ClawdPlacement {

    /** Canonical torso width in SVG units (torso rect x 2..13). */
    const val TORSO_WIDTH_UNITS = 11f

    /** G20 tile scale: device pixels per SVG art unit, every animation. */
    const val TILE_PX_PER_UNIT = 5

    /** Torso centre sits this far below the view centre on tiles, dp (G20). */
    const val TILE_ANCHOR_BELOW_DP = 13f

    /** Torso centre sits this far below the view centre in banner mode, dp. */
    const val BANNER_ANCHOR_BELOW_DP = 2f

    /** Banner keeps its larger creature: torso target width, dp. */
    const val BANNER_TORSO_DP = 52f

    /** One placed frame: atlas [src] cell, whole-pixel [dst], and the draw factor. */
    data class Placed(val src: PxRect, val dst: PxRect, val factor: Float)

    private var computed = 0L

    /** Test hook: [Placed] rect sets computed by [place] (no logging). */
    internal fun placementsComputed(): Long = computed

    /**
     * Memoizing [place] for per-draw callers. Geometry is keyed by
     * (manifest, bounds, density, placement) and each frame index of a key is
     * computed once: repeated calls return the SAME [Placed] instance, so a
     * steady draw loop allocates nothing. A changed key (view bounds, density,
     * mode or manifest) recomputes.
     */
    class Placer {
        private var keyM: ClawdManifest? = null
        private var keyW = 0
        private var keyH = 0
        private var keyDensity = 0f
        private var keyMode: Placement? = null
        private var placed: Array<Placed?> = emptyArray()

        fun place(
            m: ClawdManifest,
            viewWidthPx: Int,
            viewHeightPx: Int,
            density: Float,
            mode: Placement,
            frameIndex: Int,
        ): Placed {
            if (m != keyM || viewWidthPx != keyW || viewHeightPx != keyH ||
                density != keyDensity || mode != keyMode
            ) {
                keyM = m
                keyW = viewWidthPx
                keyH = viewHeightPx
                keyDensity = density
                keyMode = mode
                placed = arrayOfNulls(m.frameCount)
            }
            placed.getOrNull(frameIndex)?.let { return it }
            val p = ClawdPlacement.place(m, viewWidthPx, viewHeightPx, density, mode, frameIndex)
            if (frameIndex in placed.indices) placed[frameIndex] = p
            return p
        }
    }

    /** Device pixels per atlas render pixel (see the class doc). */
    fun drawFactor(m: ClawdManifest, density: Float, mode: Placement): Float = when (mode) {
        Placement.TILE -> TILE_PX_PER_UNIT.toFloat() / m.scale
        Placement.BANNER ->
            maxOf(1, (BANNER_TORSO_DP * density / (TORSO_WIDTH_UNITS * m.scale)).roundToInt()).toFloat()
    }

    /**
     * Place [frameIndex] of [m] in a view of [viewWidthPx] x [viewHeightPx]
     * device px at [density]. Throws [IllegalArgumentException] when the TILE
     * destination size would not be whole pixels (G20: assert it integral).
     */
    fun place(
        m: ClawdManifest,
        viewWidthPx: Int,
        viewHeightPx: Int,
        density: Float,
        mode: Placement,
        frameIndex: Int,
    ): Placed {
        require(viewWidthPx > 0 && viewHeightPx > 0) { "view must be non-empty: ${viewWidthPx}x$viewHeightPx" }
        require(frameIndex in 0 until m.frameCount) { "frameIndex $frameIndex outside 0..${m.frameCount - 1}" }
        val factor = drawFactor(m, density, mode)
        val dw: Int
        val dh: Int
        if (mode == Placement.TILE) {
            require(
                m.frameWidth * TILE_PX_PER_UNIT % m.scale == 0 &&
                    m.frameHeight * TILE_PX_PER_UNIT % m.scale == 0,
            ) { "G20 tile dest must be whole pixels: frame ${m.frameWidth}x${m.frameHeight} scale ${m.scale}" }
            dw = m.frameWidth * TILE_PX_PER_UNIT / m.scale
            dh = m.frameHeight * TILE_PX_PER_UNIT / m.scale
        } else {
            dw = (m.frameWidth * factor).roundToInt()
            dh = (m.frameHeight * factor).roundToInt()
        }
        val belowPx = when (mode) {
            Placement.TILE -> TILE_ANCHOR_BELOW_DP
            Placement.BANNER -> BANNER_ANCHOR_BELOW_DP
        } * density
        // G20: torso centre lands at (viewWidth/2, viewHeight/2 + belowPx);
        // dest origin rounded to whole px.
        val left = Math.round(viewWidthPx / 2f - m.anchor.x * factor)
        val top = Math.round(viewHeightPx / 2f + belowPx - m.anchor.y * factor)
        val col = frameIndex % m.columns
        val row = frameIndex / m.columns
        computed++
        return Placed(
            src = PxRect(
                col * m.frameWidth, row * m.frameHeight,
                (col + 1) * m.frameWidth, (row + 1) * m.frameHeight,
            ),
            dst = PxRect(left, top, left + dw, top + dh),
            factor = factor,
        )
    }
}
