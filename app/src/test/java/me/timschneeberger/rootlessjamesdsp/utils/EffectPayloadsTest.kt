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

    private fun largeText(text: String): List<ByteArray> {
        val got = ArrayList<ByteArray>()
        EffectPayloads.forEachLargeTextSlice(text) { got.add(it) }
        return got
    }

    /** The old layout: 256-byte parts, the last one padded with zeros. */
    private fun legacyText(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val parts = Math.ceil(text.length / 256.0).toInt()
        for (i in 0 until parts) {
            val s = text.substring(256 * i, minOf(256 * i + 256, text.length))
            val b = s.toByteArray(Charsets.US_ASCII)
            out.write(b.copyOf(maxOf(256, b.size)))
        }
        return out.toByteArray()
    }

    private fun text(n: Int) = "abcdefghij\n".repeat(n / 11 + 1).take(n)

    @Test
    fun `large text parts hold the same bytes as the 256-byte ones`() {
        for (n in intArrayOf(1, 255, 256, 257, 4000, 16383, 16384, 16385, 20000, 70000)) {
            val t = text(n)
            val big = largeText(t).fold(ByteArray(0)) { a, b -> a + b }
            val old = legacyText(t)
            // Same content; the old layout only adds zeros up to a multiple of 256.
            assertArrayEquals("content of $n chars", t.toByteArray(Charsets.US_ASCII), big)
            assertArrayEquals("content of $n chars", old.copyOf(big.size), big)
            assertTrue("the rest of the old layout is padding", old.drop(big.size).all { it == 0.toByte() })
        }
    }

    @Test
    fun `large text parts are at most 16 KB and only the last may be shorter`() {
        val parts = largeText(text(40000))
        assertEquals(3, parts.size)
        assertEquals(16384, parts[0].size)
        assertEquals(16384, parts[1].size)
        assertEquals(40000 - 2 * 16384, parts[2].size)
    }

    @Test
    fun `empty text sends nothing`() {
        assertTrue(largeText("").isEmpty())
    }

    @Test
    fun `the geometry both layouts announce holds the whole text`() {
        // The module sizes its buffer from the 256-byte geometry in both cases.
        for (n in intArrayOf(1, 256, 257, 20000)) {
            val capacity = Math.ceil(n / 256.0).toInt() * 256
            assertTrue(capacity >= text(n).toByteArray(Charsets.US_ASCII).size)
        }
    }

    private fun legacyParts(text: String): List<ByteArray> {
        val got = ArrayList<ByteArray>()
        EffectPayloads.forEachLegacyTextSlice(text) { got.add(it) }
        return got
    }

    private fun joined(parts: List<ByteArray>) = parts.fold(ByteArray(0)) { a, b -> a + b }

    private val emoji = String(Character.toChars(0x1F600))

    @Test
    fun `256-byte parts are the old ones for text with one byte per character`() {
        for (n in intArrayOf(1, 255, 256, 257, 512, 4000, 20000)) {
            val t = text(n)
            val got = legacyParts(t)
            assertTrue(got.all { it.size == 256 })
            assertArrayEquals("$n chars", legacyText(t), joined(got))
        }
        assertTrue(legacyParts("").isEmpty())
    }

    // Intended difference from the old layout. A character outside the basic
    // plane is two chars but one byte. Cut every 256 chars and encoded piece
    // by piece, the piece came out short and its padding sat in the middle of
    // the text, where the module reads it as the end: the rest of a script
    // after an emoji in a comment was lost. Encoding the whole text first
    // keeps every byte in place, in both layouts.
    @Test
    fun `an emoji does not put padding inside the text`() {
        val t = "desc: x\n// $emoji happy\n@init\ng=0.5;\n@sample\nspl0=spl0*g;\n"
        val want = t.toByteArray(Charsets.US_ASCII)
        assertEquals("one byte for the emoji", t.length - 1, want.size)
        val small = joined(legacyParts(t))
        assertArrayEquals(want, joined(largeText(t)))
        assertArrayEquals(want, small.copyOf(want.size))
        assertTrue(small.drop(want.size).all { it == 0.toByte() })
    }

    @Test
    fun `an emoji in a long text keeps the bytes after it in both layouts`() {
        val t = text(300) + emoji + text(900)
        val want = t.toByteArray(Charsets.US_ASCII)
        assertArrayEquals(want, joined(legacyParts(t)).copyOf(want.size))
        assertArrayEquals(want, joined(largeText(t)))
        // The geometry announced from the char count still holds all of it.
        assertTrue(Math.ceil(t.length / 256.0).toInt() * 256 >= want.size)
    }

    @Test
    fun `the old layout lost the text after an emoji`() {
        // What this fixes, kept as a reference: the old cut-then-encode layout
        // has a zero byte inside the text.
        val t = text(100) + emoji + text(300)
        val old = legacyText(t)
        assertTrue(old.take(t.toByteArray(Charsets.US_ASCII).size).any { it == 0.toByte() })
    }
}
