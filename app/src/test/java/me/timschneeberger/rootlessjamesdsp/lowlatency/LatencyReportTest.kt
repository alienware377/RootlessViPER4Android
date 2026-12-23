package me.timschneeberger.rootlessjamesdsp.lowlatency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LatencyReportTest {
    private fun snapshot(atMs: Long) = LatencyReport.Snapshot(
        lowLatency = true, sampleRate = 48000, blockFrames = 384, outputBufferFrames = 1920,
        dropouts = 0, skippedFrames = 0, captureMs = 20.0, outputMs = 30.0, fastTrack = true,
        cushionFrames = 480, atMs = atMs,
    )

    @Test
    fun `a report is only current for a few seconds`() {
        LatencyReport.publish(snapshot(1000))
        assertNotNull(LatencyReport.current(2000))
        assertNull(LatencyReport.current(1000 + LatencyReport.STALE_MS + 1))
        LatencyReport.clear()
        assertNull(LatencyReport.current(1000))
    }

    @Test
    fun `the total adds the two ends`() {
        assertEquals(50.0, snapshot(0).totalMs!!, 1e-9)
    }
}
