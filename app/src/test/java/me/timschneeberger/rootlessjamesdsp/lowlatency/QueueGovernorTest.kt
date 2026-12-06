package me.timschneeberger.rootlessjamesdsp.lowlatency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueGovernorTest {
    private val plan = LowLatencyPlan.create(192, 0, 4096)
    private val out = QueueGovernor.Decision()

    private fun governor(): QueueGovernor = QueueGovernor(plan).also {
        // First call after a start only takes the dropout baseline.
        it.onBlock(0, 0, 0, plan.blockFrames, 0, out)
    }

    @Test
    fun `dropouts while the track starts up do not grow the cushion`() {
        val g = QueueGovernor(plan)
        g.onBlock(0, 0, 7, plan.blockFrames, 0, out)
        assertEquals(plan.startMarginFrames, g.marginFrames)
        assertEquals(0, out.silenceFrames)
        // And the count it saw is the baseline, so no growth at the next block either.
        g.onBlock(10, 100, 7, plan.blockFrames, 0, out)
        assertEquals(plan.startMarginFrames, g.marginFrames)
    }

    @Test
    fun `a dropout grows the cushion by one step and refills it`() {
        val g = governor()
        g.onBlock(2000, 0, 1, plan.blockFrames, 0, out)
        assertEquals(plan.startMarginFrames + plan.stepFrames, g.marginFrames)
        assertEquals(plan.startMarginFrames + plan.stepFrames, out.silenceFrames)
        assertEquals(plan.bufferFramesFor(g.marginFrames), g.bufferFrames)
        assertEquals(1, g.growCount)
    }

    @Test
    fun `the refill leaves out what is still queued`() {
        val g = governor()
        g.onBlock(2000, 100, 1, plan.blockFrames, 0, out)
        assertEquals(plan.startMarginFrames + plan.stepFrames - 100, out.silenceFrames)
    }

    @Test
    fun `dropouts right after a dropout count once`() {
        val g = governor()
        g.onBlock(2000, 0, 1, plan.blockFrames, 0, out)
        val grown = g.marginFrames
        g.onBlock(2008, 0, 2, plan.blockFrames, 0, out)
        assertEquals(grown, g.marginFrames)
        assertEquals(0, out.silenceFrames)
        g.onBlock(2000 + QueueGovernor.SETTLE_MS + 10, 0, 3, plan.blockFrames, 0, out)
        assertEquals(grown + plan.stepFrames, g.marginFrames)
    }

    @Test
    fun `a large capture jitter lets the cushion jump instead of creeping`() {
        val g = governor()
        g.onBlock(2000, 0, 1, plan.blockFrames, 1024, out)
        assertEquals(1024 + plan.stepFrames / 2, g.marginFrames)
    }

    @Test
    fun `the cushion stops at the cap and never shrinks`() {
        val g = governor()
        var t = 2000L
        var underruns = 0
        repeat(100) {
            t += QueueGovernor.SETTLE_MS + 10
            g.onBlock(t, 0, ++underruns, plan.blockFrames, 0, out)
        }
        assertEquals(plan.maxMarginFrames, g.marginFrames)
        // Past the cap a dropout adds nothing.
        t += QueueGovernor.SETTLE_MS + 10
        g.onBlock(t, 0, ++underruns, plan.blockFrames, 0, out)
        assertEquals(0, out.silenceFrames)
        assertEquals(plan.maxMarginFrames, g.marginFrames)
    }

    @Test
    fun `a queue that stays far above the cushion is trimmed a block at a time`() {
        val g = governor()
        var t = 10L
        var dropped = 0
        var maxDrop = 0
        while (t < 8000) {
            g.onBlock(t, 2000, 0, plan.blockFrames, 0, out)
            dropped += out.dropFrames
            maxDrop = maxOf(maxDrop, out.dropFrames)
            t += 8
        }
        assertTrue("dropped $dropped", dropped > 0)
        assertTrue("one block at most per write, saw $maxDrop", maxDrop <= plan.blockFrames)
        assertEquals(dropped.toLong(), g.trimmedFrames)
        // The surplus was the level minus the cushion minus the allowance for bursts.
        val expectedPerWindow = 2000 - plan.startMarginFrames - plan.stepFrames
        assertTrue(dropped >= expectedPerWindow)
    }

    @Test
    fun `a level the burst jitter explains is left alone`() {
        val g = governor()
        var t = 10L
        while (t < 20_000) {
            // Cushion 384 plus a burst of 1024 is where the lowest level ends up between bursts.
            g.onBlock(t, plan.startMarginFrames + 1000, 0, plan.blockFrames, 1024, out)
            assertEquals(0, out.dropFrames)
            t += 8
        }
        assertEquals(0L, g.trimmedFrames)
    }

    @Test
    fun `a level that dips low even once is not trimmed`() {
        val g = governor()
        var t = 10L
        var n = 0
        while (t < 20_000) {
            g.onBlock(t, if (n++ % 50 == 0) 100 else 3000, 0, plan.blockFrames, 0, out)
            assertEquals(0, out.dropFrames)
            t += 8
        }
    }

    @Test
    fun `restart keeps the cushion that worked and takes a new baseline`() {
        val g = governor()
        g.onBlock(2000, 0, 1, plan.blockFrames, 0, out)
        val grown = g.marginFrames
        g.restart()
        g.onBlock(5000, 0, 9, plan.blockFrames, 0, out)
        assertEquals(grown, g.marginFrames)
        assertEquals(0, out.silenceFrames)
        g.onBlock(5010, 0, 9, plan.blockFrames, 0, out)
        assertEquals(grown, g.marginFrames)
    }

    @Test
    fun `an unknown level never trims or crashes`() {
        val g = governor()
        var t = 10L
        while (t < 10_000) {
            g.onBlock(t, -1, 0, plan.blockFrames, 0, out)
            assertEquals(0, out.dropFrames)
            t += 8
        }
    }

    @Test
    fun `an input skip clears the queue history so no more is cut on top`() {
        val g = governor()
        var t = 10L
        var dropped = 0
        while (t < 6000) {
            g.onBlock(t, 2000, 0, plan.blockFrames, 0, out)
            dropped += out.dropFrames
            // The reader skips ahead every second: the window never gets to finish.
            if (t % 1000 < 8) g.noteInputSkip(t)
            t += 8
        }
        assertEquals(0, dropped)
    }

    @Test
    fun `steady dropouts grow the cushion step by step until they stop`() {
        val g = governor()
        var underruns = 0
        var t = 0L
        // A dropout every half second, for six seconds. A growth is allowed every
        // settle period (1.5 s) however many dropouts come in between.
        while (t < 6000) {
            t += 500
            g.onBlock(t, 0, ++underruns, plan.blockFrames, 0, out)
        }
        assertEquals(4, g.growCount)
        assertEquals(plan.startMarginFrames + 4 * plan.stepFrames, g.marginFrames)
        // They stop: nothing more happens.
        val settled = g.marginFrames
        while (t < 20_000) {
            t += 8
            g.onBlock(t, g.marginFrames, underruns, plan.blockFrames, 0, out)
        }
        assertEquals(settled, g.marginFrames)
    }

    @Test
    fun `a stall is not taken as a cushion failure`() {
        val g = governor()
        // The thread is away, the track runs dry (dropout counted), then the capture resyncs.
        g.noteInputSkip(5000)
        g.onBlock(5008, 0, 1, plan.blockFrames, 900, out)
        assertEquals(plan.startMarginFrames, g.marginFrames)
        assertEquals(0, out.silenceFrames)
        // A dropout right after the resync is still the stall settling.
        g.onBlock(5016, 0, 2, plan.blockFrames, 900, out)
        assertEquals(plan.startMarginFrames, g.marginFrames)
        // A real dropout later grows it as usual.
        g.onBlock(5008 + QueueGovernor.SETTLE_MS + 10, 0, 3, plan.blockFrames, 0, out)
        assertEquals(plan.startMarginFrames + plan.stepFrames, g.marginFrames)
    }
}
