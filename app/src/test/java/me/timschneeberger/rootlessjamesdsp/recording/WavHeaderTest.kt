package me.timschneeberger.rootlessjamesdsp.recording

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavHeaderTest {
    private fun le(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun `header describes stereo 16 bit pcm at the given rate`() {
        val h = WavHeader.create(48_000, 192_000)
        assertEquals(WavHeader.SIZE, h.size)
        assertEquals("RIFF", String(h, 0, 4))
        assertEquals("WAVE", String(h, 8, 4))
        assertEquals("fmt ", String(h, 12, 4))
        assertEquals("data", String(h, 36, 4))
        val b = le(h)
        assertEquals(16, b.getInt(16))
        assertEquals(1, b.getShort(20).toInt())
        assertEquals(2, b.getShort(22).toInt())
        assertEquals(48_000, b.getInt(24))
        assertEquals(192_000, b.getInt(28))
        assertEquals(4, b.getShort(32).toInt())
        assertEquals(16, b.getShort(34).toInt())
    }

    @Test
    fun `both sizes follow the audio length`() {
        val b = le(WavHeader.create(44_100, 1_000))
        assertEquals(36 + 1_000, b.getInt(4))
        assertEquals(1_000, b.getInt(40))
        val empty = le(WavHeader.create(44_100, 0))
        assertEquals(36, empty.getInt(4))
        assertEquals(0, empty.getInt(40))
    }

    @Test
    fun `the largest file still fits the unsigned size fields`() {
        val max = WavHeader.MAX_DATA_BYTES
        assertEquals(0L, max % WavHeader.BYTES_PER_FRAME)
        val b = le(WavHeader.create(48_000, max))
        // Read back as unsigned: the sum must not wrap past 4 GiB.
        assertEquals(max + 36, b.getInt(4).toLong() and 0xFFFFFFFFL)
        assertEquals(max, b.getInt(40).toLong() and 0xFFFFFFFFL)
        assertEquals(true, max + 36 <= 0xFFFFFFFFL)
        assertEquals(true, max + 36 + WavHeader.BYTES_PER_FRAME > 0xFFFFFFFFL)
    }

    @Test
    fun `sizes beyond the limit are refused`() {
        assertThrows(IllegalArgumentException::class.java) { WavHeader.create(48_000, WavHeader.MAX_DATA_BYTES + 1) }
        assertThrows(IllegalArgumentException::class.java) { WavHeader.create(48_000, -1) }
        assertThrows(IllegalArgumentException::class.java) { WavHeader.create(0, 0) }
    }

    @Test
    fun `a cut off recording is measured from the file length`() {
        // The placeholder header has zero sizes; the file has 1003 bytes of audio after it.
        val head = WavHeader.create(44_100, 0)
        val left = WavHeader.inspect(head, WavHeader.SIZE + 1_003L)
        assertNotNull(left)
        assertEquals(44_100, left!!.sampleRate)
        // The partial last frame (3 bytes) is not counted.
        assertEquals(1_000L, left.dataBytes)
    }

    @Test
    fun `a file with no audio, or not ours, is not kept`() {
        val head = WavHeader.create(48_000, 0)
        assertNull(WavHeader.inspect(head, WavHeader.SIZE.toLong()))
        assertNull(WavHeader.inspect(head, 0))
        assertNull(WavHeader.inspect(head, WavHeader.SIZE + 3L))

        val wrongTag = head.copyOf().also { it[0] = 'X'.code.toByte() }
        assertNull(WavHeader.inspect(wrongTag, 10_000))
        val mono = head.copyOf().also { it[22] = 1 }
        assertNull(WavHeader.inspect(mono, 10_000))
        assertNull(WavHeader.inspect(ByteArray(10), 10_000))
    }

    @Test
    fun `repairing a header gives the same bytes as writing it right`() {
        val placeholder = WavHeader.create(48_000, 0)
        val left = WavHeader.inspect(placeholder, WavHeader.SIZE + 4_000L)!!
        assertArrayEquals(WavHeader.create(48_000, 4_000), WavHeader.create(left.sampleRate, left.dataBytes))
    }

    @Test
    fun `file names carry the time and no colons`() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        // 2026-12-06 14:03:22 UTC
        assertEquals("ViPER4Android 2026-12-06 14-03-22.wav", RecordingFileName.forTime(1_796_565_802_000L, utc))
    }
}
