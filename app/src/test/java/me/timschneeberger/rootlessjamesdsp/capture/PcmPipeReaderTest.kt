package me.timschneeberger.rootlessjamesdsp.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmPipeReaderTest {

    /** Hands out at most [chunk] bytes per read, like a pipe that is only partly filled. */
    private class Trickle(bytes: ByteArray, private val chunk: Int) : InputStream() {
        private val inner = ByteArrayInputStream(bytes)
        var closed = false
        override fun read(): Int = inner.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, minOf(len, chunk))
        override fun close() { closed = true }
    }

    /** Like a pipe: reports how many bytes are waiting. */
    private class Waiting(bytes: ByteArray) : InputStream() {
        private val inner = ByteArrayInputStream(bytes)
        override fun read(): Int = inner.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
        override fun available(): Int = inner.available()
    }

    private fun floats(vararg v: Float, order: ByteOrder = ByteOrder.LITTLE_ENDIAN): ByteArray {
        val b = ByteBuffer.allocate(v.size * 4).order(order)
        v.forEach { b.putFloat(it) }
        return b.array()
    }

    private fun shorts(vararg v: Short, order: ByteOrder = ByteOrder.LITTLE_ENDIAN): ByteArray {
        val b = ByteBuffer.allocate(v.size * 2).order(order)
        v.forEach { b.putShort(it) }
        return b.array()
    }

    @Test
    fun `float samples survive reads that split them`() {
        val samples = floatArrayOf(0f, 0.5f, -0.25f, 1f, -1f, 0.125f)
        for (chunk in listOf(1, 3, 5, 7, 100)) {
            val reader = PcmPipeReader(Trickle(floats(*samples), chunk), ByteOrder.LITTLE_ENDIAN)
            val out = FloatArray(samples.size)
            assertEquals(samples.size, reader.read(out))
            assertArrayEquals("chunk $chunk", samples, out, 0f)
        }
    }

    @Test
    fun `16-bit samples survive reads that split them`() {
        val samples = shortArrayOf(0, 1, -1, Short.MAX_VALUE, Short.MIN_VALUE, 1234)
        for (chunk in listOf(1, 3, 100)) {
            val reader = PcmPipeReader(Trickle(shorts(*samples), chunk), ByteOrder.LITTLE_ENDIAN)
            val out = ShortArray(samples.size)
            assertEquals(samples.size, reader.read(out))
            assertArrayEquals("chunk $chunk", samples, out)
        }
    }

    @Test
    fun `consecutive buffers continue where the last one stopped`() {
        val reader = PcmPipeReader(Trickle(floats(1f, 2f, 3f, 4f, 5f, 6f), 5), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(2)
        reader.read(out); assertArrayEquals(floatArrayOf(1f, 2f), out, 0f)
        reader.read(out); assertArrayEquals(floatArrayOf(3f, 4f), out, 0f)
        reader.read(out); assertArrayEquals(floatArrayOf(5f, 6f), out, 0f)
    }

    @Test
    fun `the byte order is honoured`() {
        val reader = PcmPipeReader(Trickle(floats(0.75f, order = ByteOrder.BIG_ENDIAN), 2), ByteOrder.BIG_ENDIAN)
        val out = FloatArray(1)
        reader.read(out)
        assertEquals(0.75f, out[0], 0f)
    }

    @Test
    fun `the default order is the device's own`() {
        val native = ByteOrder.nativeOrder()
        val reader = PcmPipeReader(Trickle(shorts(4321, order = native), 1))
        val out = ShortArray(1)
        reader.read(out)
        assertEquals(4321.toShort(), out[0])
    }

    @Test
    fun `a pipe closed mid-buffer ends the capture`() {
        val reader = PcmPipeReader(Trickle(floats(1f, 2f, 3f).copyOf(10), 4), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(3)
        var threw = false
        try { reader.read(out) } catch (e: EOFException) { threw = true }
        assertTrue(threw)
    }

    @Test
    fun `a pipe closed between buffers ends the capture`() {
        val reader = PcmPipeReader(Trickle(floats(1f, 2f), 64), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(2)
        reader.read(out)
        var threw = false
        try { reader.read(out) } catch (e: EOFException) { threw = true }
        assertTrue(threw)
    }

    @Test
    fun `switching buffer sizes keeps working`() {
        val reader = PcmPipeReader(Trickle(shorts(1, 2, 3, 4, 5, 6, 7), 3), ByteOrder.LITTLE_ENDIAN)
        val small = ShortArray(2)
        val big = ShortArray(5)
        reader.read(small); assertArrayEquals(shortArrayOf(1, 2), small)
        reader.read(big); assertArrayEquals(shortArrayOf(3, 4, 5, 6, 7), big)
    }

    @Test
    fun `close closes the stream`() {
        val stream = Trickle(ByteArray(0), 1)
        PcmPipeReader(stream).close()
        assertTrue(stream.closed)
    }

    // --- catching up with live audio ---

    private val block = 800 // bytes in one read, 100 stereo float frames

    @Test
    fun `nothing is dropped up to two blocks of backlog`() {
        for (frame in listOf(4, 8)) {
            assertEquals(0, PcmPipeReader.backlogToDiscard(block, block, frame))
            assertEquals(0, PcmPipeReader.backlogToDiscard(block + block, block, frame))
            assertEquals(0, PcmPipeReader.backlogToDiscard(block + 2 * block, block, frame))
            assertEquals(0, PcmPipeReader.backlogToDiscard(0, block, frame))
        }
    }

    @Test
    fun `past two blocks of backlog it drops down to one block`() {
        // 5 blocks waiting: one is read, 4 are backlog, 3 of them go
        assertEquals(3 * block, PcmPipeReader.backlogToDiscard(5 * block, block, 8))
        assertEquals(3 * block, PcmPipeReader.backlogToDiscard(5 * block, block, 4))
        // a full 256 KB pipe
        val dropped = PcmPipeReader.backlogToDiscard(262144, block, 8)
        assertEquals(262144 - 2 * block, dropped)
    }

    @Test
    fun `the amount dropped is always whole frames and leaves at least a block`() {
        for (frame in listOf(4, 8)) {
            for (waiting in 0..(20 * block) step 3) {
                val drop = PcmPipeReader.backlogToDiscard(waiting, block, frame)
                assertEquals("waiting $waiting frame $frame", 0, drop % frame)
                assertTrue(drop >= 0)
                if (drop > 0) {
                    val left = waiting - drop - block
                    assertTrue("backlog left $left", left >= block)
                    assertTrue("backlog left $left", left < block + frame)
                }
                else
                    assertTrue(waiting - block <= 2 * block || waiting - block - block < frame)
            }
        }
    }

    @Test
    fun `degenerate sizes drop nothing`() {
        assertEquals(0, PcmPipeReader.backlogToDiscard(1000, 0, 8))
        assertEquals(0, PcmPipeReader.backlogToDiscard(1000, 100, 0))
    }

    @Test
    fun `a reader that is far behind jumps to recent audio`() {
        // 10 blocks of 100 frames, every sample holds its block number
        val perBlock = 200
        val data = FloatArray(10 * perBlock) { (it / perBlock).toFloat() }
        val reader = PcmPipeReader(Waiting(floats(*data)), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(perBlock)
        reader.read(out)
        // 9 blocks of backlog, 8 dropped, so this read is block 8 and block 9 is still waiting
        assertEquals(8f, out[0], 0f)
        assertEquals(8f, out[perBlock - 1], 0f)
        assertEquals(1, reader.skipCount)
        assertEquals(8L * 100, reader.skippedFrames)
        reader.read(out)
        assertEquals(9f, out[0], 0f)
        assertEquals(1, reader.skipCount)
    }

    @Test
    fun `16-bit audio is trimmed on frame boundaries`() {
        val perBlock = 200
        val data = ShortArray(10 * perBlock) { (it / perBlock).toShort() }
        val reader = PcmPipeReader(Waiting(shorts(*data)), ByteOrder.LITTLE_ENDIAN)
        val out = ShortArray(perBlock)
        reader.read(out)
        assertEquals(8, out[0].toInt())
        assertEquals(8L * 100, reader.skippedFrames)
    }

    @Test
    fun `a reader that keeps up never skips`() {
        val perBlock = 200
        val data = FloatArray(3 * perBlock) { (it / perBlock).toFloat() }
        val reader = PcmPipeReader(Waiting(floats(*data)), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(perBlock)
        for (i in 0 until 3) {
            reader.read(out)
            assertEquals(i.toFloat(), out[0], 0f)
        }
        assertEquals(0, reader.skipCount)
        assertEquals(0L, reader.skippedFrames)
    }

    @Test
    fun `a stream that cannot say how much waits is read as before`() {
        val reader = PcmPipeReader(Trickle(floats(1f, 2f, 3f, 4f), 3), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(2)
        reader.read(out)
        assertArrayEquals(floatArrayOf(1f, 2f), out, 0f)
        assertEquals(0, reader.skipCount)
    }

    // --- the absolute floor for small blocks ---

    /** A producer that delivers a whole burst at once whenever the reader has drained the last one. */
    private class Burst(private val burstBytes: Int) : InputStream() {
        private var left = 0
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left == 0) left = burstBytes
            val n = minOf(len, left)
            left -= n
            return n
        }
        override fun available(): Int = left
    }

    @Test
    fun `bursts from the helper are not backlog at small block sizes`() {
        val burstFrames = 1024
        val floor = 48000 * 120 / 1000
        for (samples in listOf(128, 256, 512)) {
            // a burst arrives, the reader takes it one small block at a time
            val reader = PcmPipeReader(Burst(burstFrames * 8), ByteOrder.LITTLE_ENDIAN, floor)
            val out = FloatArray(samples)
            repeat(500) { reader.read(out) }
            assertEquals("float $samples", 0, reader.skipCount)
            val readerShort = PcmPipeReader(Burst(burstFrames * 4), ByteOrder.LITTLE_ENDIAN, floor)
            val outShort = ShortArray(samples)
            repeat(500) { readerShort.read(outShort) }
            assertEquals("short $samples", 0, readerShort.skipCount)
        }
    }

    @Test
    fun `without the floor the same bursts would be thrown away`() {
        val reader = PcmPipeReader(Burst(1024 * 8), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(256)
        repeat(100) { reader.read(out) }
        assertTrue(reader.skipCount > 0)
    }

    @Test
    fun `the floor raises the limit and the amount kept`() {
        val block = 1024
        val floor = 46080L
        // within the floor: nothing
        assertEquals(0, PcmPipeReader.backlogToDiscard(block + 46080, block, 8, floor))
        // past it: drop down to half the floor, in whole frames
        val drop = PcmPipeReader.backlogToDiscard(block + 100000, block, 8, floor)
        assertEquals(0, drop % 8)
        val left = 100000 - drop
        assertTrue("left $left", left >= floor / 2 && left < floor / 2 + 8)
    }

    @Test
    fun `a big backlog is still caught up with a floor`() {
        // 1 s of 48 kHz float stereo waiting, 256-sample reads
        val reader = PcmPipeReader(Waiting(ByteArray(48000 * 8)), ByteOrder.LITTLE_ENDIAN, 48000 * 120 / 1000)
        reader.read(FloatArray(256))
        assertEquals(1, reader.skipCount)
        assertTrue(reader.skippedFrames > 40000)
    }

    // --- limits that follow the helper's chunk, not the block ---

    // The default buffer: 4096 frame blocks of float stereo, a helper write every 2048 frames,
    // and the 120 ms floor at 48 kHz.
    private val bigBlock = 4096 * 8
    private val chunk = 2048 * 8L
    private val floor120 = 48000L * 120 / 1000 * 8

    @Test
    fun `with the chunk known a big block no longer lets 170 ms of delay stand`() {
        // 150 ms behind: old rule tolerated it (limit was two blocks, 170 ms)
        val waiting = bigBlock + (48000 * 150 / 1000) * 8
        assertEquals(0, PcmPipeReader.backlogToDiscard(waiting, bigBlock, 8, floor120))
        val drop = PcmPipeReader.backlogToDiscard(waiting, bigBlock, 8, floor120, chunk)
        assertTrue(drop > 0)
        // what is left behind the block is half the floor, 60 ms, instead of a whole 85 ms block
        val left = waiting - drop - bigBlock
        assertEquals(floor120 / 2, left.toLong())
    }

    @Test
    fun `the time floor still decides when it is the larger one`() {
        // Within the floor nothing is dropped, however small the chunk
        assertEquals(0, PcmPipeReader.backlogToDiscard(bigBlock + floor120.toInt(), bigBlock, 8, floor120, chunk))
        assertEquals(0, PcmPipeReader.backlogToDiscard(bigBlock + floor120.toInt(), bigBlock, 8, floor120, 256 * 8L))
        assertTrue(PcmPipeReader.backlogToDiscard(bigBlock + floor120.toInt() + 8, bigBlock, 8, floor120, chunk) > 0)
    }

    @Test
    fun `without a floor the chunk sets the limit and what stays`() {
        val block = 1000
        val c = 100L
        assertEquals(0, PcmPipeReader.backlogToDiscard(block + 200, block, 4, 0, c))
        val drop = PcmPipeReader.backlogToDiscard(block + 204, block, 4, 0, c)
        assertEquals(104, drop)
        assertEquals(100, 204 - drop)
    }

    @Test
    fun `a small block with a bigger chunk is never cut below a chunk`() {
        // Bursts are written a chunk at a time, so up to two of them are normal
        val block = 512 * 8
        val c = 1024 * 8L
        assertEquals(0, PcmPipeReader.backlogToDiscard(block + 2 * c.toInt(), block, 8, 0, c))
    }

    @Test
    fun `the amount dropped is whole frames and leaves what the rule says`() {
        for (frame in listOf(4, 8)) {
            for (minFloor in listOf(0L, 7000L, floor120)) {
                for (c in listOf(0L, 400L, 16384L)) {
                    for (waiting in 0..200_000 step 997) {
                        val block = 3200
                        val drop = PcmPipeReader.backlogToDiscard(waiting, block, frame, minFloor, c)
                        assertEquals(0, drop % frame)
                        assertTrue(drop >= 0)
                        val unit = if (c > 0) c else block.toLong()
                        val limit = maxOf(2 * unit, minFloor)
                        val backlog = waiting.toLong() - block
                        if (backlog <= limit) assertEquals(0, drop)
                        else {
                            val keep = maxOf(unit, minFloor / 2)
                            val left = backlog - drop
                            assertTrue("left $left keep $keep", left >= keep && left < keep + frame)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `a reader told the chunk catches up from a stall of a block and a half`() {
        // 48 kHz float stereo, 4096 frame reads, a stall left 4096 + 7200 frames (150 ms) waiting
        val frames = 4096 + 7200
        val reader = PcmPipeReader(
            Waiting(ByteArray(frames * 8)), ByteOrder.LITTLE_ENDIAN,
            minBacklogFrames = 48000 * 120 / 1000, chunkFrames = 2048
        )
        reader.read(FloatArray(4096 * 2))
        assertEquals(1, reader.skipCount)
        // 7200 behind the block, 2880 stay
        assertEquals(7200L - 2880, reader.skippedFrames)
    }

    @Test
    fun `a reader without the chunk behaves as before`() {
        val frames = 4096 + 7200
        val reader = PcmPipeReader(
            Waiting(ByteArray(frames * 8)), ByteOrder.LITTLE_ENDIAN, minBacklogFrames = 48000 * 120 / 1000
        )
        reader.read(FloatArray(4096 * 2))
        assertEquals(0, reader.skipCount)
    }

    // --- the scratch array ---

    @Test
    fun `small blocks still read through an array big enough to be pinned`() {
        val reader = PcmPipeReader(Trickle(floats(1f, 2f, 3f, 4f), 3), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(2)
        reader.read(out)
        assertTrue(reader.scratchSize >= PcmPipeReader.MIN_SCRATCH_BYTES)
        assertArrayEquals(floatArrayOf(1f, 2f), out, 0f)
        reader.read(out)
        assertArrayEquals(floatArrayOf(3f, 4f), out, 0f)
    }

    @Test
    fun `a block bigger than the minimum gets its own size and keeps working`() {
        val n = PcmPipeReader.MIN_SCRATCH_BYTES // floats, so four times the minimum in bytes
        val data = FloatArray(n) { it.toFloat() }
        val reader = PcmPipeReader(Trickle(floats(*data), 1000), ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(n)
        reader.read(out)
        assertArrayEquals(data, out, 0f)
        assertEquals(n * 4, reader.scratchSize)
    }

    // --- how far behind the reader is ---

    @Test
    fun `the backlog is what waits behind the block that is read`() {
        // 100 frame blocks of float stereo with 250 frames in the pipe
        val reader = PcmPipeReader(Waiting(ByteArray(250 * 8)), ByteOrder.LITTLE_ENDIAN)
        assertEquals(-1, reader.backlogFrames)
        reader.read(FloatArray(200))
        assertEquals(150, reader.backlogFrames)
        reader.read(FloatArray(200))
        assertEquals(50, reader.backlogFrames)
    }

    @Test
    fun `a reader that is ahead of the helper has no backlog`() {
        val reader = PcmPipeReader(Waiting(ByteArray(100 * 4)), ByteOrder.LITTLE_ENDIAN)
        reader.read(ShortArray(200))
        assertEquals(0, reader.backlogFrames)
    }

    @Test
    fun `the backlog is counted after a catch-up`() {
        val reader = PcmPipeReader(
            Waiting(ByteArray(48000 * 8)), ByteOrder.LITTLE_ENDIAN,
            minBacklogFrames = 5760, chunkFrames = 2048
        )
        reader.read(FloatArray(4096 * 2))
        // half of the 120 ms floor stays behind the block
        assertEquals(2880, reader.backlogFrames)
    }

    @Test
    fun `a pipe that cannot say how much waits gives no backlog`() {
        val stream = object : InputStream() {
            private val inner = ByteArrayInputStream(floats(1f, 2f, 3f, 4f))
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
            override fun available(): Int = throw java.io.IOException("no ioctl")
        }
        val reader = PcmPipeReader(stream, ByteOrder.LITTLE_ENDIAN)
        reader.read(FloatArray(2))
        assertEquals(-1, reader.backlogFrames)
    }
}
