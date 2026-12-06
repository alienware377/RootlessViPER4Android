package me.timschneeberger.rootlessjamesdsp.utils.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.concurrent.thread

class AsyncLogFileTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun logFile() = File(tmp.root, "application.log")

    private companion object {
        // flush() waits on a latch the writer thread counts down, so this only
        // bounds a hang; it is long so a loaded machine never trips it.
        const val WAIT_MS = 30_000L
    }

    @Test
    fun linesArriveInOrderAfterFlush() {
        val log = AsyncLogFile(logFile())
        for (i in 0 until 500) log.append("line $i\n")
        assertTrue(log.flush(WAIT_MS))
        val lines = logFile().readLines()
        assertEquals(500, lines.size)
        assertEquals("line 0", lines.first())
        assertEquals("line 499", lines.last())
    }

    @Test
    fun appendFromManyThreadsKeepsEveryLineWhole() {
        val log = AsyncLogFile(logFile())
        val workers = (0 until 4).map { w ->
            thread { for (i in 0 until 250) log.append("w$w-$i\n") }
        }
        workers.forEach { it.join() }
        assertTrue(log.flush(WAIT_MS))
        val lines = logFile().readLines()
        assertEquals(1000, lines.size)
        assertEquals(1000, lines.toSet().size)
        // each thread's own lines stay in order
        for (w in 0 until 4) {
            val mine = lines.filter { it.startsWith("w$w-") }.map { it.substringAfter('-').toInt() }
            assertEquals((0 until 250).toList(), mine)
        }
    }

    @Test
    fun startsOverOncePastTheLimit() {
        val log = AsyncLogFile(logFile(), limitBytes = 1000)
        for (i in 0 until 50) log.append("0123456789012345678901234567890123456789 $i\n")
        assertTrue(log.flush(WAIT_MS))
        val text = logFile().readText()
        // never grows much beyond the limit, and the newest line is kept
        assertTrue("size ${text.length}", text.length < 1000 + 60)
        assertTrue(text.contains("89 49\n"))
    }

    @Test
    fun nonAsciiTextSurvives() {
        val log = AsyncLogFile(logFile())
        log.append("caf\u00e9 \u2192 ok\n")
        assertTrue(log.flush(WAIT_MS))
        assertEquals("caf\u00e9 \u2192 ok\n", logFile().readText(Charsets.UTF_8))
    }

    @Test
    fun unwritableFileNeverThrowsAndFlushReturns() {
        val dir = tmp.newFolder("blocked")
        // a directory where the file should be: opening it fails
        val log = AsyncLogFile(dir)
        log.append("lost\n")
        assertTrue(log.flush(WAIT_MS))
        log.append("also lost\n")
        assertTrue(log.flush(WAIT_MS))
        assertFalse(dir.isFile)
    }
}
