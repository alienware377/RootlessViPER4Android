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

        /**
         * How long the loop keeps running after the last session goes away,
         * so reverb, echo and convolver tails can fade out before it suspends.
         * Suspending mid-tail froze that tail inside the effects, and it then
         * played over the start of the next song. Past this the loop suspends
         * anyway, so an effect that never settles cannot keep it awake.
         */
        const val MAX_IDLE_DRAIN_SECS = 20.0

        /** About -80 dBFS: below this a processed block counts as faded out. */
        private const val QUIET_FLOAT = 1e-4f
        private const val QUIET_SHORT = 3

        fun isQuiet(buffer: FloatArray): Boolean {
            for (v in buffer) if (v > QUIET_FLOAT || v < -QUIET_FLOAT) return false
            return true
        }

        fun isQuiet(buffer: ShortArray): Boolean {
            for (v in buffer) if (v > QUIET_SHORT || v < -QUIET_SHORT) return false
            return true
        }

        /**
         * Whether the idle loop may suspend now: only once the effect output
         * has faded out, or after [MAX_IDLE_DRAIN_SECS] of waiting for it.
         */
        fun maySuspendIdle(engineQuiet: Boolean, drainedSecs: Double): Boolean =
            engineQuiet || drainedSecs >= MAX_IDLE_DRAIN_SECS
    }
}
