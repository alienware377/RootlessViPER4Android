package me.timschneeberger.rootlessjamesdsp.recording

import androidx.annotation.StringRes
import me.timschneeberger.rootlessjamesdsp.R

/** Why a recording was stopped. */
enum class StopReason {
    /** Stopped from the app or the notification. */
    USER,
    /** The sound format changed under it. */
    FORMAT,
    /** The service went away, or the writer gave up on its own. */
    SERVICE,
    /** The screen capture it was made from ended (revoked, or taken by another app). */
    CAPTURE_ENDED,
    /** The capture stopped delivering sound and could not be brought back. */
    CAPTURE_LOST,
    /** The file was open, but the capture that was to fill it could not begin. */
    START_FAILED,
}

/** What to tell once a recording is finished. */
internal object RecordingOutcome {
    /**
     * [failed] is a write error, [kept] means something was recorded, [visible]
     * that the file was published. A problem with the file itself is worth
     * more than the reason it stopped, since that is what decides whether it
     * can be used.
     */
    @StringRes
    fun message(
        failed: Boolean, kept: Boolean, visible: Boolean,
        sizeLimit: Boolean, lostSeconds: Double, reason: StopReason,
    ): Int = when {
        failed || (kept && !visible) -> R.string.record_failed_write
        !kept -> when (reason) {
            StopReason.CAPTURE_ENDED -> R.string.record_nothing_capture_ended
            StopReason.CAPTURE_LOST -> R.string.record_nothing_capture_lost
            StopReason.START_FAILED -> R.string.record_failed_start
            else -> R.string.record_nothing_to_save
        }
        sizeLimit -> R.string.record_stopped_size
        lostSeconds > 0.0 -> R.string.record_saved_gaps
        reason == StopReason.FORMAT -> R.string.record_stopped_format
        reason == StopReason.CAPTURE_ENDED -> R.string.record_stopped_capture_ended
        reason == StopReason.CAPTURE_LOST -> R.string.record_stopped_capture_lost
        else -> R.string.record_saved
    }

    /**
     * How a root capture that is over ends its file. An ended screen capture
     * comes first: a capture that [brokeDown] may be the projection ending,
     * with its callback a moment late.
     */
    fun captureStop(captureEnded: Boolean, brokeDown: Boolean, startFailed: Boolean): StopReason = when {
        captureEnded -> StopReason.CAPTURE_ENDED
        brokeDown -> StopReason.CAPTURE_LOST
        startFailed -> StopReason.START_FAILED
        else -> StopReason.USER
    }
}
