package me.timschneeberger.rootlessjamesdsp.lowlatency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArrivalJitterTest {
    private val rate = 48000

    @Test
    fun `nothing is reported before anything arrives`() {
        assertEquals(0, ArrivalJitter().jitterFrames(rate))
    }

    @Test
    fun `a smooth stream has no jitter`() {
        val j = ArrivalJitter()
        var frames = 0L
        for (i in 1..500) {
            frames += 384
            j.add(i * 384L * 1_000_000_000L / rate, frames, rate)
        }
        assertTrue(j.jitterFrames(rate) <= 2)
    }

    @Test
    fun `bursts of 1024 frames read in blocks of 384 show up as nearly a burst of jitter`() {
        val j = ArrivalJitter()
        var read = 0L
        for (m in 1..400) {
            read += 384
            // Block m is complete when the burst holding its last frame has arrived.
            val bursts = (read + 1023) / 1024
            j.add(bursts * 1024L * 1_000_000_000L / rate, read, rate)
        }
        val frames = j.jitterFrames(rate)
        assertTrue("$frames", frames in 800..1024)
    }

    @Test
    fun `old readings fall out of the window`() {
        val j = ArrivalJitter()
        // A one second hiccup early on.
        j.add(1_000_000_000L, 48000, rate)
        j.add(3_000_000_000L, 48000 + 384, rate)
        assertTrue(j.jitterFrames(rate) > 40_000)
        var frames = 48000L + 384
        var t = 3_000_000_000L
        // Smooth afterwards, for longer than two buckets.
        while (t < 3_000_000_000L + 2 * ArrivalJitter.BUCKET_NS + 1_000_000_000L) {
            t += 8_000_000L
            frames += 384
            j.add(t, frames, rate)
        }
        assertTrue(j.jitterFrames(rate) < 100)
    }

    @Test
    fun `a stream that has run for days has no jitter either`() {
        val j = ArrivalJitter()
        // 60 hours in: 1e9 times the frame count would overflow a Long.
        var frames = 60L * 3600 * rate
        var t = 60L * 3600 * 1_000_000_000L
        for (i in 1..500) {
            frames += 384
            t += 384L * 1_000_000_000L / rate
            j.add(t, frames, rate)
        }
        assertTrue(j.jitterFrames(rate) <= 2)
    }
}
