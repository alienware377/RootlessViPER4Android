package me.timschneeberger.rootlessjamesdsp.utils.extensions

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

/**
 * How the big payloads (impulse responses, head sets, text) are cut up for the
 * root module. Kept apart from the effect calls so the bytes can be checked
 * without a device.
 */
internal object EffectPayloads {
    /** Floats per part of an impulse response or head set: 16 KB per call. */
    const val FLOAT_SLICE = 4096

    /** What every module takes: text in zero padded 256-byte parts. */
    const val TEXT_SLICE_LEGACY = 256

    /** For modules that take a part of any length up to this (engine v9). */
    const val TEXT_SLICE_LARGE = 16384

    private val ASCII = Charset.forName("US-ASCII")

    /**
     * Calls [send] once per part of [values], each [FLOAT_SLICE] floats wide
     * and zero padded at the end. The same array is handed over every time and
     * refilled, so [send] must be done with it before it returns (the effect
     * call copies it into the parcel straight away).
     */
    fun forEachFloatSlice(values: FloatArray, send: (ByteArray) -> Unit) {
        val bytes = ByteArray(FLOAT_SLICE * 4)
        val floats = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer()
        var offset = 0
        while (offset < values.size) {
            val n = minOf(FLOAT_SLICE, values.size - offset)
            floats.clear()
            floats.put(values, offset, n)
            // The last part is shorter than the one before it, which left its
            // data behind in the tail.
            if (n < FLOAT_SLICE) java.util.Arrays.fill(bytes, n * 4, bytes.size, 0)
            send(bytes)
            offset += n
        }
    }

    /** The text as the module reads it: one byte per character. */
    fun textBytes(text: String): ByteArray = text.toByteArray(ASCII)

    /**
     * Calls [send] with the text in [TEXT_SLICE_LEGACY]-byte parts, the last
     * one zero padded: the layout every module takes.
     *
     * The text is turned into bytes as a whole and then cut. It used to be cut
     * every 256 characters and each piece turned into bytes on its own, which
     * is the same for the usual one-byte-per-character text, but a character
     * outside the basic plane (an emoji in a script comment) is two chars and
     * one byte: the piece came out short, the padding landed in the middle of
     * the text and the module read it as its end, losing the rest of the
     * script.
     */
    fun forEachLegacyTextSlice(text: String, send: (ByteArray) -> Unit) {
        val bytes = textBytes(text)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + TEXT_SLICE_LEGACY)
            send(bytes.copyOfRange(offset, end).copyOf(TEXT_SLICE_LEGACY))
            offset = end
        }
    }

    /** Calls [send] with consecutive parts of [text], each up to [TEXT_SLICE_LARGE] bytes. */
    fun forEachLargeTextSlice(text: String, send: (ByteArray) -> Unit) {
        val bytes = textBytes(text)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + TEXT_SLICE_LARGE)
            send(bytes.copyOfRange(offset, end))
            offset = end
        }
    }
}
