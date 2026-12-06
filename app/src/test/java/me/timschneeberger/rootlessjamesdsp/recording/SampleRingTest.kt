package me.timschneeberger.rootlessjamesdsp.recording

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SampleRingTest {
    private fun shorts(from: Int, count: Int) = ShortArray(count) { (from + it).toShort() }

    private fun SampleRing.drain(max: Int = 1000): ShortArray {
        val out = ShortArray(max)
        return out.copyOf(poll(out, 0, max))
    }

    @Test
    fun `samples come out in the order they went in`() {
        val ring = SampleRing(16)
        assertTrue(ring.offer(shorts(1, 6), 0, 6))
        assertTrue(ring.offer(shorts(7, 4), 0, 4))
        assertEquals(10, ring.available)
        assertArrayEquals(shorts(1, 10), ring.drain())
        assertEquals(0, ring.available)
        assertEquals(0L, ring.droppedSamples)
    }

    @Test
    fun `a full ring drops the whole chunk and counts it`() {
        val ring = SampleRing(8)
        assertTrue(ring.offer(shorts(1, 6), 0, 6))
        // Four more would not fit in the two free slots.
        assertFalse(ring.offer(shorts(100, 4), 0, 4))
        assertEquals(4L, ring.droppedSamples)
        // What was already queued is untouched, and the two free slots still work.
        assertTrue(ring.offer(shorts(50, 2), 0, 2))
        assertArrayEquals(shortArrayOf(1, 2, 3, 4, 5, 6, 50, 51), ring.drain())
    }

    @Test
    fun `a chunk exactly as big as the free space fits`() {
        val ring = SampleRing(8)
        assertTrue(ring.offer(shorts(1, 8), 0, 8))
        assertEquals(8, ring.available)
        assertFalse(ring.offer(shorts(9, 2), 0, 2))
        assertEquals(2L, ring.droppedSamples)
        assertArrayEquals(shorts(1, 8), ring.drain())
    }

    @Test
    fun `a chunk larger than the ring is dropped`() {
        val ring = SampleRing(8)
        assertFalse(ring.offer(shorts(1, 10), 0, 10))
        assertEquals(10L, ring.droppedSamples)
        assertEquals(0, ring.available)
    }

    @Test
    fun `data wraps around the end of the storage`() {
        val ring = SampleRing(8)
        // Move the read and write positions to the middle first.
        assertTrue(ring.offer(shorts(0, 6), 0, 6))
        assertEquals(6, ring.drain().size)
        // This one spans the end: slots 6, 7, 0, 1, 2, 3.
        assertTrue(ring.offer(shorts(10, 6), 0, 6))
        assertArrayEquals(shorts(10, 6), ring.drain())
        // And again, with the ring filled right to the brim across the seam.
        assertTrue(ring.offer(shorts(20, 8), 0, 8))
        assertFalse(ring.offer(shorts(30, 2), 0, 2))
        assertArrayEquals(shorts(20, 8), ring.drain())
        assertEquals(2L, ring.droppedSamples)
    }

    @Test
    fun `reading in small pieces keeps the order across the seam`() {
        val ring = SampleRing(8)
        var next = 0
        val seen = ArrayList<Int>()
        val out = ShortArray(3)
        repeat(50) {
            if (ring.offer(shorts(next, 4), 0, 4)) next += 4
            val n = ring.poll(out, 0, 3)
            for (i in 0 until n) seen.add(out[i].toInt())
        }
        while (true) {
            val n = ring.poll(out, 0, 3)
            if (n == 0) break
            for (i in 0 until n) seen.add(out[i].toInt())
        }
        assertEquals((0 until next).toList(), seen)
    }

    @Test
    fun `an odd length never splits a stereo frame`() {
        val ring = SampleRing(16)
        assertTrue(ring.offer(shorts(1, 5), 0, 5))
        assertEquals(4, ring.available)
    }

    @Test
    fun `an offset into the source buffer is honoured`() {
        val ring = SampleRing(16)
        assertTrue(ring.offer(shorts(0, 10), 4, 4))
        assertArrayEquals(shorts(4, 4), ring.drain())
    }

    @Test
    fun `floats are converted on the way in`() {
        val ring = SampleRing(8)
        val dither = Dither16()
        assertTrue(ring.offer(floatArrayOf(0f, 0.5f, -0.5f, 2f, -2f, 1f), 0, 6, dither))
        val out = ring.drain()
        assertEquals(6, out.size)
        assertEquals(0, out[0].toInt())
        // Half scale lands within a step of 16384 whatever the dither does.
        assertEquals(16384.0, out[1].toDouble(), 1.0)
        assertEquals(-16384.0, out[2].toDouble(), 1.0)
        // Past full scale is clamped, not wrapped.
        assertEquals(32767, out[3].toInt())
        assertEquals(-32768, out[4].toInt())
        assertEquals(32767, out[5].toInt())
    }

    @Test
    fun `random sizes and offsets match a plain queue`() {
        val rnd = java.util.Random(7)
        val ring = SampleRing(64)
        val model = ArrayDeque<Short>()
        var next = 0
        repeat(20_000) {
            if (rnd.nextBoolean()) {
                val len = rnd.nextInt(40)
                val off = rnd.nextInt(10)
                val src = ShortArray(off + len) { (next + it).toShort() }
                val kept = ring.offer(src, off, len)
                val n = len and 1.inv()
                if (kept) {
                    for (i in 0 until n) model.addLast(src[off + i])
                    next += off + len
                } else {
                    assertTrue(n == 0 || n > 64 - model.size)
                }
            } else {
                val max = rnd.nextInt(30)
                val off = rnd.nextInt(5)
                val dst = ShortArray(off + max) { -1 }
                val got = ring.poll(dst, off, max)
                assertEquals(minOf(max, model.size), got)
                for (i in 0 until got) assertEquals(model.removeFirst(), dst[off + i])
                for (i in 0 until off) assertEquals(-1, dst[i].toInt())
                for (i in off + got until dst.size) assertEquals(-1, dst[i].toInt())
            }
            assertEquals(model.size, ring.available)
        }
    }

    @Test
    fun `two threads see every sample once and in order`() {
        val ring = SampleRing(64)
        val total = 20_000
        val got = ArrayList<Int>(total)
        val producer = Thread {
            var next = 0
            while (next < total) {
                if (ring.offer(shorts(next and 0x7FFF, 2), 0, 2)) next += 2 else Thread.yield()
            }
        }
        producer.start()
        val out = ShortArray(16)
        while (got.size < total) {
            val n = ring.poll(out, 0, out.size)
            for (i in 0 until n) got.add(out[i].toInt())
            if (n == 0) Thread.yield()
        }
        producer.join()
        // Pairs are (v, v + 1) with v counting up by two.
        for (i in 0 until total step 2) {
            assertEquals((i and 0x7FFF), got[i])
            assertEquals(((i and 0x7FFF) + 1) and 0xFFFF, got[i + 1] and 0xFFFF)
        }
    }
}

class Dither16Test {
    @Test
    fun `silence stays silent`() {
        val d = Dither16()
        repeat(1000) { assertEquals(0, d.toShort(0f).toInt()) }
    }

    @Test
    fun `dither is no more than a step either way and averages out`() {
        val d = Dither16()
        // 0.25 of a step: plain rounding would give 0 every time.
        val x = 0.25f / 32768f
        var sum = 0.0
        val n = 200_000
        for (i in 0 until n) {
            val q = d.toShort(x).toInt()
            assertTrue("q=$q", q in -1..1)
            sum += q
        }
        assertEquals(0.25, sum / n, 0.01)
    }

    @Test
    fun `full scale and beyond clamp`() {
        val d = Dither16()
        repeat(100) {
            assertEquals(32767, d.toShort(1f).toInt())
            assertEquals(32767, d.toShort(10f).toInt())
            // Dither can move -1.0 up by a step, never past either end.
            assertTrue(d.toShort(-1f).toInt() in -32768..-32767)
            assertEquals(-32768, d.toShort(-10f).toInt())
        }
    }

    @Test
    fun `not a number becomes silence rather than noise`() {
        assertEquals(0, Dither16().toShort(Float.NaN).toInt())
    }
}
