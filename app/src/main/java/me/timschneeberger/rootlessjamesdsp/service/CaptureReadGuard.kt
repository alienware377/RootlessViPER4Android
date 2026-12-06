package me.timschneeberger.rootlessjamesdsp.service

/**
 * Decides what the processing loop does with the result of a capture read.
 *
 * AudioRecord.read returns the number of samples it filled, which can be less
 * than asked for when the recorder is stopped under the read, or a negative
 * error (dead object after an audioserver restart or a lost projection,
 * invalid operation, bad value). Ignoring it processes whatever the buffer
 * held from the block before, and on a dead recorder every read and write
 * returns at once, so the loop would spin a core at full speed.
 *
 * A short read still carries real audio, so it is processed (the caller
 * silences the rest of the buffer). Nothing at all, or an error, is retried:
 * first a short pause, then by rebuilding the recorder with a growing pause,
 * and when that does not help either the capture is given up on.
 *
 * Used from the processing thread only.
 */
internal class CaptureReadGuard {
    enum class Verdict {
        /** Audio arrived. Process the first [validSamples] samples of the buffer. */
        Process,
        /** Nothing usable, try the same recorder again after [pauseMs]. */
        Wait,
        /** The recorder is not delivering. Rebuild it after [pauseMs]. */
        Rebuild,
        /** Rebuilding did not help. End the capture. */
        GiveUp,
    }

    /** Samples of the last buffer that hold audio. Only meaningful after [Verdict.Process]. */
    var validSamples = 0
        private set

    /** How long to pause before the next attempt. */
    var pauseMs = 0L
        private set

    private var bad = 0

    fun onRead(read: Int, wanted: Int): Verdict {
        if (read > 0) {
            bad = 0
            validSamples = minOf(read, wanted)
            pauseMs = 0
            return Verdict.Process
        }
        bad++
        validSamples = 0
        return when {
            bad >= GIVE_UP_AFTER -> { pauseMs = 0; Verdict.GiveUp }
            bad >= REBUILD_FROM -> {
                pauseMs = minOf(MAX_PAUSE_MS, FIRST_REBUILD_PAUSE_MS shl (bad - REBUILD_FROM))
                Verdict.Rebuild
            }
            else -> { pauseMs = WAIT_PAUSE_MS; Verdict.Wait }
        }
    }

    companion object {
        private const val REBUILD_FROM = 3
        private const val GIVE_UP_AFTER = 8
        private const val WAIT_PAUSE_MS = 20L
        private const val FIRST_REBUILD_PAUSE_MS = 100L
        private const val MAX_PAUSE_MS = 1000L
    }
}
