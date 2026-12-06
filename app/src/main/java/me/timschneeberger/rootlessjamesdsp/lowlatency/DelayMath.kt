package me.timschneeberger.rootlessjamesdsp.lowlatency

/**
 * The delay the pipeline adds, from the capture and output timestamps.
 *
 * Every frame of a block is delayed by the same amount (capture and playback
 * both run at the sample rate), so one frame tells the whole story: the newest
 * frame just read and written. The delay is the time since that frame was
 * captured, plus the time until it is heard.
 */
object DelayMath {
    /** Longer than any real delay; a reading past it comes from a stream that just restarted. */
    const val MAX_MS = 2000.0
    private const val MIN_MS = -5.0

    /**
     * A frame position that may be a 32 bit count that has wrapped, put on the
     * same 64 bit count as [reference], a frame count that is within about a
     * day of it. A position that is already 64 bit comes back unchanged.
     */
    fun unwrap(reference: Long, position: Long): Long = reference - (reference - position).toInt()

    /**
     * How long ago the newest frame read from the capture was captured.
     *
     * Frame [capturedFrame] was captured at [capturedAtNs]; [framesRead] frames
     * have been read in all. Null when the reading makes no sense.
     */
    fun captureAgeMs(framesRead: Long, capturedFrame: Long, capturedAtNs: Long, nowNs: Long, sampleRate: Int): Double? {
        if (sampleRate <= 0) return null
        val sinceStamp = (nowNs - capturedAtNs) / 1e6
        val aheadOfStamp = (framesRead - capturedFrame) * 1000.0 / sampleRate
        val age = sinceStamp - aheadOfStamp
        return if (age in MIN_MS..MAX_MS) age.coerceAtLeast(0.0) else null
    }

    /**
     * A guess at the capture side for the Shizuku pipe, which has no capture
     * timestamps: the audio waiting behind the block that was just read, plus
     * one write of the helper (the newest frames only reach the pipe when a
     * whole write is complete). The submix and the helper's recorder buffer
     * are left out, so this is a lower bound, good for comparing settings.
     * Null when the backlog is not known.
     */
    fun pipeCaptureMs(backlogFrames: Int, chunkFrames: Int, sampleRate: Int): Double? {
        if (sampleRate <= 0 || backlogFrames < 0) return null
        return (backlogFrames + maxOf(chunkFrames, 0)) * 1000.0 / sampleRate
    }

    /** Capture age plus output queue, or null when either is missing. */
    fun totalMs(captureMs: Double?, outputMs: Double?): Double? =
        if (captureMs == null || outputMs == null) null else captureMs + outputMs
}
