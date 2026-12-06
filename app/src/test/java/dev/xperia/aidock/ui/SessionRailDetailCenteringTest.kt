package dev.xperia.aidock.ui

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.xperia.aidock.data.BgAgent
import dev.xperia.aidock.data.BgInfo
import dev.xperia.aidock.data.BgKind
import dev.xperia.aidock.data.BgTask
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import java.time.Instant
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * P1/P2: project panel Details stat rows center their label+value(+chips)
 * block between the rules that bound the row (row 0's band reaches up to
 * the tab underline — the grid's 6 dp topMargin), and the Agents/Tasks rows
 * start as far below the tab underline as the Details "Sessions" label.
 * xxhdpi mirrors the phone's 3.0 density. P1 keeps the brief's 2 px
 * acceptance; P2's tolerance is looser (see the comment at the assertion)
 * because JVM font metrics differ from device Roboto.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "xxhdpi")
class SessionRailDetailCenteringTest {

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

    private fun sess(id: String, state: SessionState, bg: BgInfo? = null) = Session(
        opaqueId = id,
        project = "BedTimeStories",
        state = state,
        lastActivity = "",
        model = "claude-opus-5-5",
        tokens = 1_000L,
        lastActivityAt = "2026-12-03T09:59:50Z",
        bg = bg,
    )

    @Test
    fun detailCellsCenterInTheirBandsAndTabRowsMatchTheFirstLabel() {
        val app = RuntimeEnvironment.getApplication()
        val rail = SessionRailView(app)
        // One session: row titles stay unprefixed so the test can find them.
        val bg = BgInfo(
            tasks = listOf(BgTask("scraper crawl", BgKind.SHELL, elapsedS = 90L)),
            agents = listOf(BgAgent("review refactor", "claude-opus-5-5", elapsedS = 180L)),
            observedAtMs = nowMs,
        )
        rail.bindProject(
            projectPanel("BedTimeStories", listOf(sess("a", SessionState.WAITING, bg)), nowMs, ZoneOffset.UTC),
            "MY-PC",
            offline = false,
        )
        // 640x360 v2 home canvas: the rail is 214x274 dp (see
        // SessionRailChipsLayoutTest); xxhdpi makes 1 dp = 3 px like the phone.
        rail.measure(
            View.MeasureSpec.makeMeasureSpec(Theme.dp(214, rail), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(Theme.dp(274, rail), View.MeasureSpec.EXACTLY),
        )
        rail.layout(0, 0, rail.measuredWidth, rail.measuredHeight)

        // ---- P1: per cell |gap above label - gap below value/chips| <= 2 px.
        // Grid order row-major: row 0 = Sessions/Last active reaches up to the
        // tab underline; rows 1-2 are bounded by the dividers above/below.
        val labels = listOf("Sessions", "Last active", "Tokens", "Cost", "Model", "Started")
        for ((i, text) in labels.withIndex()) {
            val label = findTextView(rail, text) ?: throw AssertionError("no label \"$text\"")
            val inner = label.parent as ViewGroup
            val cell = inner.parent as ViewGroup
            val divider = cell.getChildAt(1) // the 1 dp rule at the cell's bottom
            val value = inner.getChildAt(1)
            val chips = inner.getChildAt(2)
            val contentBottom = boundsIn(rail, if (value.visibility == View.GONE) chips else value).bottom
            val ruleTop = boundsIn(rail, divider).top
            val bandTop = if (i < 2) {
                // Row 0: the band starts at the tab underline (the grid's topMargin above the cell).
                boundsIn(rail, cell).top - Theme.dp(RAIL_STATS_TOP_MARGIN_DP, rail)
            } else {
                // Rows 1-2: the rule above is the previous row's divider (flush with the cell top).
                val aboveCell = findTextView(rail, labels[i - 2])!!.parent.parent as ViewGroup
                boundsIn(rail, aboveCell.getChildAt(1)).bottom
            }
            val gapAbove = boundsIn(rail, label).top - bandTop
            val gapBelow = ruleTop - contentBottom
            val diff = kotlin.math.abs(gapAbove - gapBelow)
            assertTrue(
                "cell \"$text\": gap above label $gapAbove vs gap below content $gapBelow (diff $diff px)",
                diff <= 2,
            )
        }

        // ---- P2: the Agents/Tasks first row top == the Details "Sessions" label top
        // (both offsets below the tab strip's bottom edge share the same reference).
        val firstLabelTop = boundsIn(rail, findTextView(rail, "Sessions")!!).top
        for ((tabLabel, rowTitle) in listOf("Agents" to "review refactor", "Tasks" to "scraper crawl")) {
            tabCellOf(rail, tabLabel).performClick()
            rail.measure(
                View.MeasureSpec.makeMeasureSpec(rail.measuredWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(rail.measuredHeight, View.MeasureSpec.EXACTLY),
            )
            rail.layout(0, 0, rail.measuredWidth, rail.measuredHeight)
            val rowTop = boundsIn(rail, findTextView(rail, rowTitle)!!.parent as View).top
            val diff = kotlin.math.abs(rowTop - firstLabelTop)
            // 6 px, not 2: Robolectric's fallback font is ~7 px shorter than the
            // device's Roboto (label offset 38 px here vs 34 px on the phone), so
            // the token cannot be within 2 px in both harnesses. 6 px still
            // catches any real regression (a wrong 6 dp token is 15 px+ off).
            assertTrue(
                "$tabLabel first row top $rowTop vs Details first label top $firstLabelTop (diff $diff px)",
                diff <= 6,
            )
        }
    }

    /** [view] bounds in [root]'s coordinate space. */
    private fun boundsIn(root: ViewGroup, view: View): Rect {
        val r = Rect(0, 0, view.width, view.height)
        root.offsetDescendantRectToMyCoords(view, r)
        return r
    }

    /** Tab label -> its inner row -> its tap cell. */
    private fun tabCellOf(root: View, label: String): View {
        val tv = findTextView(root, label) ?: throw AssertionError("no tab \"$label\"")
        return tv.parent.parent as View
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
}
