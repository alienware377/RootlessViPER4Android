package me.timschneeberger.rootlessjamesdsp.updates

import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundTickerTest {

    /** A message queue with a clock the test moves. */
    private class Queue {
        var now = 0L
        private val pending = mutableListOf<Pair<Long, Runnable>>()
        val size get() = pending.size
        fun post(r: Runnable, delay: Long) { pending += (now + delay) to r }
        fun cancel(r: Runnable) { pending.removeAll { it.second === r } }
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = pending.filter { it.first <= end }.minByOrNull { it.first } ?: break
                pending.remove(next)
                now = next.first
                next.second.run()
            }
            now = end
        }
    }

    private val ten = 10 * 60_000L

    private fun rig(): Triple<Queue, ForegroundTicker, IntArray> {
        val q = Queue()
        val ticks = IntArray(1)
        return Triple(q, ForegroundTicker(ten, q::post, q::cancel) { ticks[0]++ }, ticks)
    }

    @Test
    fun noTimerRunsUntilAScreenIsResumed() {
        val (q, _, ticks) = rig()
        q.advance(10 * ten)
        assertEquals(0, ticks[0])
        assertEquals(0, q.size)
    }

    @Test
    fun ticksEveryIntervalWhileResumed() {
        val (q, t, ticks) = rig()
        t.onResumed()
        q.advance(ten - 1)
        assertEquals(0, ticks[0])
        q.advance(1)
        assertEquals(1, ticks[0])
        q.advance(3 * ten)
        assertEquals(4, ticks[0])
    }

    @Test
    fun nothingIsQueuedOnceThePausedScreenIsGone() {
        val (q, t, ticks) = rig()
        t.onResumed()
        q.advance(ten)
        t.onPaused()
        assertEquals(0, q.size)
        q.advance(100 * ten)
        assertEquals(1, ticks[0])
    }

    @Test
    fun switchingBetweenScreensKeepsOneTimer() {
        val (q, t, ticks) = rig()
        t.onResumed()
        q.advance(ten / 2)
        t.onPaused()                    // screen A goes
        t.onResumed()                   // screen B comes up
        assertEquals(1, q.size)
        q.advance(ten)
        assertEquals(1, ticks[0])
    }

    @Test
    fun resumingTwiceWithoutAPauseDoesNotDoubleTheTicks() {
        val (q, t, ticks) = rig()
        t.onResumed()
        t.onResumed()
        q.advance(ten)
        assertEquals(1, ticks[0])
        assertEquals(1, q.size)
    }

    @Test
    fun comesBackAfterAPause() {
        val (q, t, ticks) = rig()
        t.onResumed()
        t.onPaused()
        q.advance(5 * ten)
        t.onResumed()
        q.advance(ten)
        assertEquals(1, ticks[0])
    }
}
