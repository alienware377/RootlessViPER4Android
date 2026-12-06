package me.timschneeberger.rootlessjamesdsp.lowlatency

import kotlin.math.max
import kotlin.math.min

/**
 * Sizes for the low latency pipeline, all in stereo frames.
 *
 * The old pipeline reads one big block (the "buffer size" setting), processes
 * it and writes it into a track of the same size, so the delay is at least one
 * block. Here the block is a few milliseconds, the capture buffer is small so
 * a stall cannot pile up much old audio, and the output track holds only a
 * small cushion ([startMarginFrames]) against late blocks.
 *
 * The capture side delivers in bursts (Android feeds playback capture in
 * periods of its own, often about 1024 frames), so the cushion that avoids
 * dropouts can never be much smaller than that burst. [QueueGovernor] finds it
 * by growing on dropouts.
 */
data class LowLatencyPlan(
    /** Frames per capture read and per processing step. */
    val blockFrames: Int,
    /** Size of the AudioRecord buffer. */
    val captureFrames: Int,
    /** Size of the AudioTrack allocation, the most the output queue can ever hold. */
    val trackCapacityFrames: Int,
    /** Cushion the output starts with. */
    val startMarginFrames: Int,
    /** The cushion never grows past this (the old buffer size, less room for the blocks in flight). */
    val maxMarginFrames: Int,
    /** How much the cushion grows by on a dropout. */
    val stepFrames: Int,
) {
    /** How much the track may hold while the cushion is [marginFrames]. */
    fun bufferFramesFor(marginFrames: Int): Int =
        min(trackCapacityFrames, marginFrames + HEADROOM_BLOCKS * blockFrames)

    companion object {
        const val MIN_BLOCK_FRAMES = 256
        const val MIN_CAPTURE_FRAMES = 2048
        private const val MIN_BURST = 64
        private const val MAX_BURST = 2048
        /** Blocks that can land in the queue at once when a capture burst arrives. */
        private const val HEADROOM_BLOCKS = 4

        /** A pause longer than the capture buffer (plus this) outside the read means audio piled up. */
        private const val STALL_SLACK_NS = 10_000_000L

        /**
         * @param outputBurstFrames the device's output frames per buffer
         * @param captureMinFrames the smallest capture buffer Android accepts (0 when unknown)
         * @param oldBufferFrames the buffer size setting, in frames; nothing here goes above it
         */
        fun create(outputBurstFrames: Int, captureMinFrames: Int, oldBufferFrames: Int): LowLatencyPlan {
            val burst = outputBurstFrames.coerceIn(MIN_BURST, MAX_BURST)
            val old = max(oldBufferFrames, MIN_BURST)

            // A whole number of bursts, so reads line up with how the mixer works.
            val perBlock = (MIN_BLOCK_FRAMES + burst - 1) / burst
            val block = min(burst * perBlock, old)

            val capture = max(
                max(captureMinFrames, 2 * block),
                min(max(4 * block, MIN_CAPTURE_FRAMES), old),
            )

            val startMargin = max(2 * burst, block)
            val maxMargin = max(startMargin, old - HEADROOM_BLOCKS * block)
            val capacity = maxMargin + HEADROOM_BLOCKS * block

            return LowLatencyPlan(
                blockFrames = block,
                captureFrames = capture,
                trackCapacityFrames = capacity,
                startMarginFrames = startMargin,
                maxMarginFrames = maxMargin,
                stepFrames = burst,
            )
        }

        /**
         * How long the processing thread may spend away from the capture read
         * before the capture buffer has to be assumed full of old audio: the
         * longer of the two buffers it feeds, plus a little slack. Normal
         * burst gaps are far shorter than this.
         */
        fun stallThresholdNs(sampleRate: Int, captureFrames: Int, outputBufferFrames: Int): Long {
            if (sampleRate <= 0) return Long.MAX_VALUE
            return max(captureFrames, outputBufferFrames) * 1_000_000_000L / sampleRate + STALL_SLACK_NS
        }
    }
}
