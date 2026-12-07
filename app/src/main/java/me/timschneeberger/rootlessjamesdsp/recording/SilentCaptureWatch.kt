package me.timschneeberger.rootlessjamesdsp.recording

/**
 * Notices a recording that only hears silence while something is playing.
 *
 * An app that forbids being recorded (Spotify is the usual one) is not
 * refused by Android: its sound arrives as digital silence. The file then
 * fills with silence and nothing says why. This tells the user once.
 *
 * Silence alone proves nothing (the music may be paused), so after
 * [thresholdMs] of it in a row the caller is asked whether a player is
 * active. That question costs a binder call, so it is repeated no more
 * often than every [recheckMs] while the silence goes on.
 *
 * Used from the capture thread only.
 */
internal class SilentCaptureWatch(
    private val thresholdMs: Long = DEFAULT_THRESHOLD_MS,
    private val recheckMs: Long = DEFAULT_RECHECK_MS,
) {
    private var silentMs = 0L
    private var nextCheckAtMs = thresholdMs
    private var told = false

    /**
     * One block went by. Returns true exactly once per watch: the moment the
     * silence has lasted long enough and something is playing.
     */
    fun onBlock(silent: Boolean, blockMs: Long, somethingPlaying: () -> Boolean): Boolean {
        if (told) return false
        if (!silent) {
            silentMs = 0
            nextCheckAtMs = thresholdMs
            return false
        }
        silentMs += blockMs
        if (silentMs < nextCheckAtMs) return false
        nextCheckAtMs = silentMs + recheckMs
        if (!somethingPlaying()) return false
        told = true
        return true
    }

    companion object {
        const val DEFAULT_THRESHOLD_MS = 6_000L
        const val DEFAULT_RECHECK_MS = 2_000L

        /** True when every sample is (nearly) zero. */
        fun isSilent(block: FloatArray, count: Int): Boolean {
            for (i in 0 until count) {
                val v = block[i]
                if (v > 1e-7f || v < -1e-7f) return false
            }
            return true
        }

        fun isSilent(block: ShortArray, count: Int): Boolean {
            for (i in 0 until count) if (block[i].toInt() != 0) return false
            return true
        }
    }
}
