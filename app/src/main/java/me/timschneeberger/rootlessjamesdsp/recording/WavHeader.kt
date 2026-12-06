package me.timschneeberger.rootlessjamesdsp.recording

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The 44 byte header of the files the recorder writes: plain PCM, stereo,
 * 16 bit. The layout is fixed, so the data chunk always starts at byte 44 and
 * both sizes can be patched in place once the length is known.
 */
object WavHeader {
    const val SIZE = 44
    const val CHANNELS = 2
    const val BITS = 16
    const val BYTES_PER_FRAME = CHANNELS * BITS / 8

    private const val FMT_CHUNK_SIZE = 16
    private const val PCM = 1
    /** Bytes of the header that the RIFF size counts (everything after the size field itself, minus the data). */
    private const val RIFF_OVERHEAD = SIZE - 8L

    /**
     * Longest data chunk whose RIFF size still fits an unsigned 32 bit field,
     * rounded down to whole frames. About 6 hours at 48 kHz.
     */
    const val MAX_DATA_BYTES: Long = (0xFFFFFFFFL - RIFF_OVERHEAD) and (BYTES_PER_FRAME - 1).toLong().inv()

    /** A finished header for [dataBytes] bytes of audio. */
    fun create(sampleRate: Int, dataBytes: Long): ByteArray {
        require(sampleRate > 0) { "sample rate $sampleRate" }
        require(dataBytes in 0..MAX_DATA_BYTES) { "data size $dataBytes" }
        val b = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII))
        b.putInt((RIFF_OVERHEAD + dataBytes).toInt())
        b.put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII))
        b.putInt(FMT_CHUNK_SIZE)
        b.putShort(PCM.toShort())
        b.putShort(CHANNELS.toShort())
        b.putInt(sampleRate)
        b.putInt(sampleRate * BYTES_PER_FRAME)
        b.putShort(BYTES_PER_FRAME.toShort())
        b.putShort(BITS.toShort())
        b.put("data".toByteArray(Charsets.US_ASCII))
        b.putInt(dataBytes.toInt())
        return b.array()
    }

    /** What a file that was cut off mid-recording still holds. */
    class Leftover(val sampleRate: Int, val dataBytes: Long)

    /**
     * Reads the header a recording started with and works out how much audio
     * the file really holds from its length. Returns null when the file is not
     * one of ours, or holds no audio, so the caller can throw it away.
     * A half written last frame is not counted.
     */
    fun inspect(head: ByteArray, fileLength: Long): Leftover? {
        if (head.size < SIZE || fileLength <= SIZE) return null
        val b = ByteBuffer.wrap(head, 0, SIZE).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(at: Int) = String(head, at, 4, Charsets.US_ASCII)
        if (tag(0) != "RIFF" || tag(8) != "WAVE" || tag(12) != "fmt " || tag(36) != "data") return null
        if (b.getInt(16) != FMT_CHUNK_SIZE || b.getShort(20).toInt() != PCM) return null
        if (b.getShort(22).toInt() != CHANNELS || b.getShort(34).toInt() != BITS) return null
        val rate = b.getInt(24)
        if (rate <= 0) return null
        val data = (fileLength - SIZE).coerceAtMost(MAX_DATA_BYTES) and (BYTES_PER_FRAME - 1).toLong().inv()
        if (data <= 0) return null
        return Leftover(rate, data)
    }
}
