package me.timschneeberger.rootlessjamesdsp.recording

/**
 * Hands 16 bit samples from the audio thread to the thread that writes the
 * file. One producer, one consumer, no locks and no allocation, so the audio
 * thread never waits for the disk. When the writer falls behind and the ring
 * is full the whole chunk is dropped and counted rather than blocking.
 *
 * Chunks are kept to whole stereo frames so a drop never splits a frame.
 */
class SampleRing(val capacity: Int) {
    init { require(capacity >= 2 && capacity % 2 == 0) { "capacity $capacity" } }

    private val data = ShortArray(capacity)

    /** Total samples ever written / read. Only wrapped by the Long, so they never reset. */
    @Volatile private var head = 0L
    @Volatile private var tail = 0L
    @Volatile private var dropped = 0L

    /** Samples dropped because the ring was full. */
    val droppedSamples: Long get() = dropped

    val available: Int get() = (head - tail).toInt()

    /** Producer: copies [len] samples, or drops them all. Returns whether they were kept. */
    fun offer(src: ShortArray, off: Int, len: Int): Boolean {
        val n = len and 1.inv()
        if (!reserve(n, len)) return false
        val pos = (head % capacity).toInt()
        val first = minOf(n, capacity - pos)
        System.arraycopy(src, off, data, pos, first)
        if (n > first) System.arraycopy(src, off + first, data, 0, n - first)
        head += n
        return true
    }

    /** Producer: converts float samples on the way in. */
    fun offer(src: FloatArray, off: Int, len: Int, quantizer: Dither16): Boolean {
        val n = len and 1.inv()
        if (!reserve(n, len)) return false
        var pos = (head % capacity).toInt()
        for (i in 0 until n) {
            data[pos] = quantizer.toShort(src[off + i])
            if (++pos == capacity) pos = 0
        }
        head += n
        return true
    }

    /** Consumer: moves up to [max] samples out, returns how many. */
    fun poll(dst: ShortArray, off: Int, max: Int): Int {
        val n = minOf(max, available)
        if (n <= 0) return 0
        val pos = (tail % capacity).toInt()
        val first = minOf(n, capacity - pos)
        System.arraycopy(data, pos, dst, off, first)
        if (n > first) System.arraycopy(data, 0, dst, off + first, n - first)
        tail += n
        return n
    }

    private fun reserve(n: Int, offered: Int): Boolean {
        if (n <= 0) return false
        if (n > capacity - (head - tail)) {
            dropped += offered
            return false
        }
        return true
    }
}

/**
 * Float to 16 bit with triangular dither, so quiet passages and fade tails do
 * not turn into rounding distortion. Exact zeros stay exact zeros, so silence
 * does not become hiss. Anything past full scale is clamped. Used from one
 * thread only.
 */
class Dither16(seed: Int = 0x2545F491) {
    private var state = if (seed == 0) 1 else seed

    private fun next(): Int {
        var x = state
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        state = x
        return x
    }

    fun toShort(x: Float): Short {
        if (x == 0f) return 0
        // Two uniform draws in [0, 1) subtract to a triangle spanning +-1 step.
        val noise = ((next() ushr 8) - (next() ushr 8)) * (1f / (1 shl 24))
        val q = Math.round(x * 32768f + noise)
        return (if (q > 32767) 32767 else if (q < -32768) -32768 else q).toShort()
    }
}
