package me.timschneeberger.rootlessjamesdsp.session.shared

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class SessionPollerTest {

    /**
     * The read side. Work only runs when a test lets it, so "a dump is being read right now" is a
     * state a test can sit in. [inside] is true while a block runs, to tell the two sides apart.
     */
    private class ManualIo : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        @Volatile var inside = false
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        val pending get() = queue.size
        fun runAll(): Boolean {
            var ran = false
            while (queue.isNotEmpty()) {
                inside = true
                try { queue.removeFirst().run() } finally { inside = false }
                ran = true
            }
            return ran
        }
    }

    private class Rig {
        val scheduler = TestCoroutineScheduler()
        val main = StandardTestDispatcher(scheduler)
        val io = ManualIo()
        var reads = 0
        var readOnMain = false
        val handled = mutableListOf<Int>()
        var handledOffMain = false

        /** What the "system" says; a test changes it between polls. */
        var state = 0

        val poller = SessionPoller<Int>(
            main, io,
            read = { reads++; if (!io.inside) readOnMain = true; state },
            handle = { handled += it; if (io.inside) handledOffMain = true },
        )

        /** Runs everything that can run now, on both sides, until nothing is left. */
        fun settle() {
            do {
                scheduler.runCurrent()
                val ran = io.runAll()
            } while (ran)
        }

        fun advance(ms: Long) {
            var left = ms
            while (left > 0) {
                val step = minOf(left, 10L)
                scheduler.advanceTimeBy(step)
                settle()
                left -= step
            }
        }
    }

    @Test
    fun readRunsOffMainAndHandleOnMain() {
        val r = Rig()
        r.state = 7
        r.poller.pollOnce(true)
        r.settle()
        assertEquals(listOf(7), r.handled)
        assertFalse(r.readOnMain)
        assertFalse(r.handledOffMain)
    }

    @Test
    fun continuousLoopPollsEveryInterval() {
        val r = Rig()
        r.poller.setContinuous(3000)
        r.settle()
        assertEquals(1, r.reads)
        r.advance(3000)
        assertEquals(2, r.reads)
        r.advance(6000)
        assertEquals(4, r.reads)
        r.poller.destroy()
    }

    @Test
    fun noPollsAfterDestroy() {
        val r = Rig()
        r.poller.setContinuous(3000)
        r.settle()
        val before = r.reads
        r.poller.destroy()
        r.advance(60_000)
        assertEquals(before, r.reads)
        // Nothing can be started on a destroyed poller either.
        r.poller.setContinuous(1000)
        r.poller.pollOnce(true)
        r.advance(60_000)
        assertEquals(before, r.reads)
    }

    @Test
    fun destroyWhileReadingNeverHandlesTheResult() {
        val r = Rig()
        r.poller.pollOnce(true)
        r.scheduler.runCurrent()
        assertEquals(1, r.io.pending)     // the read is queued, not finished
        r.poller.destroy()
        r.settle()
        assertTrue(r.handled.isEmpty())
    }

    @Test
    fun settingTheSameIntervalTwiceKeepsOneLoop() {
        val r = Rig()
        r.poller.setContinuous(3000)
        r.settle()
        r.poller.setContinuous(3000)
        r.poller.setContinuous(3000)
        r.settle()
        assertEquals(1, r.reads)
        r.advance(3000)
        assertEquals(2, r.reads)
        r.poller.destroy()
    }

    @Test
    fun changingTheIntervalReplacesTheLoop() {
        val r = Rig()
        r.poller.setContinuous(3000)
        r.settle()
        r.poller.setContinuous(1000)
        r.settle()
        val base = r.reads
        r.advance(3000)
        // One loop at 1 s: three more reads, not those plus one from a leftover 3 s loop.
        assertEquals(base + 3, r.reads)
        r.poller.destroy()
    }

    @Test
    fun turningContinuousOffStopsTheLoop() {
        val r = Rig()
        r.poller.setContinuous(3000)
        r.settle()
        r.poller.setContinuous(null)
        val base = r.reads
        r.advance(30_000)
        assertEquals(base, r.reads)
        // One-off polls still work with the loop off.
        r.poller.pollOnce(true)
        r.settle()
        assertEquals(base + 1, r.reads)
        r.poller.destroy()
    }

    @Test
    fun stopAndRestartGivesAFreshWorkingPoller() {
        val old = Rig()
        old.poller.setContinuous(3000)
        old.settle()
        old.poller.destroy()

        // The next service start builds a new one; the old loop must not add to it.
        val fresh = Rig()
        fresh.poller.setContinuous(3000)
        fresh.settle()
        old.advance(30_000)
        fresh.advance(3000)
        assertEquals(1, old.reads)
        assertEquals(2, fresh.reads)
        fresh.poller.destroy()
    }

    @Test
    fun nonBlockingRequestIsSkippedWhileAPollIsRunning() {
        val r = Rig()
        r.poller.pollOnce(true)
        r.scheduler.runCurrent()          // poll 1 holds the lock, its read is queued
        r.poller.pollOnce(false)
        r.settle()
        assertEquals(1, r.reads)
    }

    @Test
    fun blockingRequestWaitsItsTurn() {
        val r = Rig()
        r.poller.pollOnce(true)
        r.scheduler.runCurrent()
        r.poller.pollOnce(true)
        r.settle()
        assertEquals(2, r.reads)
    }
}
