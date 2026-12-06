package dev.xperia.aidock.ui

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * First bind must write the tab pill even when the pill is null. The old
 * guard compared against a null cache, so a null first bind was skipped and
 * the inflated (VISIBLE) empty orange pill stayed on Details.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionRailPillBindTest {

    @Test
    fun firstBindWithNullPillHidesThePill() {
        val rail = SessionRailView(RuntimeEnvironment.getApplication())
        // Null session: Details has no pill, Agents/Tasks show count 0 (no pill).
        rail.bindSession(null, null, 0L, false)

        val details = tabCellOf(rail, "Details")
        val emptyPills = emptyTextViews(details)
        assertTrue("expected a pill slot under Details", emptyPills.isNotEmpty())
        for (pill in emptyPills) {
            assertNotEquals(
                "empty pill still VISIBLE on first bind",
                View.VISIBLE,
                pill.visibility,
            )
        }
    }

    private fun tabCellOf(root: View, label: String): View {
        val tv = findTextView(root, label)
            ?: throw AssertionError("no TextView \"$label\" under rail")
        return tv.parent.parent as View
    }

    private fun emptyTextViews(root: View): List<TextView> {
        val out = ArrayList<TextView>()
        collectEmpty(root, out)
        return out
    }

    private fun collectEmpty(v: View, out: MutableList<TextView>) {
        if (v is TextView && v.text.isEmpty()) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectEmpty(v.getChildAt(i), out)
        }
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
