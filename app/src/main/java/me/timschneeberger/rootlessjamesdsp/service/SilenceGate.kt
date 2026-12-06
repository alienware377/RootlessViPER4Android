package me.timschneeberger.rootlessjamesdsp.service

/**
 * The silence gate of the processing loop. Session based idle detection never
 * fires while an app sits paused holding its audio session, so after
 * [thresholdSecs] of digital silence in a row (longer than the longest reverb
 * tail) the loop skips the effect chain and the output track until audio
 * comes back.
 *
 * Used from the processing thread only.
 */
internal class SilenceGate(private val thresholdSecs: Double = 20.0) {
    private var silentSecs = 0.0

    /** Returns true while the gate should keep the effect chain skipped. */
    fun update(silentBuffer: Boolean, bufferSecs: Double): Boolean {
        silentSecs = if (silentBuffer) silentSecs + bufferSecs else 0.0
        return silentSecs >= thresholdSecs
    }

    companion object {
        /**
         * Whether silent stretches may be skipped (gated or idle-suspended)
         * at all. A recording is fed from the output step, so a skipped
         * stretch would be missing from the file and a 60 second pause would
         * save as 20 seconds. While one is running the loop keeps going and
         * the silence is recorded as silence.
         */
        fun maySkipSilence(suspendOnIdle: Boolean, recordingActive: Boolean): Boolean =
            suspendOnIdle && !recordingActive

        /**
         * Whether the loop may start the output track again at the top of a
         * pass. A gated track was stopped on purpose and has nothing queued;
         * starting it here would only make it underrun until real audio
         * comes back, and keep the system counting us as a playing app.
         * Leaving the gate starts it itself.
         */
        fun mayStartTrack(gated: Boolean, trackPlaying: Boolean): Boolean = !gated && !trackPlaying
    }
}
