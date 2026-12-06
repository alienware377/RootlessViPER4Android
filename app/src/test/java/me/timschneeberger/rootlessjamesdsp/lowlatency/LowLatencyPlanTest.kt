package me.timschneeberger.rootlessjamesdsp.lowlatency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LowLatencyPlanTest {
    @Test
    fun `a 192 frame burst reads two bursts at a time`() {
        val plan = LowLatencyPlan.create(outputBurstFrames = 192, captureMinFrames = 0, oldBufferFrames = 4096)
        assertEquals(384, plan.blockFrames)
        assertEquals(384, plan.startMarginFrames)
        assertEquals(192, plan.stepFrames)
        assertEquals(2048, plan.captureFrames)
        assertEquals(2560, plan.maxMarginFrames)
        // Never more than the old buffer.
        assertEquals(4096, plan.trackCapacityFrames)
    }

    @Test
    fun `blocks are a whole number of bursts and at least 256 frames`() {
        for (burst in listOf(64, 96, 128, 192, 240, 256, 480, 512)) {
            val plan = LowLatencyPlan.create(burst, 0, 8192)
            assertTrue("burst $burst gave ${plan.blockFrames}", plan.blockFrames >= 256)
            assertEquals("burst $burst", 0, plan.blockFrames % burst)
        }
        assertEquals(256, LowLatencyPlan.create(128, 0, 4096).blockFrames)
        assertEquals(480, LowLatencyPlan.create(240, 0, 4096).blockFrames)
    }

    @Test
    fun `the cushion starts at two bursts but never below one block`() {
        assertEquals(480, LowLatencyPlan.create(240, 0, 4096).startMarginFrames)
        // 64 frame bursts: two bursts is 128, a block is 256.
        assertEquals(256, LowLatencyPlan.create(64, 0, 4096).startMarginFrames)
    }

    @Test
    fun `a small old buffer caps the block and the capture buffer`() {
        val plan = LowLatencyPlan.create(192, 0, 128)
        assertEquals(128, plan.blockFrames)
        assertTrue(plan.captureFrames >= 2 * plan.blockFrames)
        assertTrue(plan.trackCapacityFrames >= plan.startMarginFrames + plan.blockFrames)
        assertEquals(plan.startMarginFrames, plan.maxMarginFrames)
    }

    @Test
    fun `the capture buffer is never below what Android needs`() {
        assertEquals(3000, LowLatencyPlan.create(192, 3000, 4096).captureFrames)
    }

    @Test
    fun `the track buffer follows the cushion up to its capacity`() {
        val plan = LowLatencyPlan.create(192, 0, 4096)
        assertEquals(384 + 4 * 384, plan.bufferFramesFor(384))
        assertEquals(plan.trackCapacityFrames, plan.bufferFramesFor(plan.maxMarginFrames))
    }

    @Test
    fun `a pause shorter than the buffers is not a stall`() {
        // 2048 frames at 48 kHz is 42.7 ms; a burst gap of 21 ms plus a block is well inside.
        val ns = LowLatencyPlan.stallThresholdNs(48000, 2048, 1920)
        assertTrue("$ns", ns in 50_000_000L..55_000_000L)
        assertTrue(ns > (1024 + 384) * 1_000_000_000L / 48000)
    }
}
