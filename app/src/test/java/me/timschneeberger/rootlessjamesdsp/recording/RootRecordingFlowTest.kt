package me.timschneeberger.rootlessjamesdsp.recording

import me.timschneeberger.rootlessjamesdsp.recording.RootRecordingFlow.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class RootRecordingFlowTest {
    private fun next(recording: Boolean = false, busy: Boolean = false, processing: Boolean = true, mic: Boolean = true) =
        RootRecordingFlow.next(recording, busy, processing, mic)

    @Test
    fun `a tap while recording stops it, whatever else is true`() {
        assertEquals(Step.STOP, next(recording = true))
        assertEquals(Step.STOP, next(recording = true, busy = true, processing = false, mic = false))
    }

    @Test
    fun `a tap while the last one is still closing does nothing`() {
        assertEquals(Step.WAIT, next(busy = true))
    }

    @Test
    fun `nothing is asked for while processing is off`() {
        assertEquals(Step.NEEDS_PROCESSING, next(processing = false, mic = false))
    }

    @Test
    fun `the recording permission comes before the screen capture prompt`() {
        assertEquals(Step.ASK_MICROPHONE, next(mic = false))
        assertEquals(Step.ASK_PROJECTION, next())
    }
}
