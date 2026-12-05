package dev.xperia.aidock

import dev.xperia.aidock.data.ClawdManifest
import dev.xperia.aidock.data.ClawdManifestException
import dev.xperia.aidock.data.frameAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.json.JSONObject

class ClawdManifestTest {

    // Key set copied from app/src/main/assets/clawd/clawd-working-typing/manifest.json
    private val typingJson = """
        {
          "frameWidth": 64,
          "frameHeight": 64,
          "fps": 20,
          "frameCount": 240,
          "columns": 64,
          "loop": true,
          "scale": 2,
          "atlas": {
            "width": 4096,
            "height": 256
          },
          "body": { "x": 12, "y": 30, "w": 32, "h": 20 }
        }
    """.trimIndent()

    @Test
    fun parsesTypingManifest() {
        val m = ClawdManifest.parse(typingJson)
        assertEquals(64, m.frameWidth)
        assertEquals(64, m.frameHeight)
        assertEquals(20, m.fps)
        assertEquals(240, m.frameCount)
        assertEquals(64, m.columns)
        assertEquals(true, m.loop)
        assertEquals("frames.png", m.atlas)
    }

    @Test
    fun parsesScaleAndBodyBounds() {
        val m = ClawdManifest.parse(typingJson)
        assertEquals(2, m.scale) // G3: integer pixels per SVG unit
        assertEquals(12, m.body.x)
        assertEquals(30, m.body.y)
        assertEquals(32, m.body.w)
        assertEquals(20, m.body.h)
    }

    @Test
    fun parsesWideCellManifest() {
        // clawd-disconnected: wider cells than tall
        val m = ClawdManifest.parse(
            """{"frameWidth":80,"frameHeight":64,"fps":20,"frameCount":120,"columns":51,"loop":true,"scale":2,"body":{"x":20,"y":10,"w":30,"h":20},"atlas":{"width":4080,"height":192}}""",
        )
        assertEquals(80, m.frameWidth)
        assertEquals(64, m.frameHeight)
        assertEquals(51, m.columns)
        assertEquals("frames.png", m.atlas)
    }

    @Test
    fun atlasFilenameStringIsUsed() {
        val m = ClawdManifest.parse(
            """{"frameWidth":8,"frameHeight":8,"fps":5,"frameCount":2,"columns":2,"loop":false,"scale":1,"body":{"x":0,"y":0,"w":8,"h":8},"atlas":"sheet.png"}""",
        )
        assertEquals("sheet.png", m.atlas)
        assertEquals(1, m.scale)
        assertFalse(m.loop)
    }

    @Test
    fun malformedJsonThrows() {
        for (json in listOf("{", "[1,2,3]", "not json", "")) {
            try {
                ClawdManifest.parse(json)
                fail("expected ClawdManifestException for: $json")
            } catch (expected: ClawdManifestException) {
                // ok
            }
        }
    }

    @Test
    fun missingKeyThrows() {
        for (key in listOf(
            "frameWidth", "frameHeight", "fps", "frameCount", "columns", "loop",
            "atlas", "scale", "body",
        )) {
            val json = JSONObject(typingJson).apply { remove(key) }.toString()
            try {
                ClawdManifest.parse(json)
                fail("expected ClawdManifestException with '$key' missing")
            } catch (expected: ClawdManifestException) {
                // ok
            }
        }
    }

    @Test
    fun nonPositiveValuesThrow() {
        for (bad in listOf(
            """{"frameWidth":0,"frameHeight":64,"fps":20,"frameCount":1,"columns":1,"loop":true,"scale":2,"body":{"x":0,"y":0,"w":1,"h":1},"atlas":"a.png"}""",
            """{"frameWidth":64,"frameHeight":-1,"fps":20,"frameCount":1,"columns":1,"loop":true,"scale":2,"body":{"x":0,"y":0,"w":1,"h":1},"atlas":"a.png"}""",
            """{"frameWidth":64,"frameHeight":64,"fps":0,"frameCount":1,"columns":1,"loop":true,"scale":2,"body":{"x":0,"y":0,"w":1,"h":1},"atlas":"a.png"}""",
            """{"frameWidth":64,"frameHeight":64,"fps":20,"frameCount":0,"columns":1,"loop":true,"scale":2,"body":{"x":0,"y":0,"w":1,"h":1},"atlas":"a.png"}""",
            """{"frameWidth":64,"frameHeight":64,"fps":20,"frameCount":1,"columns":0,"loop":true,"scale":2,"body":{"x":0,"y":0,"w":1,"h":1},"atlas":"a.png"}""",
        )) {
            try {
                ClawdManifest.parse(bad)
                fail("expected ClawdManifestException for: $bad")
            } catch (expected: ClawdManifestException) {
                // ok
            }
        }
    }

    // ------------------------------------------------ G3 scale / G6 body

    @Test
    fun fractionalOrZeroScaleThrows() {
        // G3: the scale must be a whole number of pixels per SVG unit.
        for (badScale in listOf("0", "-1", "1.5", "0.5", "\"2\"", "null")) {
            val json = typingJson.replace("\"scale\": 2", "\"scale\": $badScale")
            try {
                ClawdManifest.parse(json)
                fail("expected ClawdManifestException for scale: $badScale")
            } catch (expected: ClawdManifestException) {
                // ok
            }
        }
    }

    @Test
    fun scaleOneIsValid() {
        val json = typingJson.replace("\"scale\": 2", "\"scale\": 1")
        assertEquals(1, ClawdManifest.parse(json).scale)
    }

    @Test
    fun emptyOrOutOfBoundsBodyThrows() {
        for (badBody in listOf(
            """{"x":0,"y":0,"w":0,"h":1}""", // empty
            """{"x":0,"y":0,"w":1,"h":0}""",
            """{"x":0,"y":0,"w":-2,"h":1}""",
            """{"x":-1,"y":0,"w":1,"h":1}""", // outside the frame
            """{"x":0,"y":0,"w":65,"h":1}""", // frameWidth is 64
            """{"x":0,"y":0,"w":1,"h":65}""", // frameHeight is 64
            """{"x":60,"y":0,"w":10,"h":1}""", // x+w past the frame
        )) {
            val json = typingJson.replace(
                """{ "x": 12, "y": 30, "w": 32, "h": 20 }""",
                badBody,
            )
            try {
                ClawdManifest.parse(json)
                fail("expected ClawdManifestException for body: $badBody")
            } catch (expected: ClawdManifestException) {
                // ok
            }
        }
    }

    @Test
    fun bodyFieldsMustBeWholeNumbers() {
        val json = typingJson.replace(
            """{ "x": 12, "y": 30, "w": 32, "h": 20 }""",
            """{"x":0.5,"y":0,"w":1,"h":1}""",
        )
        try {
            ClawdManifest.parse(json)
            fail("expected ClawdManifestException for fractional body.x")
        } catch (expected: ClawdManifestException) {
            // ok
        }
    }

    // ------------------------------------------------- G11/G20 crop + anchor

    /** Shipped key set (clawd-idle-living values): crop present, anchor present. */
    private val cropAnchorJson = """
        {
          "frameWidth": 38,
          "frameHeight": 26,
          "fps": 20,
          "frameCount": 4,
          "columns": 2,
          "loop": true,
          "scale": 2,
          "atlas": { "width": 76, "height": 52 },
          "crop": { "x": -2, "y": 3, "w": 19, "h": 13 },
          "body": { "x": 4, "y": 6, "w": 30, "h": 18 },
          "anchor": { "x": 19, "y": 13 },
          "viewBox": { "x": -15, "y": -25, "w": 45, "h": 45 }
        }
    """.trimIndent()

    @Test
    fun parsesCropAndAnchor() {
        val m = ClawdManifest.parse(cropAnchorJson)
        assertEquals(ClawdManifest.Crop(-2f, 3f, 19f, 13f), m.crop)
        assertEquals(19f, m.anchor.x, 0f)
        assertEquals(13f, m.anchor.y, 0f)
    }

    @Test
    fun storedAnchorWinsOverDerivation() {
        // floats allowed (G11/G20 example: 92.5)
        val json = cropAnchorJson.replace(
            """{ "x": 19, "y": 13 }""",
            """{ "x": 92.5, "y": 7 }""",
        )
        val m = ClawdManifest.parse(json)
        assertEquals(92.5f, m.anchor.x, 0f)
        assertEquals(7f, m.anchor.y, 0f)
    }

    @Test
    fun anchorDerivedFromCropEqualsStored() {
        val derived = ClawdManifest.parse(cropAnchorJson.replace("""  "anchor": { "x": 19, "y": 13 },""", ""))
        val stored = ClawdManifest.parse(cropAnchorJson)
        assertEquals(stored.anchor, derived.anchor)
        // the rule itself: anchor = ((7.5 - crop.x) * scale, (9.5 - crop.y) * scale)
        assertEquals((7.5f - (-2f)) * 2, derived.anchor.x, 0.001f)
        assertEquals((9.5f - 3f) * 2, derived.anchor.y, 0.001f)
    }

    @Test
    fun fixturesWithoutCropOrAnchorStayCompatible() {
        // typingJson has neither crop nor anchor: parses, and the anchor
        // falls back to the body centre (G6 semantics).
        val m = ClawdManifest.parse(typingJson)
        assertNull(m.crop)
        assertEquals(28f, m.anchor.x, 0.001f) // 12 + 32/2
        assertEquals(40f, m.anchor.y, 0.001f) // 30 + 20/2
        // old positional construction still compiles (anchor defaults)
        val direct = ClawdManifest(64, 64, 20, 240, 64, true, "frames.png", 2, ClawdManifest.Body(12, 30, 32, 20))
        assertEquals(direct.anchor, m.anchor)
    }

    @Test
    fun malformedCropOrAnchorThrows() {
        for (bad in listOf(
            cropAnchorJson.replace("""{ "x": -2, "y": 3, "w": 19, "h": 13 }""", """{"x":"-2","y":3,"w":19,"h":13}"""),
            cropAnchorJson.replace("""{ "x": -2, "y": 3, "w": 19, "h": 13 }""", """{"x":-2,"y":3,"w":19}"""),
            cropAnchorJson.replace("""{ "x": 19, "y": 13 }""", """{"x":19}"""),
            cropAnchorJson.replace("""{ "x": 19, "y": 13 }""", """{"x":19,"y":"13"}"""),
            cropAnchorJson.replace("""{ "x": 19, "y": 13 }""", """{"x":19,"y":NaN}"""),
            cropAnchorJson.replace("""{ "x": 19, "y": 13 }""", "5"),
            cropAnchorJson.replace("""{ "x": -2, "y": 3, "w": 19, "h": 13 }""", "5"),
        )) {
            try {
                ClawdManifest.parse(bad)
                fail("expected ClawdManifestException for: $bad")
            } catch (expected: ClawdManifestException) {
                // ok
            }
        }
    }

    // ------------------------------------------------------------- frameAt

    @Test
    fun frameAtStartAndExactFrameBoundaries() {
        assertEquals(0, frameAt(0, 20, 240, true))
        assertEquals(0, frameAt(49, 20, 240, true)) // just before 2nd frame at 50 ms
        assertEquals(1, frameAt(50, 20, 240, true))
        assertEquals(2, frameAt(100, 20, 240, true))
    }

    @Test
    fun frameAtWrapsAtFrameCount() {
        assertEquals(239, frameAt(239 * 50L, 20, 240, true))
        assertEquals(0, frameAt(240 * 50L, 20, 240, true)) // exact wrap
        assertEquals(1, frameAt(241 * 50L, 20, 240, true))
        assertEquals(0, frameAt(480 * 50L, 20, 240, true)) // second wrap
    }

    @Test
    fun frameAtClampsWhenNotLooping() {
        assertEquals(239, frameAt(239 * 50L, 20, 240, false))
        assertEquals(239, frameAt(240 * 50L, 20, 240, false))
        assertEquals(239, frameAt(1_000_000, 20, 240, false))
    }

    @Test
    fun frameAtDegenerateInputs() {
        assertEquals(0, frameAt(-5, 20, 240, true)) // negative elapsed
        assertEquals(0, frameAt(1000, 0, 240, true)) // fps <= 0
        assertEquals(0, frameAt(1000, 20, 0, true)) // frameCount <= 0
        assertEquals(0, frameAt(0, 20, 1, true)) // single frame always 0
        assertEquals(0, frameAt(999, 20, 1, false))
    }
}
