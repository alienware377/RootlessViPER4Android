package me.timschneeberger.rootlessjamesdsp.recording

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.locks.LockSupport

/**
 * Writes what the audio thread offers into a WAV file on a thread of its own.
 *
 * The audio thread only calls [offerFloat] or [offerShort], which copy into a
 * preallocated ring and return at once. The writer thread drains the ring in
 * the background, patches the header sizes when it is done and closes the
 * channel. It ends on its own when the file reaches [maxDataBytes] or the disk
 * fails; [onEnded] says so, and is not called for an ordinary [finish].
 */
class WavRecorder(
    private val channel: FileChannel,
    val sampleRate: Int,
    ringFrames: Int = sampleRate * 2,
    private val maxDataBytes: Long = WavHeader.MAX_DATA_BYTES,
    private val onEnded: ((WavRecorder, Summary) -> Unit)? = null,
) {
    enum class End { STOPPED, SIZE_LIMIT, WRITE_ERROR }

    class Summary(val frames: Long, val droppedFrames: Long, val end: End) {
        fun seconds(sampleRate: Int) = frames.toDouble() / sampleRate
    }

    private val ring = SampleRing(ringFrames * WavHeader.CHANNELS)
    private val dither = Dither16()
    private val thread = Thread({ writeLoop() }, "processed-recording-writer").apply { isDaemon = true }

    @Volatile private var accepting = false
    @Volatile private var stopRequested = false
    @Volatile private var summary: Summary? = null

    // The writer is only woken once a chunk is waiting (it also looks every
    // PARK_NANOS), so it does one write per chunk instead of one per audio
    // block. Cleared by the writer each time it comes round.
    private val wakeAt = minOf(CHUNK_SAMPLES, ring.capacity / 2).coerceAtLeast(1)
    @Volatile private var wakeSent = false
    /** How often the audio thread woke the writer, for tests. */
    @Volatile internal var wakes = 0
        private set

    /** True from [start] until the writer has ended. */
    val isRunning: Boolean get() = accepting

    /** Writes the placeholder header and starts the writer. Throws if the file cannot be written. */
    @Throws(IOException::class)
    fun start() {
        writeFully(ByteBuffer.wrap(WavHeader.create(sampleRate, 0)), 0)
        accepting = true
        thread.start()
    }

    /** Audio thread: takes a buffer of interleaved stereo float samples. */
    fun offerFloat(buf: FloatArray, len: Int, off: Int = 0) {
        if (!accepting) return
        if (ring.offer(buf, off, len, dither)) wakeWriter()
    }

    /** Audio thread: takes a buffer of interleaved stereo 16 bit samples. */
    fun offerShort(buf: ShortArray, len: Int, off: Int = 0) {
        if (!accepting) return
        if (ring.offer(buf, off, len)) wakeWriter()
    }

    /** Audio thread: wakes the writer once a chunk has collected, and only once until it has looked. */
    private fun wakeWriter() {
        if (wakeSent || ring.available < wakeAt) return
        wakeSent = true
        wakes++
        LockSupport.unpark(thread)
    }

    /**
     * Stops taking audio, lets the writer drain what is queued and close the
     * file. Returns null if the writer did not finish within [timeoutMs]
     * (a stuck disk); it keeps trying in the background.
     */
    fun finish(timeoutMs: Long = 5_000): Summary? {
        accepting = false
        stopRequested = true
        LockSupport.unpark(thread)
        try { thread.join(timeoutMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        return summary
    }

    private fun writeLoop() {
        val scratch = ShortArray(CHUNK_SAMPLES)
        // Direct, so the channel writes it without a copy of its own
        val bytes = ByteBuffer.allocateDirect(CHUNK_SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
        val shorts = bytes.asShortBuffer()
        var dataBytes = 0L
        var end = End.STOPPED
        try {
            while (true) {
                // Before looking at the ring: a block that arrives after this
                // point wakes the writer again
                wakeSent = false
                // Read the flag first: anything queued before it was set is still drained.
                val stopping = stopRequested
                var n = ring.poll(scratch, 0, scratch.size)
                if (n > 0) {
                    var chunk = n * 2L
                    if (dataBytes + chunk > maxDataBytes) {
                        chunk = (maxDataBytes - dataBytes) and (WavHeader.BYTES_PER_FRAME - 1).toLong().inv()
                        n = (chunk / 2).toInt()
                        end = End.SIZE_LIMIT
                    }
                    if (n > 0) {
                        shorts.clear()
                        shorts.put(scratch, 0, n)
                        bytes.clear()
                        bytes.limit(n * 2)
                        writeFully(bytes, WavHeader.SIZE + dataBytes)
                        dataBytes += n * 2L
                    }
                    if (end == End.SIZE_LIMIT) break
                    // Another chunk is ready, or the last of it is being drained
                    if (stopping || ring.available >= wakeAt) continue
                } else if (stopping) break
                LockSupport.parkNanos(this, PARK_NANOS)
            }
        } catch (e: IOException) {
            end = End.WRITE_ERROR
        }

        accepting = false
        try {
            writeFully(ByteBuffer.wrap(WavHeader.create(sampleRate, dataBytes)), 0)
            channel.force(false)
        } catch (e: IOException) {
            // Without a correct header the file is repaired from its length at the next start.
            if (end == End.STOPPED) end = End.WRITE_ERROR
        }
        try { channel.close() } catch (_: IOException) {}

        val result = Summary(dataBytes / WavHeader.BYTES_PER_FRAME, ring.droppedSamples / WavHeader.CHANNELS, end)
        summary = result
        if (end != End.STOPPED) onEnded?.invoke(this, result)
    }

    private fun writeFully(buf: ByteBuffer, position: Long) {
        var at = position
        while (buf.hasRemaining()) at += channel.write(buf, at)
    }

    private companion object {
        /** About 85 ms of stereo audio at 48 kHz per disk write. */
        const val CHUNK_SAMPLES = 8192
        /** The writer looks at the ring at least this often, so a quiet stream still reaches the disk. */
        const val PARK_NANOS = 100_000_000L
    }
}
