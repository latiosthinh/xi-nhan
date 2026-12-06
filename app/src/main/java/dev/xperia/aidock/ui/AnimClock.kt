package dev.xperia.aidock.ui

import android.os.SystemClock
import android.view.Choreographer

/**
 * Shared decorative-animation clock (home screen). ONE vsync callback chain
 * drives every decorative animation (WORKING spinner, BACKGROUND cursor,
 * Clawd sprite frames) at [FPS] = 12. Every subscriber is delivered in the
 * same frame callback, so all of them invalidate in the same vsync and their
 * phases never drift. The clock holds no callback while nothing subscribes,
 * and pausing (activity paused or stopped) removes the pending callback.
 */
internal interface AnimSubscriber {
    /** One clock step: [uptimeMs] is the step time, [deltaMs] the time since the previous step. */
    fun onAnimStep(uptimeMs: Long, deltaMs: Long)
}

/** Where vsync callbacks come from: the Choreographer on device, a fake in tests. */
internal interface AnimFrames {
    /** Request one callback for the next frame; [onFrame] gets the frame time in ns. */
    fun request(onFrame: (Long) -> Unit)

    /** Drop the pending request, if any. */
    fun cancel()
}

/** Clock pacing and fan-out. Pure logic: the frame source and time source are injected. */
internal class AnimClock(
    private val frames: AnimFrames,
    private val uptimeMs: () -> Long = SystemClock::uptimeMillis,
) {
    private val subs = ArrayList<AnimSubscriber>(16)
    private val scratch = ArrayList<AnimSubscriber>(16)
    private var pending = false
    private var paused = false
    private var hasStepped = false
    private var lastStepNs = 0L
    private var stepCount = 0L
    private var deliveryCount = 0L

    /** Joins the clock. A new subscriber's first step is delivered on the next frame, with delta 0. */
    fun subscribe(s: AnimSubscriber) {
        if (subs.contains(s)) return
        if (subs.isEmpty()) hasStepped = false
        subs.add(s)
        schedule()
    }

    /** Leaves the clock; the last leaver removes the pending frame callback. */
    fun unsubscribe(s: AnimSubscriber) {
        if (!subs.remove(s)) return
        if (subs.isEmpty()) cancel()
    }

    /** Stops stepping (activity paused or stopped). Subscribers stay registered. */
    fun pause() {
        if (paused) return
        paused = true
        cancel()
    }

    /** Resumes stepping after [pause]. */
    fun resume() {
        if (!paused) return
        paused = false
        schedule()
    }

    /** Test hook: subscribers currently on the clock. */
    internal fun subscriberCount(): Int = subs.size

    /** Test hook: whether a frame callback is pending. */
    internal fun isRunning(): Boolean = pending

    /** Test hook: clock steps taken (one per 12 fps tick, not per vsync). */
    internal fun steps(): Long = stepCount

    /** Test hook: subscriber deliveries made (steps x subscribers). */
    internal fun deliveries(): Long = deliveryCount

    private fun schedule() {
        if (pending || paused || subs.isEmpty()) return
        pending = true
        frames.request(::onFrame)
    }

    private fun cancel() {
        if (!pending) return
        pending = false
        frames.cancel()
    }

    /** One vsync. Steps only when a full [STEP_NS] has passed since the last step. */
    internal fun onFrame(frameNs: Long) {
        pending = false
        if (paused || subs.isEmpty()) return
        if (!hasStepped || frameNs - lastStepNs >= STEP_NS - SLACK_NS) step(frameNs)
        schedule()
    }

    private fun step(frameNs: Long) {
        val deltaMs = if (hasStepped) (frameNs - lastStepNs) / 1_000_000L else 0L
        hasStepped = true
        lastStepNs = frameNs
        stepCount++
        val now = uptimeMs()
        // Snapshot: a subscriber may join or leave while it is being ticked.
        scratch.clear()
        scratch.addAll(subs)
        for (i in scratch.indices) {
            deliveryCount++
            scratch[i].onAnimStep(now, deltaMs)
        }
        scratch.clear()
    }

    companion object {
        /** Shared animation rate: 12 steps per second. */
        const val FPS = 12

        /** One step period, 83.3 ms at 12 fps. */
        const val STEP_NS = 1_000_000_000L / FPS

        /** Vsync jitter allowance: a 60 Hz frame at 66.7 ms does not count as a step. */
        const val SLACK_NS = 4_000_000L
    }
}

/** Choreographer-backed frame source (one pending callback at a time). */
internal class ChoreographerFrames : AnimFrames {
    private var onFrame: ((Long) -> Unit)? = null

    private val callback = Choreographer.FrameCallback { frameNs ->
        val f = onFrame
        onFrame = null
        f?.invoke(frameNs)
    }

    // Looked up per call: the Choreographer is per-thread and may be replaced (tests).
    override fun request(onFrame: (Long) -> Unit) {
        this.onFrame = onFrame
        Choreographer.getInstance().postFrameCallback(callback)
    }

    override fun cancel() {
        onFrame = null
        Choreographer.getInstance().removeFrameCallback(callback)
    }
}

/** The one app-wide clock (main thread only). */
internal object SharedAnimClock {
    val clock: AnimClock = AnimClock(ChoreographerFrames())
}
