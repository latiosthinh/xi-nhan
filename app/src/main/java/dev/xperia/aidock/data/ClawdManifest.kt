package dev.xperia.aidock.data

import org.json.JSONException
import org.json.JSONObject

/** Thrown when a clawd `manifest.json` is malformed or missing required keys. */
class ClawdManifestException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Clawd atlas manifest (`assets/clawd/<stem>/manifest.json`), schema:
 * `frameWidth, frameHeight, fps, frameCount, columns, loop, scale, atlas,
 * crop, body, anchor`. `scale` is the INTEGER number of rendered pixels per
 * SVG unit (G3; fractional scales are rejected). `atlas` is either a filename
 * or the shipped `{width, height}` object (the atlas PNG is `frames.png` next
 * to the manifest). `body` is the crab torso bounds in FRAME PIXELS
 * (crop-relative, G6). `anchor` is the CANONICAL torso CENTRE in FRAME PIXELS
 * (G11/G20; floats allowed, e.g. 92.5) — every frame is drawn so this point
 * lands at the placement rule's target and the effects overflow and clip at
 * the tile edge. When `anchor` is missing it is derived from `crop`:
 * anchor = ((7.5 - crop.x) * scale, (9.5 - crop.y) * scale), the canonical
 * torso rect x 2..13, y 6..13 being the same in every SVG. Frame cells are
 * row-major in the PNG: cell `i` lives at column `i % columns`, row
 * `i / columns`.
 */
data class ClawdManifest(
    val frameWidth: Int,
    val frameHeight: Int,
    val fps: Int,
    val frameCount: Int,
    val columns: Int,
    val loop: Boolean,
    val atlas: String,
    val scale: Int,
    val body: Body,
    val crop: Crop? = null,
    val anchor: Anchor = defaultAnchor(crop, scale, body),
) {

    /** Crab torso bounds in frame pixels (see [ClawdManifest]). */
    data class Body(val x: Int, val y: Int, val w: Int, val h: Int)

    /** Atlas cell crop in SVG units (G3: snapped to the whole-unit grid). */
    data class Crop(val x: Float, val y: Float, val w: Float, val h: Float)

    /** Canonical torso centre in frame pixels (crop-relative; floats allowed). */
    data class Anchor(val x: Float, val y: Float)

    companion object {
        private const val DEFAULT_ATLAS_FILE = "frames.png"

        /** Canonical crab torso rect in SVG units: x 2..13, y 6..13, same in every SVG. */
        const val TORSO_CENTRE_X = 7.5f
        const val TORSO_CENTRE_Y = 9.5f

        /** Parse a manifest JSON string; throws [ClawdManifestException] on any malformation. */
        fun parse(json: String): ClawdManifest {
            try {
                val root = JSONObject(json)
                val frameWidth = root.getInt("frameWidth")
                val frameHeight = root.getInt("frameHeight")
                val scale = parseScale(root)
                val body = parseBody(root, frameWidth, frameHeight)
                val crop = parseCrop(root)
                val manifest = ClawdManifest(
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    fps = root.getInt("fps"),
                    frameCount = root.getInt("frameCount"),
                    columns = root.getInt("columns"),
                    loop = root.getBoolean("loop"),
                    atlas = parseAtlas(root),
                    scale = scale,
                    body = body,
                    crop = crop,
                    anchor = parseAnchor(root) ?: defaultAnchor(crop, scale, body),
                )
                if (manifest.frameWidth <= 0 || manifest.frameHeight <= 0 || manifest.fps <= 0 ||
                    manifest.frameCount <= 0 || manifest.columns <= 0
                ) {
                    throw ClawdManifestException("clawd manifest values must be positive: $manifest")
                }
                return manifest
            } catch (e: ClawdManifestException) {
                throw e
            } catch (e: JSONException) {
                throw ClawdManifestException("malformed clawd manifest: ${e.message}", e)
            }
        }

        /** G3: scale must be a whole number of pixels per SVG unit, at least 1. */
        private fun parseScale(root: JSONObject): Int {
            val raw = root.opt("scale")
                ?: throw ClawdManifestException("clawd manifest missing key: scale")
            val value = integral(raw, "scale")
            if (value < 1) throw ClawdManifestException("clawd manifest scale must be >= 1: $value")
            return value
        }

        /** G6: body rect in frame pixels; non-empty and inside the frame. */
        private fun parseBody(root: JSONObject, frameWidth: Int, frameHeight: Int): Body {
            val o = root.opt("body") as? JSONObject
                ?: throw ClawdManifestException("clawd manifest missing key: body")
            val body = Body(
                x = integral(o.opt("x") ?: throw ClawdManifestException("clawd manifest missing key: body.x"), "body.x"),
                y = integral(o.opt("y") ?: throw ClawdManifestException("clawd manifest missing key: body.y"), "body.y"),
                w = integral(o.opt("w") ?: throw ClawdManifestException("clawd manifest missing key: body.w"), "body.w"),
                h = integral(o.opt("h") ?: throw ClawdManifestException("clawd manifest missing key: body.h"), "body.h"),
            )
            if (body.w <= 0 || body.h <= 0) {
                throw ClawdManifestException("clawd manifest body must be non-empty: $body")
            }
            if (body.x < 0 || body.y < 0 || body.x + body.w > frameWidth || body.y + body.h > frameHeight) {
                throw ClawdManifestException("clawd manifest body outside frame: $body")
            }
            return body
        }

        /** G11/G20: cell crop in SVG units; optional (older fixtures lack it). */
        private fun parseCrop(root: JSONObject): Crop? {
            val raw = root.opt("crop") ?: return null
            val o = raw as? JSONObject
                ?: throw ClawdManifestException("clawd manifest crop must be an object")
            return Crop(
                x = floating(o.opt("x") ?: throw ClawdManifestException("clawd manifest missing key: crop.x"), "crop.x"),
                y = floating(o.opt("y") ?: throw ClawdManifestException("clawd manifest missing key: crop.y"), "crop.y"),
                w = floating(o.opt("w") ?: throw ClawdManifestException("clawd manifest missing key: crop.w"), "crop.w"),
                h = floating(o.opt("h") ?: throw ClawdManifestException("clawd manifest missing key: crop.h"), "crop.h"),
            )
        }

        /** G11/G20: torso centre in frame pixels; optional (derived from crop when missing). */
        private fun parseAnchor(root: JSONObject): Anchor? {
            val raw = root.opt("anchor") ?: return null
            val o = raw as? JSONObject
                ?: throw ClawdManifestException("clawd manifest anchor must be an object")
            return Anchor(
                x = floating(o.opt("x") ?: throw ClawdManifestException("clawd manifest missing key: anchor.x"), "anchor.x"),
                y = floating(o.opt("y") ?: throw ClawdManifestException("clawd manifest missing key: anchor.y"), "anchor.y"),
            )
        }

        /** Numeric field: floats allowed (crop/anchor); rejects non-numbers and NaN/Infinity. */
        private fun floating(raw: Any, key: String): Float {
            val d = (raw as? Number)?.toDouble()
                ?: throw ClawdManifestException("clawd manifest $key must be a number")
            if (!d.isFinite()) throw ClawdManifestException("clawd manifest $key must be finite: $d")
            return d.toFloat()
        }

        /** Whole-number field: rejects non-numbers and fractional values like 1.5. */
        private fun integral(raw: Any, key: String): Int {
            val d = (raw as? Number)?.toDouble()
                ?: throw ClawdManifestException("clawd manifest $key must be a number")
            val i = d.toInt()
            if (i.toDouble() != d) throw ClawdManifestException("clawd manifest $key must be an integer: $d")
            return i
        }

        private fun parseAtlas(root: JSONObject): String {
            val atlas = root.opt("atlas")
                ?: throw ClawdManifestException("clawd manifest missing key: atlas")
            return when (atlas) {
                is JSONObject -> DEFAULT_ATLAS_FILE
                is String ->
                    if (atlas.isEmpty()) throw ClawdManifestException("clawd manifest atlas filename empty")
                    else atlas
                else -> throw ClawdManifestException("clawd manifest atlas must be object or filename")
            }
        }
    }
}

/**
 * G11/G20: derive the torso-centre anchor from the crop:
 * anchor = ((7.5 - crop.x) * scale, (9.5 - crop.y) * scale). Without a crop
 * the body centre (G6 semantics) is the sensible fallback.
 */
private fun defaultAnchor(crop: ClawdManifest.Crop?, scale: Int, body: ClawdManifest.Body): ClawdManifest.Anchor =
    crop?.let {
        ClawdManifest.Anchor(
            (ClawdManifest.TORSO_CENTRE_X - it.x) * scale,
            (ClawdManifest.TORSO_CENTRE_Y - it.y) * scale,
        )
    } ?: ClawdManifest.Anchor(body.x + body.w / 2f, body.y + body.h / 2f)

/**
 * Frame index after [elapsedMs] at [fps]: wraps at [frameCount] when [loop],
 * else clamps on the last frame. Degenerate fps/frameCount yields 0.
 */
fun frameAt(elapsedMs: Long, fps: Int, frameCount: Int, loop: Boolean): Int {
    if (fps <= 0 || frameCount <= 0) return 0
    val elapsed = elapsedMs.coerceAtLeast(0L)
    val n = (elapsed / 1000L) * fps + (elapsed % 1000L) * fps / 1000L
    return if (loop) (n % frameCount).toInt() else n.coerceAtMost(frameCount - 1L).toInt()
}
