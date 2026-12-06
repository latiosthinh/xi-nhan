package dev.xperia.aidock.ui

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * G27 tab strip layout: Details | Agents | Tasks sit side by side, left
 * aligned, each cell content-sized (the old WRAP_CONTENT FrameLayout cell
 * stretched Details to the whole strip width and pushed the rest out).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionRailTabStripTest {

    @Test
    fun tabsSitSideBySideInsideTheStrip() {
        val rail = SessionRailView(RuntimeEnvironment.getApplication())
        // Null session: safe path, sets the "Details"/"Agents"/"Tasks" labels.
        rail.bindSession(null, null, 0L, false)
        // onMeasure forces width to exactly dp(214).
        rail.measure(
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST),
        )
        rail.layout(0, 0, rail.measuredWidth, rail.measuredHeight)

        val details = tabCellOf(rail, "Details")
        val agents = tabCellOf(rail, "Agents")
        val tasks = tabCellOf(rail, "Tasks")

        // 1. side by side, left to right.
        assertTrue(
            "Agents cell ${agents.left}..${agents.right} not right of Details ${details.left}..${details.right}",
            agents.left > details.right,
        )
        assertTrue(
            "Tasks cell ${tasks.left}..${tasks.right} not right of Agents ${agents.left}..${agents.right}",
            tasks.left > agents.right,
        )

        // 2. every cell inside the strip row.
        for (c in listOf(details, agents, tasks)) {
            assertTrue(
                "cell ${c.left}..${c.right} outside rail width ${rail.measuredWidth}",
                c.left >= 0 && c.right <= rail.measuredWidth,
            )
        }

        // 3. regression guard: Details is content-sized, not strip-sized.
        val strip = details.parent as View
        assertTrue(
            "Details cell width ${details.width} fills strip width ${strip.width}",
            details.width < strip.width,
        )
    }

    /** Tab label -> its inner row -> its cell. */
    private fun tabCellOf(root: View, label: String): View {
        val tv = findTextView(root, label)
            ?: throw AssertionError("no TextView \"$label\" under rail")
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
