package dev.xperia.aidock

import dev.xperia.aidock.ui.BoundedRetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F11 bounded retry semantics behind [dev.xperia.aidock.ui.HomeActivity]'s
 * prewarm/limits waits: the delayed re-posts stop after the bound (no busy
 * spin, no leak) and a later trigger re-arms the "prepared or in flight" flag.
 */
class HomeRetryBoundTest {

    @Test
    fun dataWaitStopsAfterTheBound() {
        val prep = BoundedRetry(maxWaits = 200)
        assertTrue("first snapshot posts prepareLimits", prep.post())
        var posts = 1
        while (prep.retry()) posts++ // each not-ready wait may re-post once
        assertEquals("initial post + 200 bounded re-posts", 201, posts)
        assertFalse("give-up clears prepared-or-in-flight", prep.posted)
        assertFalse("nothing more is ever posted", prep.retry())
    }

    @Test
    fun freshSnapshotRearmsAfterGiveUp() {
        val prep = BoundedRetry(maxWaits = 2)
        assertTrue(prep.post())
        assertTrue(prep.retry())
        assertTrue(prep.retry())
        assertFalse("bound hit — the runnable stops", prep.retry())
        // Give-up cleared the flag: the NEXT snapshot arms a fresh cycle.
        assertTrue("fresh snapshot re-arms the preparation", prep.post())
        assertTrue("fresh budget after re-arm", prep.posted)
        assertTrue(prep.retry())
    }

    @Test
    fun prewarmStopsWhenWindowStaysHidden() {
        val atlas = BoundedRetry(maxWaits = 200)
        assertTrue("first home frame posts prewarm", atlas.post())
        while (atlas.retry()) Unit // window never becomes visible
        assertFalse("give-up stops the retries", atlas.posted)
        assertFalse(atlas.retry())
        // A later resume/bind may re-post the prewarm.
        assertTrue("later bind re-arms prewarm", atlas.post())
    }

    @Test
    fun inFlightCycleIsArmedOnce() {
        val prep = BoundedRetry(maxWaits = 200)
        assertTrue(prep.post())
        assertFalse("snapshot burst is absorbed while in flight", prep.post())
        // Normal case: data arrives on the first wait — prepared, never again.
        assertTrue(prep.posted)
        assertFalse("prepared — never re-posted", prep.post())
    }
}
