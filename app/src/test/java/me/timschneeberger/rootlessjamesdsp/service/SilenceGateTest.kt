package me.timschneeberger.rootlessjamesdsp.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceGateTest {
    @Test
    fun `it closes after twenty seconds of silence in a row`() {
        val gate = SilenceGate()
        // blocks of 0.125 s add up exactly
        repeat(159) { assertFalse(gate.update(true, 0.125)) }
        assertTrue(gate.update(true, 0.125))
        assertTrue(gate.update(true, 0.125))
    }

    @Test
    fun `any sound opens it at once and the count starts over`() {
        val gate = SilenceGate()
        repeat(300) { gate.update(true, 0.125) }
        assertFalse(gate.update(false, 0.125))
        repeat(150) { assertFalse(gate.update(true, 0.125)) }
    }

    @Test
    fun `the track is not started again while the gate holds it stopped`() {
        // The pass right after the gate stopped the track: nothing may restart it
        assertFalse(SilenceGate.mayStartTrack(gated = true, trackPlaying = false))
        assertFalse(SilenceGate.mayStartTrack(gated = true, trackPlaying = true))
    }

    @Test
    fun `a stopped track is started when the gate is open`() {
        assertTrue(SilenceGate.mayStartTrack(gated = false, trackPlaying = false))
        assertFalse(SilenceGate.mayStartTrack(gated = false, trackPlaying = true))
    }

    @Test
    fun `silence is only skipped when power saving is on and nothing is being recorded`() {
        assertTrue(SilenceGate.maySkipSilence(suspendOnIdle = true, recordingActive = false))
        assertFalse(SilenceGate.maySkipSilence(suspendOnIdle = true, recordingActive = true))
        assertFalse(SilenceGate.maySkipSilence(suspendOnIdle = false, recordingActive = false))
        assertFalse(SilenceGate.maySkipSilence(suspendOnIdle = false, recordingActive = true))
    }

    @Test
    fun `idle suspension waits for the effect tail to fade`() {
        // A reverb tail still sounding: keep running
        assertFalse(SilenceGate.maySuspendIdle(engineQuiet = false, drainedSecs = 0.5))
        assertFalse(SilenceGate.maySuspendIdle(engineQuiet = false, drainedSecs = 19.9))
        // Faded out, or waited long enough for an effect that never settles
        assertTrue(SilenceGate.maySuspendIdle(engineQuiet = true, drainedSecs = 0.0))
        assertTrue(SilenceGate.maySuspendIdle(engineQuiet = false, drainedSecs = SilenceGate.MAX_IDLE_DRAIN_SECS))
    }

    @Test
    fun `a block below about -80 dBFS counts as faded out`() {
        assertTrue(SilenceGate.isQuiet(FloatArray(512)))
        assertTrue(SilenceGate.isQuiet(FloatArray(512) { if (it % 2 == 0) 5e-5f else -5e-5f }))
        assertFalse(SilenceGate.isQuiet(FloatArray(512).also { it[300] = -0.01f }))
        assertTrue(SilenceGate.isQuiet(ShortArray(512) { (it % 7 - 3).toShort() }))
        assertFalse(SilenceGate.isQuiet(ShortArray(512).also { it[10] = 40 }))
    }
}
