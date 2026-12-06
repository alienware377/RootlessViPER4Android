package me.timschneeberger.rootlessjamesdsp.utils.logging

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Appends text to a log file from one background thread, so a log call costs
 * a queue insert instead of a write and flush on whatever thread made it
 * (often the main one).
 *
 * The file starts empty and is started over once it passes [limitBytes],
 * like the single rotating file it replaces. The writer flushes whenever the
 * queue runs dry, so a crash loses at most what was queued at that instant;
 * [flush] waits for everything queued so far, for places that read the file.
 */
class AsyncLogFile(private val file: File, private val limitBytes: Long = DEFAULT_LIMIT) {
    private sealed interface Item
    private class Line(val bytes: ByteArray) : Item
    private class Barrier(val done: CountDownLatch) : Item

    private val queue = LinkedBlockingQueue<Item>(MAX_QUEUED)
    private val dropped = AtomicInteger()
    @Volatile private var failed = false

    private var out: OutputStream? = null
    private var written = 0L

    init {
        Thread(::run, "AppLogWriter").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** Never blocks. A line is dropped (and counted) only if the writer is far behind. */
    fun append(text: String) {
        if (failed) return
        if (!queue.offer(Line(text.toByteArray(Charsets.UTF_8))))
            dropped.incrementAndGet()
    }

    /** @return true once everything appended before this call is on disk */
    fun flush(timeoutMs: Long): Boolean {
        if (failed) return true
        val barrier = Barrier(CountDownLatch(1))
        return try {
            if (!queue.offer(barrier, timeoutMs, TimeUnit.MILLISECONDS)) return false
            // The writer sets [failed] and then empties the queue. If it gave
            // up between the check above and the offer, nobody is left to
            // release this barrier; if it has not yet, it still will.
            if (failed) return true
            barrier.done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
    }

    private fun run() {
        while (true) {
            val item = try { queue.take() } catch (_: InterruptedException) { return }
            try {
                when (item) {
                    is Line -> {
                        write(item.bytes)
                        val lost = dropped.getAndSet(0)
                        if (lost > 0)
                            write("[$lost log lines dropped]\n".toByteArray(Charsets.UTF_8))
                        if (queue.isEmpty()) out?.flush()
                    }
                    is Barrier -> {
                        out?.flush()
                        item.done.countDown()
                    }
                }
            } catch (_: IOException) {
                // A log that cannot be written must never take the app down
                failed = true
                runCatching { out?.close() }
                out = null
                if (item is Barrier) item.done.countDown()
                // Release anyone already waiting in flush()
                while (true) {
                    val rest = queue.poll() ?: break
                    if (rest is Barrier) rest.done.countDown()
                }
                return
            }
        }
    }

    private fun write(bytes: ByteArray) {
        if (out == null || written >= limitBytes) {
            out?.close()
            out = BufferedOutputStream(FileOutputStream(file, false), 8192)
            written = 0
        }
        out!!.write(bytes)
        written += bytes.size
    }

    companion object {
        const val DEFAULT_LIMIT = 2_000_000L
        private const val MAX_QUEUED = 20_000
    }
}
