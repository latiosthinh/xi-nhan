package dev.xperia.aidock

import dev.xperia.aidock.kiosk.FlashBlinker
import dev.xperia.aidock.kiosk.Scheduler
import dev.xperia.aidock.kiosk.Torch
import dev.xperia.aidock.kiosk.TurnSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashBlinkerTest {

    private class FakeTorch(var failAfter: Int = Int.MAX_VALUE) : Torch {
        val calls = mutableListOf<Boolean>()
        override fun set(on: Boolean): Boolean {
            calls += on
            return calls.size <= failAfter
        }
    }

    /** Runs posted callbacks one at a time, in order. */
    private class FakeScheduler : Scheduler {
        val queue = ArrayDeque<Pair<Long, Runnable>>()
        override fun post(delayMs: Long, r: Runnable) {
            queue.addLast(delayMs to r)
        }
        override fun cancel(r: Runnable) {
            queue.removeAll { it.second === r }
        }
        fun runAll(limit: Int = 1_000): List<Long> {
            val delays = mutableListOf<Long>()
            var n = 0
            while (queue.isNotEmpty() && n++ < limit) {
                val (d, r) = queue.removeFirst()
                delays += d
                r.run()
            }
            return delays
        }
    }

    @Test
    fun patternIsOnOffPairsEndingOff() {
        val steps = TurnSignal.steps(3)
        assertEquals(6, steps.size)
        assertEquals(listOf(true, false, true, false, true, false), steps.map { it.first })
        assertFalse(steps.last().first)
        assertTrue(TurnSignal.steps(0).isEmpty())
        assertTrue(TurnSignal.steps(-2).isEmpty())
    }

    @Test
    fun blinkRunsWholePatternAndEndsWithTorchOff() {
        val torch = FakeTorch()
        val sched = FakeScheduler()
        val blinker = FlashBlinker(torch, sched)
        blinker.start(blinks = 2)
        assertTrue(blinker.isBlinking)
        val delays = sched.runAll()
        assertFalse(blinker.isBlinking)
        assertEquals(listOf(true, false, true, false, false), torch.calls)
        assertEquals(
            listOf(TurnSignal.ON_MS, TurnSignal.OFF_MS, TurnSignal.ON_MS, TurnSignal.OFF_MS),
            delays,
        )
    }

    @Test
    fun stopMidBlinkTurnsTorchOffAndCancels() {
        val torch = FakeTorch()
        val sched = FakeScheduler()
        val blinker = FlashBlinker(torch, sched)
        blinker.start(blinks = 5)
        assertEquals(listOf(true), torch.calls)
        blinker.stop()
        assertFalse(blinker.isBlinking)
        assertEquals(listOf(true, false), torch.calls)
        assertTrue(sched.queue.isEmpty())
        blinker.stop() // idempotent: no extra torch call
        assertEquals(listOf(true, false), torch.calls)
    }

    @Test
    fun restartDoesNotStackPatterns() {
        val torch = FakeTorch()
        val sched = FakeScheduler()
        val blinker = FlashBlinker(torch, sched)
        blinker.start(blinks = 3)
        blinker.start(blinks = 3)
        assertEquals(1, sched.queue.size)
        sched.runAll()
        assertFalse(blinker.isBlinking)
        assertFalse(torch.calls.last())
    }

    @Test
    fun failingTorchEndsQuietly() {
        val torch = FakeTorch(failAfter = 0)
        val sched = FakeScheduler()
        val blinker = FlashBlinker(torch, sched)
        blinker.start(blinks = 4)
        assertFalse(blinker.isBlinking)
        assertTrue(sched.queue.isEmpty())
    }
}
