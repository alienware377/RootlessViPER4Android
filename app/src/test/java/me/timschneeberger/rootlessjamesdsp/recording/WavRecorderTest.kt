package me.timschneeberger.rootlessjamesdsp.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class WavRecorderTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun open(file: File): FileChannel =
        FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)

    private fun samples(file: File): ShortArray {
        val bytes = file.readBytes()
        val b = ByteBuffer.wrap(bytes, WavHeader.SIZE, bytes.size - WavHeader.SIZE).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray((bytes.size - WavHeader.SIZE) / 2) { b.getShort(WavHeader.SIZE + it * 2) }
    }

    private fun header(file: File) = ByteBuffer.wrap(file.readBytes(), 0, WavHeader.SIZE).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun `a finished file has the right header and every sample`() {
        val file = tmp.newFile()
        val rec = WavRecorder(open(file), 48_000, ringFrames = 4096)
        rec.start()
        val sent = ArrayList<Short>()
        for (block in 0 until 20) {
            val buf = ShortArray(256) { (block * 256 + it).toShort() }
            rec.offerShort(buf, buf.size)
            buf.forEach { sent.add(it) }
            // Give the writer time so the small ring never fills.
            Thread.sleep(2)
        }
        val summary = rec.finish()!!
        assertEquals(WavRecorder.End.STOPPED, summary.end)
        assertEquals(20L * 128, summary.frames)
        assertEquals(0L, summary.droppedFrames)

        assertEquals(WavHeader.SIZE + 20 * 256 * 2L, file.length())
        val h = header(file)
        assertEquals(36 + 20 * 256 * 2, h.getInt(4))
        assertEquals(20 * 256 * 2, h.getInt(40))
        assertEquals(48_000, h.getInt(24))
        assertEquals(sent, samples(file).toList())
    }

    @Test
    fun `float samples are written as dithered 16 bit`() {
        val file = tmp.newFile()
        val rec = WavRecorder(open(file), 44_100, ringFrames = 1024)
        rec.start()
        val buf = floatArrayOf(0f, 0f, 0.5f, -0.5f, 1.5f, -1.5f)
        rec.offerFloat(buf, buf.size)
        val summary = rec.finish()!!
        assertEquals(3L, summary.frames)
        val out = samples(file)
        assertEquals(6, out.size)
        assertEquals(0, out[0].toInt())
        assertEquals(16384.0, out[2].toDouble(), 1.0)
        assertEquals(32767, out[4].toInt())
        assertEquals(-32768, out[5].toInt())
    }

    @Test
    fun `a recording with nothing in it is just a valid header`() {
        val file = tmp.newFile()
        val rec = WavRecorder(open(file), 48_000)
        rec.start()
        val summary = rec.finish()!!
        assertEquals(0L, summary.frames)
        assertEquals(WavHeader.SIZE.toLong(), file.length())
        assertEquals(0, header(file).getInt(40))
    }

    @Test
    fun `a ring that fills up drops chunks and says how many`() {
        val file = tmp.newFile()
        // Room for 4 frames, which is 8 samples.
        val rec = WavRecorder(open(file), 48_000, ringFrames = 4)
        rec.start()
        // Eight frames cannot ever fit, so this one is dropped whatever the writer is doing.
        rec.offerShort(ShortArray(16) { 9 }, 16)
        val small = ShortArray(8) { it.toShort() }
        for (i in 0 until 2000) rec.offerShort(small, small.size)
        val summary = rec.finish()!!
        val written = (file.length() - WavHeader.SIZE) / WavHeader.BYTES_PER_FRAME
        assertEquals(written, summary.frames)
        assertTrue("dropped ${summary.droppedFrames}", summary.droppedFrames >= 8)
        // Every offered frame was either written or counted as dropped.
        assertEquals(8L + 2000L * 4, summary.frames + summary.droppedFrames)
    }

    @Test
    fun `the file ends cleanly at the size limit`() {
        val file = tmp.newFile()
        val ended = AtomicReference<WavRecorder.Summary?>()
        val latch = CountDownLatch(1)
        // Room for 100 frames only.
        val rec = WavRecorder(open(file), 48_000, ringFrames = 1024, maxDataBytes = 400) { _, s ->
            ended.set(s); latch.countDown()
        }
        rec.start()
        val buf = ShortArray(512) { 7 }
        rec.offerShort(buf, buf.size)
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        val summary = ended.get()!!
        assertEquals(WavRecorder.End.SIZE_LIMIT, summary.end)
        assertEquals(100L, summary.frames)
        assertEquals(WavHeader.SIZE + 400L, file.length())
        assertEquals(400, header(file).getInt(40))
        assertEquals(36 + 400, header(file).getInt(4))
        // Later buffers are ignored, and finishing afterwards is harmless.
        rec.offerShort(buf, buf.size)
        assertEquals(WavRecorder.End.SIZE_LIMIT, rec.finish()!!.end)
        assertEquals(WavHeader.SIZE + 400L, file.length())
    }

    @Test
    fun `a limit that falls inside a frame stops on the frame before`() {
        val file = tmp.newFile()
        val rec = WavRecorder(open(file), 48_000, ringFrames = 64, maxDataBytes = 10) { _, _ -> }
        rec.start()
        rec.offerShort(ShortArray(16) { 1 }, 16)
        val summary = waitForEnd(rec)
        // 10 bytes allow two whole frames of four bytes.
        assertEquals(2L, summary.frames)
        assertEquals(WavHeader.SIZE + 8L, file.length())
    }

    @Test
    fun `a disk that fails ends the recording and is reported`() {
        val file = tmp.newFile()
        val channel = open(file)
        val ended = AtomicReference<WavRecorder.Summary?>()
        val latch = CountDownLatch(1)
        val rec = WavRecorder(channel, 48_000, ringFrames = 1024) { _, s -> ended.set(s); latch.countDown() }
        rec.start()
        // Pulling the channel away stands in for a full or unplugged disk.
        channel.close()
        rec.offerShort(ShortArray(64) { 1 }, 64)
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(WavRecorder.End.WRITE_ERROR, ended.get()!!.end)
    }

    @Test
    fun `finishing twice gives the same answer`() {
        val file = tmp.newFile()
        val rec = WavRecorder(open(file), 48_000)
        rec.start()
        rec.offerShort(ShortArray(8) { 3 }, 8)
        val first = rec.finish()!!
        val second = rec.finish()!!
        assertEquals(first.frames, second.frames)
    }

    @Test
    fun `a recorder that was never started has nothing to report`() {
        val rec = WavRecorder(open(tmp.newFile()), 48_000)
        assertNull(rec.finish(10))
    }

    @Test
    fun `a file cut off before the header was patched can be repaired from its length`() {
        val file = tmp.newFile()
        val ch = open(file)
        val rec = WavRecorder(ch, 44_100, ringFrames = 1024)
        rec.start()
        val buf = ShortArray(400) { 5 }
        rec.offerShort(buf, buf.size)
        rec.finish()

        // Put back the placeholder header, as a crash would have left it, plus a torn last frame.
        val bytes = file.readBytes() + byteArrayOf(1, 2, 3)
        System.arraycopy(WavHeader.create(44_100, 0), 0, bytes, 0, WavHeader.SIZE)
        file.writeBytes(bytes)
        assertEquals(0, header(file).getInt(40))

        val left = WavHeader.inspect(bytes.copyOf(WavHeader.SIZE), file.length())
        assertNotNull(left)
        assertEquals(800L, left!!.dataBytes)
        assertEquals(44_100, left.sampleRate)
        val fixed = WavHeader.create(left.sampleRate, left.dataBytes)
        assertEquals(800, ByteBuffer.wrap(fixed).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
    }

    @Test
    fun `small blocks do not wake the writer one by one`() {
        val file = tmp.newFile()
        val rec = WavRecorder(open(file), 48_000)
        rec.start()
        val sent = ArrayList<Short>()
        // 100 blocks of 128 frames, the way a low latency pipeline hands them over
        for (block in 0 until 100) {
            val buf = ShortArray(256) { (block * 256 + it).toShort() }
            rec.offerShort(buf, buf.size)
            buf.forEach { sent.add(it) }
        }
        // 25600 samples is three chunks, so at most a few wake-ups, not a hundred
        assertTrue("wakes ${rec.wakes}", rec.wakes <= 4)
        val summary = rec.finish()!!
        assertEquals(100L * 128, summary.frames)
        assertEquals(0L, summary.droppedFrames)
        assertEquals(sent, samples(file).toList())
    }

    @Test
    fun `a little audio still reaches the disk while the recording runs`() {
        val file = tmp.newFile()
        val rec = WavRecorder(open(file), 48_000)
        rec.start()
        rec.offerShort(ShortArray(512) { 4 }, 512)
        // Far below a chunk, so nothing woke the writer: its own timer has to find it
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (file.length() < WavHeader.SIZE + 1024L && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(WavHeader.SIZE + 1024L, file.length())
        rec.finish()
        assertEquals(512, samples(file).size)
    }

    @Test
    fun `the same audio in other block sizes gives the same file`() {
        val data = ShortArray(40_000) { (it * 7).toShort() }
        val files = listOf(64, 480, 4096, 40_000).map { block ->
            val file = tmp.newFile()
            val rec = WavRecorder(open(file), 48_000)
            rec.start()
            var at = 0
            while (at < data.size) {
                val n = minOf(block, data.size - at)
                rec.offerShort(data, n, at)
                at += n
            }
            rec.finish()
            file.readBytes()
        }
        files.forEach { assertTrue(it.contentEquals(files[0])) }
    }

    @Test
    fun `a stop right after a block still writes it`() {
        repeat(20) {
            val file = tmp.newFile()
            val rec = WavRecorder(open(file), 48_000)
            rec.start()
            rec.offerShort(ShortArray(100) { 9 }, 100)
            val summary = rec.finish()!!
            assertEquals(50L, summary.frames)
            assertEquals(WavHeader.SIZE + 200L, file.length())
        }
    }

    private fun waitForEnd(rec: WavRecorder): WavRecorder.Summary {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (rec.isRunning && System.nanoTime() < deadline) Thread.sleep(5)
        return rec.finish()!!
    }
}
