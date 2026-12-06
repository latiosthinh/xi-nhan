package dev.xperia.aidock.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shared 12 fps animation clock (pure JVM): one frame callback chain drives
 * every subscriber, subscribers join and leave, the clock holds no callback
 * when nothing subscribes, and every subscriber sees the same step.
 */
class AnimClockTest {

    /** Fake vsync source: the test fires frames by hand. */
    private class FakeFrames : AnimFrames {
        var pendingCb: ((Long) -> Unit)? = null
        var requests = 0
        var cancels = 0

        override fun request(onFrame: (Long) -> Unit) {
            requests++
            pendingCb = onFrame
        }

        override fun cancel() {
            cancels++
            pendingCb = null
        }

        /** Delivers one vsync at [ns]; returns false when no callback was pending. */
        fun vsync(ns: Long): Boolean {
            val cb = pendingCb ?: return false
            pendingCb = null
            cb(ns)
            return true
        }
    }

    private class Rec : AnimSubscriber {
        val steps = ArrayList<Pair<Long, Long>>() // (uptime, delta)
        override fun onAnimStep(uptimeMs: Long, deltaMs: Long) {
            steps.add(uptimeMs to deltaMs)
        }
    }

    private val frameNs = 1_000_000_000L / 60 // 60 Hz vsync
    private var now = 0L

    private fun clock(frames: FakeFrames) = AnimClock(frames, uptimeMs = { now })

    /** Runs [vsyncs] vsyncs at 60 Hz starting after [start]; returns the last time used. */
    private fun run(frames: FakeFrames, vsyncs: Int, start: Long = 0L): Long {
        var t = start
        repeat(vsyncs) {
            t += frameNs
            now = t / 1_000_000L
            frames.vsync(t)
        }
        return t
    }

    @Test
    fun noSubscriberMeansNoFrameCallback() {
        val f = FakeFrames()
        val c = clock(f)
        assertFalse(c.isRunning())
        assertEquals(0, f.requests)
        assertFalse(f.vsync(frameNs))
    }

    @Test
    fun subscribeStartsAndLastUnsubscribeStops() {
        val f = FakeFrames()
        val c = clock(f)
        val a = Rec()
        val b = Rec()
        c.subscribe(a)
        assertTrue(c.isRunning())
        c.subscribe(b)
        assertEquals(2, c.subscriberCount())
        c.subscribe(a) // duplicate ignored
        assertEquals(2, c.subscriberCount())

        c.unsubscribe(a)
        assertTrue("one subscriber left keeps the clock running", c.isRunning())
        c.unsubscribe(b)
        assertFalse("clock stops with the last subscriber", c.isRunning())
        assertEquals(1, f.cancels)
        assertFalse(f.vsync(frameNs * 100))
    }

    @Test
    fun stepsAtTwelveFpsNotPerVsync() {
        val f = FakeFrames()
        val c = clock(f)
        val a = Rec()
        c.subscribe(a)
        run(f, 60) // one second at 60 Hz
        // first vsync is the initial step, then one step every 5 vsyncs
        assertTrue("12 fps: got ${a.steps.size} steps in 1 s", a.steps.size in 12..13)
        assertEquals(a.steps.size.toLong(), c.steps())
    }

    @Test
    fun everySubscriberTicksInTheSameFrame() {
        val f = FakeFrames()
        val c = clock(f)
        val a = Rec()
        val b = Rec()
        val d = Rec()
        c.subscribe(a)
        c.subscribe(b)
        c.subscribe(d)
        run(f, 120)
        assertEquals(a.steps, b.steps)
        assertEquals(a.steps, d.steps)
        assertEquals(a.steps.size.toLong() * 3, c.deliveries())
    }

    @Test
    fun deltaIsTimeSincePreviousStepAndZeroForFirst() {
        val f = FakeFrames()
        val c = clock(f)
        val a = Rec()
        c.subscribe(a)
        run(f, 30)
        assertEquals(0L, a.steps.first().second)
        for (i in 1 until a.steps.size) {
            val d = a.steps[i].second
            assertTrue("delta $d ms is one 12 fps step", d in 75L..95L)
        }
    }

    @Test
    fun lateSubscriberJoinsWithZeroDelta() {
        val f = FakeFrames()
        val c = clock(f)
        val a = Rec()
        c.subscribe(a)
        val t = run(f, 60)
        c.unsubscribe(a) // stops: no callback
        run(f, 600, t) // ten idle seconds: nothing scheduled
        assertFalse(c.isRunning())

        val b = Rec()
        c.subscribe(b)
        run(f, 1, t + 600 * frameNs)
        assertEquals(1, b.steps.size)
        assertEquals("first step after an idle gap is delta 0", 0L, b.steps.first().second)
    }

    @Test
    fun pauseStopsAndResumeRestarts() {
        val f = FakeFrames()
        val c = clock(f)
        val a = Rec()
        c.subscribe(a)
        val t = run(f, 30)
        val before = a.steps.size
        c.pause()
        assertFalse(c.isRunning())
        run(f, 60, t)
        assertEquals("no steps while paused", before, a.steps.size)

        c.resume()
        assertTrue(c.isRunning())
        run(f, 60, t + 60 * frameNs)
        assertTrue("steps resume after resume()", a.steps.size > before)
    }

    @Test
    fun subscriberLeavingDuringStepIsSafe() {
        val f = FakeFrames()
        val c = clock(f)
        val leaver = object : AnimSubscriber {
            override fun onAnimStep(uptimeMs: Long, deltaMs: Long) = c.unsubscribe(this)
        }
        val a = Rec()
        c.subscribe(leaver)
        c.subscribe(a)
        run(f, 1)
        assertEquals("the other subscriber still got the step", 1, a.steps.size)
        assertEquals(1, c.subscriberCount())
    }
}
