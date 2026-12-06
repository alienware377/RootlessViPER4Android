package me.timschneeberger.rootlessjamesdsp.capture

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * Reads raw PCM that the Shizuku capture helper writes into a pipe, and hands
 * it out as whole float or 16-bit sample buffers, the same shapes AudioRecord
 * fills for the screen capture method.
 *
 * A pipe hands out whatever is there, so one read can return part of a
 * sample or part of a buffer. Every read here waits until the whole buffer
 * is filled. When the helper closes its end (stopped, crashed, Shizuku gone)
 * the read throws EOFException, which the caller treats as the capture ending.
 *
 * The helper writes in the device's native byte order, so that is the default.
 *
 * The backlog is kept short. A stall on this side (app start, a GC pause, the
 * first track.play) lets the pipe fill, and from then on the reader consumes
 * exactly as fast as the helper writes, so the extra delay would never drain.
 * Slow clock drift between the loopback mix and the real output can build the
 * same delay up over time. Before each read the waiting bytes are asked for
 * (FileInputStream.available() is an ioctl FIONREAD in libcore, so it is the
 * pipe's fill level) and if far more than one block is waiting the oldest
 * whole frames are dropped, which jumps back to live audio at the cost of one
 * short skip.
 */
class PcmPipeReader(
    private val input: InputStream,
    private val order: ByteOrder = ByteOrder.nativeOrder(),
    /**
     * Never treat less than this many frames of backlog as being behind. The
     * helper writes in bursts (at least 256 frames per write, and the submix
     * hands out periods of about 1024 frames), which for a small processing
     * block is many blocks at once. Counting blocks alone would throw away
     * most of every burst.
     */
    private val minBacklogFrames: Int = 0,
    /**
     * Frames the helper puts into the pipe per write, when known. The pipe then
     * fills in steps of this size however big the processing block is, so the
     * backlog limits follow the step and the time floor instead of the block:
     * with the usual big block, two blocks of backlog is well over a tenth of
     * a second of standing delay.
     */
    private val chunkFrames: Int = 0,
) {
    /** Frames dropped to catch up with live audio, over the life of this reader. */
    @Volatile
    var skippedFrames = 0L
        private set

    /**
     * Frames that were waiting behind the block the last read took, after any
     * catch-up: how far this side is behind the helper. -1 until a read, or
     * when the pipe could not say how much was waiting.
     */
    var backlogFrames = -1
        private set

    /** How many times audio was dropped to catch up. */
    @Volatile
    var skipCount = 0
        private set

    private var bytes = ByteArray(0)
    // Typed views are made once per buffer size, not once per read: this runs
    // on the audio thread, every few milliseconds.
    private var floats: FloatBuffer = FloatBuffer.allocate(0)
    private var shorts: ShortBuffer = ShortBuffer.allocate(0)

    /** Size of the scratch array, for tests. */
    internal val scratchSize: Int get() = bytes.size

    private fun ensure(size: Int) {
        if (bytes.size < size) {
            // Never smaller than ART's large object limit (12 KB). A small array
            // can be moved by the garbage collector, so every read into it goes
            // through a temporary copy in and out; a large one is pinned for
            // free. Low latency blocks (2 to 4 KB) are the ones that gain.
            bytes = ByteArray(maxOf(size, MIN_SCRATCH_BYTES))
            val view = ByteBuffer.wrap(bytes).order(order)
            floats = view.asFloatBuffer()
            shorts = view.asShortBuffer()
        }
    }

    /** Drops old audio if far more than one block is waiting. [frameBytes] is one stereo frame. */
    private fun trimBacklog(blockBytes: Int, frameBytes: Int) {
        val waiting = try { input.available() } catch (e: IOException) { backlogFrames = -1; return }
        var left = backlogToDiscard(
            waiting, blockBytes, frameBytes,
            minBacklogFrames.toLong() * frameBytes,
            chunkFrames.toLong() * frameBytes
        )
        backlogFrames = (maxOf(0, waiting - left - blockBytes)) / frameBytes
        if (left <= 0) return
        val dropped = left
        // Not blocking: the bytes are already in the pipe. The scratch array is
        // at least one block long, so the data goes through in a few reads.
        while (left > 0) {
            val n = input.read(bytes, 0, minOf(left, bytes.size))
            if (n < 0)
                throw EOFException("capture pipe closed while catching up")
            left -= n
        }
        skippedFrames += dropped / frameBytes
        skipCount++
    }

    private fun fill(size: Int) {
        ensure(size)
        var done = 0
        while (done < size) {
            val n = input.read(bytes, done, size - done)
            if (n < 0)
                throw EOFException("capture pipe closed after $done of $size bytes")
            done += n
        }
    }

    /** Fills all of [out] with float samples. Returns the number of samples. */
    fun read(out: FloatArray): Int {
        val size = out.size * Float.SIZE_BYTES
        ensure(size)
        trimBacklog(size, FRAME_CHANNELS * Float.SIZE_BYTES)
        fill(size)
        floats.clear()
        floats.get(out, 0, out.size)
        return out.size
    }

    /** Fills all of [out] with 16-bit samples. Returns the number of samples. */
    fun read(out: ShortArray): Int {
        val size = out.size * Short.SIZE_BYTES
        ensure(size)
        trimBacklog(size, FRAME_CHANNELS * Short.SIZE_BYTES)
        fill(size)
        shorts.clear()
        shorts.get(out, 0, out.size)
        return out.size
    }

    fun close() {
        try { input.close() } catch (_: Exception) {}
    }

    companion object {
        /** The helper records stereo. */
        const val FRAME_CHANNELS = 2

        const val MIN_SCRATCH_BYTES = 16 * 1024

        /**
         * More than this many blocks waiting beyond the one about to be read
         * counts as too far behind. Two blocks is about 20 to 40 ms of
         * jitter room, plenty for a normal scheduling hiccup.
         */
        const val MAX_BACKLOG_BLOCKS = 2

        /**
         * How many bytes to drop, given [available] bytes waiting in the pipe
         * and a read of [blockBytes] about to take its share. Nothing while
         * the backlog (what waits beyond that read) is within the larger of
         * [MAX_BACKLOG_BLOCKS] blocks and [minBacklogBytes]. Past that, enough
         * is dropped to leave the larger of one block and half of
         * [minBacklogBytes], so the catch-up is a rare, single skip rather
         * than a nibble every time drift crosses the line. Always a whole
         * number of frames, so the stereo pairs stay together.
         *
         * With [chunkBytes] (what the helper writes at a time) the block no
         * longer sets either number: the limit is the larger of two chunks and
         * [minBacklogBytes], and what is left is the larger of one chunk and
         * half of [minBacklogBytes]. The time floor stays as it was.
         */
        fun backlogToDiscard(
            available: Int, blockBytes: Int, frameBytes: Int,
            minBacklogBytes: Long = 0, chunkBytes: Long = 0,
        ): Int {
            if (blockBytes <= 0 || frameBytes <= 0) return 0
            val backlog = available.toLong() - blockBytes
            val unit = if (chunkBytes > 0) chunkBytes else blockBytes.toLong()
            val limit = maxOf(MAX_BACKLOG_BLOCKS.toLong() * unit, minBacklogBytes)
            if (backlog <= limit) return 0
            val keep = maxOf(unit, minBacklogBytes / 2)
            val excess = backlog - keep
            return (excess - excess % frameBytes).toInt()
        }
    }
}
