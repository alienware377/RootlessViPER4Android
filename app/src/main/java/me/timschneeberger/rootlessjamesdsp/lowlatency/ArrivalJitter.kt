package me.timschneeberger.rootlessjamesdsp.lowlatency

import kotlin.math.max
import kotlin.math.min

/**
 * How unevenly capture blocks arrive.
 *
 * If audio came in as a smooth stream, block number n (frame count `frames`)
 * would be complete at `start + frames / rate`. In reality Android hands it
 * over in bursts, so the value `time - frames / rate` jumps around. The gap
 * between its highest and lowest value over the last few seconds is how long
 * the output has to be able to coast on its queue to ride out the worst wait.
 *
 * Two buckets of [BUCKET_NS] each give a window of 5 to 10 seconds without
 * keeping a list.
 */
class ArrivalJitter {
    private var curMin = Long.MAX_VALUE
    private var curMax = Long.MIN_VALUE
    private var prevMin = Long.MAX_VALUE
    private var prevMax = Long.MIN_VALUE
    private var bucketStartNs = 0L

    fun reset() {
        curMin = Long.MAX_VALUE
        curMax = Long.MIN_VALUE
        prevMin = Long.MAX_VALUE
        prevMax = Long.MIN_VALUE
        bucketStartNs = 0L
    }

    /** [framesRead] is the running total after the block that arrived at [nowNs]. */
    fun add(nowNs: Long, framesRead: Long, sampleRate: Int) {
        if (sampleRate <= 0) return
        if (bucketStartNs == 0L) bucketStartNs = nowNs
        if (nowNs - bucketStartNs >= BUCKET_NS) {
            prevMin = curMin
            prevMax = curMax
            curMin = Long.MAX_VALUE
            curMax = Long.MIN_VALUE
            bucketStartNs = nowNs
        }
        // Whole seconds and the remainder apart: the product with 1e9 overflows after about 53 hours.
        val x = nowNs - (framesRead / sampleRate) * 1_000_000_000L - (framesRead % sampleRate) * 1_000_000_000L / sampleRate
        curMin = min(curMin, x)
        curMax = max(curMax, x)
    }

    /** The spread in frames, 0 until there is something to compare. */
    fun jitterFrames(sampleRate: Int): Int {
        val lo = min(curMin, prevMin)
        val hi = max(curMax, prevMax)
        if (lo == Long.MAX_VALUE || hi == Long.MIN_VALUE || sampleRate <= 0) return 0
        val spread = hi - lo
        if (spread >= MAX_SPREAD_NS) return MAX_FRAMES
        return (spread * sampleRate / 1_000_000_000L).toInt().coerceIn(0, MAX_FRAMES)
    }

    companion object {
        const val BUCKET_NS = 5_000_000_000L
        private const val MAX_SPREAD_NS = 1_000_000_000L
        /** A reading past this is a pause, not jitter. */
        const val MAX_FRAMES = 48_000
    }
}
