package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.utils.extensions.EffectPayloads
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EffectPayloadsTest {
    /** What the upload sent before: a padded copy of the whole response, cut into parts. */
    private fun referenceFloatParts(ir: FloatArray): List<ByteArray> {
        val parts = Math.ceil(ir.size.toDouble() / 4096).toInt()
        val padded = FloatArray(parts * 4096)
        System.arraycopy(ir, 0, padded, 0, ir.size)
        return (0 until parts).map { i ->
            val send = FloatArray(4096)
            System.arraycopy(padded, 4096 * i, send, 0, 4096)
            val bytes = ByteArray(send.size * 4)
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
            for (f in send) b.putFloat(f)
            bytes
        }
    }

    private fun parts(ir: FloatArray): List<ByteArray> {
        val got = ArrayList<ByteArray>()
        // The buffer is reused, so each part has to be copied as it arrives.
        EffectPayloads.forEachFloatSlice(ir) { got.add(it.copyOf()) }
        return got
    }

    private fun signal(n: Int) = FloatArray(n) { (it % 977) * 0.001f - 0.4f + it * 1e-6f }

    @Test
    fun `impulse response parts are the bytes the old copy made`() {
        for (n in intArrayOf(1, 2, 4095, 4096, 4097, 8191, 8192, 8193, 192000)) {
            val ir = signal(n)
            val want = referenceFloatParts(ir)
            val got = parts(ir)
            assertEquals("part count for $n floats", want.size, got.size)
            for (i in want.indices) assertArrayEquals("part $i of $n floats", want[i], got[i])
        }
    }

    @Test
    fun `an empty response sends nothing`() {
        assertTrue(parts(FloatArray(0)).isEmpty())
    }

    @Test
    fun `the short last part is padded with zeros, not with the part before it`() {
        val ir = FloatArray(4096 + 3) { 7f }
        val last = parts(ir).last()
        val f = ByteBuffer.wrap(last).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until 3) assertEquals(7f, f.get(i), 0f)
        for (i in 3 until 4096) assertEquals("float $i", 0f, f.get(i), 0f)
    }

    @Test
    fun `special float values keep their bits`() {
        val odd = floatArrayOf(Float.NaN, -0f, Float.POSITIVE_INFINITY, java.lang.Float.intBitsToFloat(0x7fc01234), 1e-45f)
        val got = parts(odd).single()
        val want = referenceFloatParts(odd).single()
        assertArrayEquals(want, got)
    }
}
