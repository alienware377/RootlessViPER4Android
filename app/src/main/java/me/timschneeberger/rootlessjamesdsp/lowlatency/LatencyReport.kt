package me.timschneeberger.rootlessjamesdsp.lowlatency

/**
 * The latest figures from the processing thread, for the settings screen. The
 * thread publishes about once a second; readers poll.
 */
object LatencyReport {
    class Snapshot(
        val lowLatency: Boolean,
        val sampleRate: Int,
        val blockFrames: Int,
        /** Frames the output track may hold, 0 when it is not tuned. */
        val outputBufferFrames: Int,
        val dropouts: Int,
        val skippedFrames: Long,
        /** Milliseconds since the newest captured frame was captured, or null when the device gives no timestamp. */
        val captureMs: Double?,
        /** Milliseconds from the output queue to the speaker, or null when not measured. */
        val outputMs: Double?,
        /** Whether the output track got the fast path. */
        val fastTrack: Boolean,
        /** Frames of silence kept queued against late blocks, part of [outputMs]; 0 when there is no cushion. */
        val cushionFrames: Int,
        val atMs: Long,
    ) {
        val totalMs: Double? get() = DelayMath.totalMs(captureMs, outputMs)
    }

    @Volatile
    var latest: Snapshot? = null
        private set

    fun publish(snapshot: Snapshot) {
        latest = snapshot
    }

    fun clear() {
        latest = null
    }

    /** The newest report if it is recent enough to still describe a running pipeline. */
    fun current(nowMs: Long): Snapshot? = latest?.takeIf { nowMs - it.atMs <= STALE_MS }

    const val STALE_MS = 4000L
}
