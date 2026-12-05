package dev.xperia.aidock.ui

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import java.time.Instant
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * V12: project panel Details "Sessions" cell. With the 24 dp tab strip the
 * ~90 dp stat cell has no room for stacked chip lines ("1 background" then
 * "12 idle" clipped at the bottom). The chips stay on ONE line (each keeps
 * its dot, labels ellipsize on overflow) so every chip renders inside the
 * cell bounds at the 640x360 home-canvas height.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionRailChipsLayoutTest {

    private val nowMs = Instant.parse("2026-12-03T10:00:00Z").toEpochMilli()

    /**
     * Robolectric's init prepends android-all's Conscrypt/BC providers to the
     * JVM-global [java.security.Security] list, which breaks the JDK TLS
     * stack for every later test in the same worker. Restore the JDK ones.
     */
    @After
    fun restoreJdkTlsProviders() {
        java.security.Security.removeProvider("Conscrypt")
        java.security.Security.removeProvider("BC")
    }

    private fun sess(id: String, state: SessionState) = Session(
        opaqueId = id,
        project = "BedTimeStories",
        state = state,
        lastActivity = "",
        model = "claude-opus-5-5",
        tokens = 1_000L,
        lastActivityAt = "2026-12-03T09:59:50Z",
    )

    @Test
    fun sessionsChipsWithFourStatesStayOnOneLineInsideTheCell() {
        val app = RuntimeEnvironment.getApplication()
        val rail = SessionRailView(app)
        // 4 states at once: needs-you, working, background, idle — all counts > 0.
        val sessions = buildList {
            add(sess("wait", SessionState.WAITING))
            repeat(3) { add(sess("w$it", SessionState.WORKING)) }
            add(sess("bg", SessionState.BACKGROUND))
            repeat(12) { add(sess("i$it", SessionState.IDLE)) }
        }
        rail.bindProject(
            projectPanel("BedTimeStories", sessions, nowMs, ZoneOffset.UTC),
            "DESK-PC",
            offline = false,
        )

        // 640x360 v2 home canvas (HomeActivity): strip 20 + main gap 8 +
        // limits bar 34 + its gap 8 + root padding 16 leave the rail 274 dp
        // tall — the height where stacked chips clipped.
        rail.measure(
            View.MeasureSpec.makeMeasureSpec(Theme.dp(214, rail), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(Theme.dp(274, rail), View.MeasureSpec.EXACTLY),
        )
        rail.layout(0, 0, rail.measuredWidth, rail.measuredHeight)

        // All four chips render as glyph + COUNT (U2); the TalkBack label
        // keeps the full phrase ("1 needs you").
        val chips = listOf(
            "1 needs you" to "1",
            "3 working" to "3",
            "1 background" to "1",
            "12 idle" to "12",
        ).map { (label, count) ->
            val icon = findDesc(rail, label) ?: throw AssertionError("chip \"$label\" not rendered")
            val chipCell = icon.parent as ViewGroup
            val countView = (0 until chipCell.childCount).map { chipCell.getChildAt(it) }
                .filterIsInstance<TextView>().firstOrNull()
            assertEquals(count, countView?.text?.toString())
            icon
        }
        // chip icon -> chip cell -> flow -> inner -> the stat cell.
        val cell = chips[0].parent.parent.parent.parent as ViewGroup
        assertEquals("Sessions", findTextView(cell, "Sessions")?.text?.toString())

        // 1. every chip inside the stat cell bounds vertically (and wide) —
        // nothing clipped at the row bottom like the stacked layout.
        val rects = chips.map { icon ->
            val r = Rect()
            cell.offsetDescendantRectToMyCoords(icon.parent as View, r)
            r
        }
        for ((icon, r) in chips.zip(rects)) {
            assertTrue(
                "chip \"${icon.contentDescription}\" at $r outside cell bounds ${cell.width}x${cell.height}",
                r.top >= 0 && r.bottom <= cell.height && r.left >= 0 && r.right <= cell.width,
            )
        }

        // 2. one line: all chips share the same top (stacked lines — the old
        // clip — put the second/third chip below the first).
        assertEquals(1, rects.map { it.top }.distinct().size)
    }

    private fun findTextView(root: View, text: String): TextView? {
        if (root is TextView && root.text.toString() == text) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findTextView(root.getChildAt(i), text)?.let { return it }
            }
        }
        return null
    }

    private fun findDesc(root: View, desc: String): View? {
        if (root.contentDescription?.toString() == desc) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findDesc(root.getChildAt(i), desc)?.let { return it }
            }
        }
        return null
    }
}
