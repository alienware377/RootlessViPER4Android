package me.timschneeberger.rootlessjamesdsp.lowlatency

import kotlin.math.max
import kotlin.math.min

/**
 * Decides how much audio the output track keeps queued ahead of the speaker,
 * which is the delay this pipeline adds on top of the capture.
 *
 * A bigger track buffer alone does not help here. The loop writes one block for
 * each block it reads, and both run at the speed of the audio, so the queue
 * stays about as full as it was when playback started. The queue has to be
 * filled on purpose:
 *
 * - At the start, [marginFrames] of silence go in ahead of the first block.
 * - When the track runs dry (its dropout counter rises) the queue is topped up
 *   by one step, or by the jitter seen on the capture side if that is bigger.
 *   The cushion only grows; it never goes below what has been seen to work.
 * - When the lowest queue level over a window stays well above the cushion
 *   plus the capture jitter (the capture clock runs a little faster than the
 *   output clock, or a stall left audio queued) the surplus is cut from the
 *   next blocks, so the delay cannot creep up for ever.
 *
 * Pure logic, no Android types, called once per block from the audio thread.
 */
class QueueGovernor(private val plan: LowLatencyPlan) {
    /** What to do around the next write. Reused on every call. */
    class Decision {
        /** Frames of silence to write first. */
        var silenceFrames = 0
        /** Frames to leave out from the start of the block. */
        var dropFrames = 0

        internal fun clear() {
            silenceFrames = 0
            dropFrames = 0
        }
    }

    var marginFrames = plan.startMarginFrames
        private set
    var growCount = 0
        private set
    var trimmedFrames = 0L
        private set
    var insertedFrames = 0L
        private set

    /** How much the output track may hold right now. */
    val bufferFrames: Int
        get() = plan.bufferFramesFor(marginFrames)

    private var lastUnderruns = 0
    private var baselinePending = true
    /** Level readings are not used for trimming before this; every dropout and start pushes it out. */
    private var settleUntilMs = 0L
    /** The cushion may grow again from this time on; only a real growth pushes it out. */
    private var growAllowedAtMs = 0L
    private var windowMin = Int.MAX_VALUE
    private var windowStartMs = 0L
    private var pendingDrop = 0
    private var trimQuietUntilMs = 0L

    /** The output track is about to start again. The cushion stays; the dropout baseline does not. */
    fun restart() {
        baselinePending = true
        windowMin = Int.MAX_VALUE
        pendingDrop = 0
    }

    /**
     * The capture side just skipped ahead (the pipe reader on its own, or a
     * resync after the thread was away). Whatever the queue level showed up to
     * now belongs to audio that is gone, so it is not used to cut more, and
     * the dropouts the stall caused say nothing about the cushion: the next
     * block takes a fresh dropout baseline.
     */
    fun noteInputSkip(nowMs: Long) {
        baselinePending = true
        windowMin = Int.MAX_VALUE
        windowStartMs = nowMs
        pendingDrop = 0
        trimQuietUntilMs = nowMs + SETTLE_MS
    }

    /**
     * Call before each write.
     *
     * @param levelFrames frames in the track not yet played, or -1 when unknown
     * @param underruns the track's dropout counter
     * @param jitterFrames how late capture blocks arrive at worst, from [ArrivalJitter]
     */
    fun onBlock(nowMs: Long, levelFrames: Int, underruns: Int, blockFrames: Int, jitterFrames: Int, out: Decision) {
        out.clear()

        if (baselinePending) {
            // Dropouts while the track was starting up say nothing about the cushion.
            baselinePending = false
            lastUnderruns = underruns
            settleUntilMs = nowMs + SETTLE_MS
            growAllowedAtMs = nowMs + SETTLE_MS
            windowStartMs = nowMs
            return
        }

        if (underruns != lastUnderruns) {
            lastUnderruns = underruns
            if (nowMs >= growAllowedAtMs && marginFrames < plan.maxMarginFrames) {
                val wanted = max(marginFrames + plan.stepFrames, jitterFrames + plan.stepFrames / 2)
                val grown = min(plan.maxMarginFrames, wanted)
                // The queue is empty after a dropout, so the extra silence is the new cushion.
                out.silenceFrames = max(0, grown - max(levelFrames, 0))
                insertedFrames += out.silenceFrames
                marginFrames = grown
                growCount++
                // Dropouts right after a growth are the refill settling, not a verdict on
                // the new cushion. Only a growth waits; dropouts that did not grow it
                // must not push the next growth away, or a cushion that is too small
                // would never get bigger.
                growAllowedAtMs = nowMs + SETTLE_MS
            }
            // Whatever followed a dropout (a refill, a late block) is not a normal level.
            settleUntilMs = nowMs + SETTLE_MS
            windowMin = Int.MAX_VALUE
            windowStartMs = nowMs
            pendingDrop = 0
            return
        }

        if (levelFrames < 0 || nowMs < settleUntilMs || nowMs < trimQuietUntilMs) {
            windowMin = Int.MAX_VALUE
            windowStartMs = nowMs
        } else {
            windowMin = min(windowMin, levelFrames)
            if (nowMs - windowStartMs >= WINDOW_MS) {
                // Bursts leave the lowest level up to one jitter range above the cushion
                // without anything being wrong; only more than that is surplus.
                val surplus = windowMin - marginFrames - max(jitterFrames, plan.stepFrames)
                if (surplus > plan.stepFrames) pendingDrop = surplus
                windowMin = Int.MAX_VALUE
                windowStartMs = nowMs
            }
        }

        if (pendingDrop > 0) {
            val drop = min(pendingDrop, blockFrames)
            pendingDrop -= drop
            trimmedFrames += drop
            out.dropFrames = drop
        }
    }

    companion object {
        /** After a start or a dropout, readings are not used for this long. */
        const val SETTLE_MS = 1500L
        /** How long the lowest queue level is watched before a surplus is cut. */
        const val WINDOW_MS = 2000L
    }
}
