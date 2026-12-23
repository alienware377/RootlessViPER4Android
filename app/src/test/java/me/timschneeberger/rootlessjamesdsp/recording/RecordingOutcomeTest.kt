package me.timschneeberger.rootlessjamesdsp.recording

import me.timschneeberger.rootlessjamesdsp.R
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingOutcomeTest {
    private fun message(
        reason: StopReason,
        failed: Boolean = false, kept: Boolean = true, visible: Boolean = true,
        sizeLimit: Boolean = false, lostSeconds: Double = 0.0,
    ) = RecordingOutcome.message(failed, kept, visible, sizeLimit, lostSeconds, reason)

    @Test
    fun `a plain stop says the file is saved`() {
        assertEquals(R.string.record_saved, message(StopReason.USER))
        assertEquals(R.string.record_saved, message(StopReason.SERVICE))
    }

    @Test
    fun `an ended screen capture says the file is saved and why it stopped`() {
        assertEquals(R.string.record_stopped_capture_ended, message(StopReason.CAPTURE_ENDED))
    }

    @Test
    fun `a lost capture says the file is saved and why it stopped`() {
        assertEquals(R.string.record_stopped_capture_lost, message(StopReason.CAPTURE_LOST))
    }

    @Test
    fun `a format change keeps its own message`() {
        assertEquals(R.string.record_stopped_format, message(StopReason.FORMAT))
    }

    @Test
    fun `nothing recorded still names the capture that ended`() {
        assertEquals(R.string.record_nothing_capture_ended, message(StopReason.CAPTURE_ENDED, kept = false, visible = false))
        assertEquals(R.string.record_nothing_capture_lost, message(StopReason.CAPTURE_LOST, kept = false, visible = false))
        assertEquals(R.string.record_nothing_to_save, message(StopReason.USER, kept = false, visible = false))
    }

    @Test
    fun `a capture that never began says the start failed`() {
        assertEquals(R.string.record_failed_start, message(StopReason.START_FAILED, kept = false, visible = false))
    }

    @Test
    fun `an ended screen capture names the stop even when the reads broke down first`() {
        assertEquals(StopReason.CAPTURE_ENDED, RecordingOutcome.captureStop(captureEnded = true, brokeDown = true, startFailed = false))
        assertEquals(StopReason.CAPTURE_ENDED, RecordingOutcome.captureStop(captureEnded = true, brokeDown = false, startFailed = true))
    }

    @Test
    fun `a root capture ends its file with the reason it stopped`() {
        assertEquals(StopReason.CAPTURE_LOST, RecordingOutcome.captureStop(captureEnded = false, brokeDown = true, startFailed = false))
        assertEquals(StopReason.START_FAILED, RecordingOutcome.captureStop(captureEnded = false, brokeDown = false, startFailed = true))
        assertEquals(StopReason.USER, RecordingOutcome.captureStop(captureEnded = false, brokeDown = false, startFailed = false))
    }

    @Test
    fun `problems with the file come before the reason it stopped`() {
        for (reason in StopReason.values()) {
            assertEquals(R.string.record_failed_write, message(reason, failed = true))
            assertEquals(R.string.record_failed_write, message(reason, visible = false))
            assertEquals(R.string.record_stopped_size, message(reason, sizeLimit = true))
            assertEquals(R.string.record_saved_gaps, message(reason, lostSeconds = 1.5))
        }
    }

    @Test
    fun `a write error wins even when nothing was kept`() {
        assertEquals(R.string.record_failed_write, message(StopReason.CAPTURE_ENDED, failed = true, kept = false, visible = false))
    }
}
