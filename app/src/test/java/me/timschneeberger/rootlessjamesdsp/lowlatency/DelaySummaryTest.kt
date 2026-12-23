package me.timschneeberger.rootlessjamesdsp.lowlatency

import me.timschneeberger.rootlessjamesdsp.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DelaySummaryTest {
    private fun snapshot(
        lowLatency: Boolean = true,
        captureMs: Double? = 20.4,
        outputMs: Double? = 64.6,
        fastTrack: Boolean = true,
        cushionFrames: Int = 480,
    ) = LatencyReport.Snapshot(
        lowLatency = lowLatency, sampleRate = 48000, blockFrames = 384, outputBufferFrames = 1248,
        dropouts = 2, skippedFrames = 0, captureMs = captureMs, outputMs = outputMs,
        fastTrack = fastTrack, cushionFrames = cushionFrames, atMs = 0,
    )

    /** Renders each string as its name and arguments, so the tests read without the English text. */
    private val strings = DelaySummary.Strings { id, args ->
        val name = when (id) {
            R.string.audio_format_delay_idle -> "idle"
            R.string.audio_format_delay_total -> "total"
            R.string.audio_format_delay_total_split -> "totalSplit"
            R.string.audio_format_delay_output_only -> "output"
            R.string.audio_format_delay_output_only_split -> "outputSplit"
            R.string.audio_format_delay_fast_path_yes -> "fast"
            R.string.audio_format_delay_fast_path_no -> "notFast"
            R.string.audio_format_delay_buffer -> "buffer"
            else -> "?"
        }
        if (args.isEmpty()) name else "$name(${args.joinToString(",")})"
    }

    @Test
    fun `the output side is split into the cushion and the path`() {
        // 480 frames at 48 kHz is 10 ms of the 65 ms output side.
        assertEquals("totalSplit(85,20,10,55) fast buffer(1248,2)", DelaySummary.text(snapshot(), strings))
    }

    @Test
    fun `a refused fast path is said`() {
        assertEquals(
            "totalSplit(85,20,10,55) notFast buffer(1248,2)",
            DelaySummary.text(snapshot(fastTrack = false), strings),
        )
    }

    @Test
    fun `without low latency there is no cushion and no fast path to report`() {
        assertEquals(
            "total(85,20,65) buffer(1248,2)",
            DelaySummary.text(snapshot(lowLatency = false, fastTrack = false, cushionFrames = 0), strings),
        )
    }

    @Test
    fun `without capture timing only the output side is shown`() {
        assertEquals("outputSplit(65,10,55) fast buffer(1248,2)", DelaySummary.text(snapshot(captureMs = null), strings))
        assertEquals(
            "output(65) buffer(1248,2)",
            DelaySummary.text(snapshot(lowLatency = false, captureMs = null, cushionFrames = 0), strings),
        )
    }

    @Test
    fun `nothing is shown before the output side is measured`() {
        assertEquals("idle", DelaySummary.text(null, strings))
        assertEquals("idle", DelaySummary.text(snapshot(outputMs = null), strings))
    }

    @Test
    fun `the parts add up to the total after rounding`() {
        val parts = DelaySummary.parts(snapshot(captureMs = 20.5, outputMs = 30.5, cushionFrames = 500))!!
        assertEquals(parts.totalMs!!, parts.captureMs!! + parts.cushionMs!! + parts.pathMs!!)
    }

    @Test
    fun `a cushion larger than the measured output leaves no negative path`() {
        val parts = DelaySummary.parts(snapshot(outputMs = 5.0, cushionFrames = 480))!!
        assertEquals(5, parts.cushionMs)
        assertEquals(0, parts.pathMs)
    }

    @Test
    fun `a cushion left over from low latency mode is ignored when it is off`() {
        assertNull(DelaySummary.parts(snapshot(lowLatency = false))!!.cushionMs)
    }
}
