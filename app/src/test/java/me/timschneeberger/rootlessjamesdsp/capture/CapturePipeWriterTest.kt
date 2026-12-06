package me.timschneeberger.rootlessjamesdsp.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

class CapturePipeWriterTest {
    /**
     * A pipe with [room] bytes free that a test refills by hand. Waiting for
     * room moves the clock, as the real wait does.
     */
    private class FakePipe(var room: Int, private val clock: Clock) : PipeEnd {
        val received = ByteArrayOutputStream()
        var writes = 0
        var waits = 0
        var gone = false
        var refill: ((FakePipe) -> Unit)? = null

        override fun write(buffer: ByteBuffer): Int {
            if (gone) throw IOException("reader went away")
            val n = minOf(room, buffer.remaining())
            if (n == 0) return 0
            val chunk = ByteArray(n)
            buffer.get(chunk)
            received.write(chunk)
            room -= n
            writes++
            return n
        }

        override fun awaitWritable(timeoutMs: Int): Boolean {
            if (gone) throw IOException("reader went away")
            waits++
            if (room > 0) return true
            clock.now += timeoutMs
            refill?.invoke(this)
            return room > 0
        }
    }

    private class Clock { var now = 0L }

    private val clock = Clock()

    private fun data(n: Int) = ByteArray(n) { (it * 31).toByte() }

    private fun writer(pipe: FakePipe, nonBlocking: Boolean, stall: Long = 1500, keep: () -> Boolean = { true }) =
        CapturePipeWriter(pipe, stall, nonBlocking, keep) { clock.now }

    @Test
    fun `a block goes into a pipe with room in one write and no wait`() {
        val pipe = FakePipe(262144, clock)
        val bytes = data(16384)
        assertTrue(writer(pipe, nonBlocking = true).writeAll(ByteBuffer.wrap(bytes)))
        assertEquals(1, pipe.writes)
        assertEquals(0, pipe.waits)
        assertArrayEquals(bytes, pipe.received.toByteArray())
    }

    @Test
    fun `a blocking pipe is still written in pieces of at most 4 KB after a wait`() {
        val pipe = FakePipe(262144, clock)
        val sizes = ArrayList<Int>()
        val counting = object : PipeEnd by pipe {
            override fun write(buffer: ByteBuffer): Int {
                sizes.add(buffer.remaining())
                return pipe.write(buffer)
            }
        }
        val bytes = data(10000)
        assertTrue(CapturePipeWriter(counting, 1500, false, { true }) { clock.now }.writeAll(ByteBuffer.wrap(bytes)))
        assertEquals(listOf(4096, 4096, 1808), sizes)
        assertEquals(3, pipe.waits)
        assertArrayEquals(bytes, pipe.received.toByteArray())
    }

    @Test
    fun `a pipe that takes only part of a block gets the rest when there is room again`() {
        val pipe = FakePipe(3000, clock)
        pipe.refill = { it.room = 3000 }
        val bytes = data(10000)
        assertTrue(writer(pipe, nonBlocking = true).writeAll(ByteBuffer.wrap(bytes)))
        assertArrayEquals(bytes, pipe.received.toByteArray())
        assertEquals(4, pipe.writes)
    }

    @Test
    fun `a pipe that stays full ends the capture after the stall timeout`() {
        val pipe = FakePipe(0, clock)
        val ok = writer(pipe, nonBlocking = true, stall = 1500).writeAll(ByteBuffer.wrap(data(4000)))
        assertFalse(ok)
        // measured from the first wait that ran out, 50 ms in
        assertTrue("elapsed ${clock.now}", clock.now in 1500L..1600L)
        assertEquals(0, pipe.received.size())
    }

    @Test
    fun `the stall also ends a blocking pipe`() {
        val pipe = FakePipe(0, clock)
        assertFalse(writer(pipe, nonBlocking = false, stall = 500).writeAll(ByteBuffer.wrap(data(4000))))
        assertTrue("elapsed ${clock.now}", clock.now in 500L..600L)
    }

    @Test
    fun `a reader that frees a little now and then is not a stall`() {
        val pipe = FakePipe(0, clock)
        var waitsSinceFree = 0
        // 100 bytes of room every 800 ms: slow, but never stuck for 1500 ms
        pipe.refill = {
            if (++waitsSinceFree == 16) { waitsSinceFree = 0; it.room = 100 }
        }
        val bytes = data(500)
        assertTrue(writer(pipe, nonBlocking = true, stall = 1500).writeAll(ByteBuffer.wrap(bytes)))
        assertArrayEquals(bytes, pipe.received.toByteArray())
    }

    @Test
    fun `it stops at once when told to`() {
        val pipe = FakePipe(1000, clock)
        assertFalse(writer(pipe, nonBlocking = true, keep = { false }).writeAll(ByteBuffer.wrap(data(100))))
        assertEquals(0, pipe.writes)
    }

    @Test
    fun `it stops between writes when told to`() {
        val pipe = FakePipe(3000, clock)
        var calls = 0
        val ok = writer(pipe, nonBlocking = true, keep = { ++calls < 2 }).writeAll(ByteBuffer.wrap(data(10000)))
        assertFalse(ok)
        assertEquals(1, pipe.writes)
    }

    @Test
    fun `a reader that went away is an error, not a stall`() {
        for (nonBlocking in listOf(true, false)) {
            val pipe = FakePipe(1000, clock)
            pipe.gone = true
            var threw = false
            try { writer(pipe, nonBlocking).writeAll(ByteBuffer.wrap(data(100))) }
            catch (e: IOException) { threw = true }
            assertTrue("nonBlocking $nonBlocking", threw)
        }
    }
}
