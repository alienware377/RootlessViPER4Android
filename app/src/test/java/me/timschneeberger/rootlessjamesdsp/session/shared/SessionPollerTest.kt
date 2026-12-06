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
        var onDispatch: () -> Unit = {}
        override fun dispatch(context: CoroutineContext, block: Runnable) { onDispatch(); queue.addLast(block) }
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

        /**
         * A dump may show the system as it was when the read began, so that is the value a
         * read returns, even when the read itself finishes later.
         */
        private var atReadStart = 0

        val poller = SessionPoller<Int>(
            main, io,
            read = { reads++; if (!io.inside) readOnMain = true; atReadStart },
            handle = { handled += it; if (io.inside) handledOffMain = true },
        )

        init { io.onDispatch = { atReadStart = state } }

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
    fun blockingRequestWaitsItsTurn() {
        val r = Rig()
        r.poller.pollOnce(true)
        r.scheduler.runCurrent()
        r.poller.pollOnce(true)
        r.settle()
        assertEquals(2, r.reads)
    }

    // ---- explicit, non-blocking requests ----

    @Test
    fun requestsMadeTogetherBeforeTheReadStartsShareOnePoll() {
        // The service asks twice in a row while it builds the capture settings.
        val r = Rig()
        r.poller.pollOnce(false)
        r.poller.pollOnce(false)
        r.settle()
        assertEquals(1, r.reads)
    }

    @Test
    fun explicitRequestAfterTheReadStartedGetsAFollowUpWithTheNewState() {
        val r = Rig()
        r.state = 1
        r.poller.pollOnce(false)
        r.scheduler.runCurrent()          // the read has started and is not finished
        r.state = 2
        r.poller.pollOnce(false)
        r.settle()
        assertEquals(2, r.reads)
        assertEquals(listOf(1, 2), r.handled)
    }

    // ---- change notifications ----

    @Test
    fun aLoneEventPollsAtOnce() {
        val r = Rig()
        r.state = 5
        r.poller.requestPoll()
        r.settle()                        // no time has passed
        assertEquals(listOf(5), r.handled)
        r.advance(1000)
        assertEquals(1, r.reads)
    }

    @Test
    fun aBurstOfEventsCostsTwoPollsAndEndsOnTheFinalState() {
        val r = Rig()
        for (i in 1..50) {
            r.state = i
            r.poller.requestPoll()
            r.advance(2)
        }
        r.advance(2000)
        assertTrue("reads=${r.reads}", r.reads <= 2)
        assertEquals(50, r.handled.last())
    }

    @Test
    fun anEventWhileAReadIsRunningIsNotLost() {
        val r = Rig()
        r.state = 1
        r.poller.requestPoll()
        r.scheduler.runCurrent()          // the first read has started
        r.state = 2
        r.poller.requestPoll()            // the system changed after the dump began
        r.advance(2000)
        assertEquals(listOf(1, 2), r.handled)
    }

    @Test
    fun anEventDuringTheCooldownPollsWhenItEnds() {
        val r = Rig()
        r.state = 1
        r.poller.requestPoll()
        r.settle()
        r.advance(100)
        r.state = 2
        r.poller.requestPoll()
        r.advance(100)
        assertEquals("not yet", listOf(1), r.handled)
        r.advance(200)
        assertEquals(listOf(1, 2), r.handled)
    }

    @Test
    fun aSteadyStreamIsLimitedToOnePollPerCooldownAndStillEndsOnTheLastState() {
        val r = Rig()
        // Ten seconds of events every 20 ms, like game sounds.
        for (i in 1..500) {
            r.state = i
            r.poller.requestPoll()
            r.advance(20)
        }
        val during = r.reads
        assertTrue("reads=$during", during in 25..40)
        r.advance(2000)
        assertEquals(500, r.handled.last())
        val settled = r.reads
        r.advance(60_000)
        assertEquals("no polls once the events stop", settled, r.reads)
    }

    @Test
    fun anEventLongAfterTheLastOneStartsFresh() {
        val r = Rig()
        r.poller.requestPoll()
        r.advance(5000)
        r.state = 9
        r.poller.requestPoll()
        r.settle()
        assertEquals(listOf(0, 9), r.handled)
    }

    @Test
    fun destroyDuringTheCooldownEndsEverything() {
        val r = Rig()
        r.poller.requestPoll()
        r.settle()
        r.state = 3
        r.poller.requestPoll()            // waits for the cooldown
        r.poller.destroy()
        r.advance(10_000)
        assertEquals(listOf(0), r.handled)
        r.poller.requestPoll()
        r.advance(10_000)
        assertEquals(1, r.reads)
    }

    @Test
    fun eventsAndTheContinuousLoopShareOnePollAtATime() {
        val r = Rig()
        r.poller.setContinuous(3000)
        r.poller.requestPoll()
        r.scheduler.runCurrent()
        assertEquals(1, r.io.pending)     // only one read is waiting, not two
        r.settle()
        r.poller.destroy()
    }

    @Test
    fun restartAfterBurstsGivesAnIndependentPoller() {
        val old = Rig()
        old.poller.requestPoll()
        old.settle()
        old.poller.requestPoll()
        old.poller.destroy()
        val fresh = Rig()
        fresh.state = 4
        fresh.poller.requestPoll()
        fresh.settle()
        old.advance(10_000)
        assertEquals(listOf(4), fresh.handled)
        assertEquals(1, old.reads)
    }

    // ---- a loop that is turned off or changed while it is reading ----

    @Test
    fun turningTheLoopOffMidReadStillAnswersARequestThatCameInMeanwhile() {
        val r = Rig()
        r.state = 1
        r.poller.setContinuous(3000)
        r.scheduler.runCurrent()          // the loop's read has started and is not finished
        r.state = 2
        r.poller.pollOnce(false)          // sees the lock held and leaves the answer to the holder
        r.scheduler.runCurrent()
        r.poller.setContinuous(null)
        r.settle()
        assertEquals(listOf(1, 2), r.handled)
        r.advance(30_000)
        assertEquals("the loop is off", 2, r.reads)
    }

    @Test
    fun aReadThatWasUnderWayWhenTheLoopStoppedIsStillHandled() {
        val r = Rig()
        r.state = 7
        r.poller.setContinuous(3000)
        r.scheduler.runCurrent()
        r.poller.setContinuous(null)
        r.settle()
        assertEquals(listOf(7), r.handled)
    }

    @Test
    fun changingTheIntervalMidReadKeepsEarlierRequestsAnswered() {
        val r = Rig()
        r.poller.setContinuous(3000)
        r.scheduler.runCurrent()
        r.state = 5
        r.poller.pollOnce(false)
        r.scheduler.runCurrent()
        r.poller.setContinuous(1000)
        r.advance(100)
        assertEquals(5, r.handled.last())
        r.poller.destroy()
    }

    @Test
    fun anEventWhileTheLoopReadIsCancelledStillGetsItsPoll() {
        val r = Rig()
        r.poller.setContinuous(3000)
        r.scheduler.runCurrent()
        r.state = 4
        r.poller.requestPoll()
        r.scheduler.runCurrent()
        r.poller.setContinuous(null)
        r.advance(2000)
        assertEquals(4, r.handled.last())
    }

    // ---- requests from the processing thread ----

    @Test
    fun requestsFromAnotherThreadAreCoalescedAndEndOnTheFinalState() {
        val r = Rig()
        r.state = 1
        r.poller.pollOnce(true)
        r.scheduler.runCurrent()          // a read is under way
        r.state = 2
        val t = Thread { repeat(1000) { r.poller.pollOnce(false); r.poller.requestPoll() } }
        t.start(); t.join()
        r.advance(2000)
        // 2000 requests cost at most two more polls (one for each kind), and the last one saw
        // the final state.
        assertEquals(1, r.handled.first())
        assertEquals(2, r.handled.last())
        assertTrue(r.handled.toString(), r.handled.size in 2..3)
        assertTrue(r.reads <= 3)
    }

    @Test
    fun stateSharedWithOtherThreadsIsSafeToShare() {
        // pollOnce and requestPoll run on the recorder thread as well as the main thread, so the
        // request counters must be atomic and the destroyed flag must be visible across threads.
        val c = SessionPoller::class.java
        for (name in listOf("explicitRequests", "eventRequests")) {
            val f = c.getDeclaredField(name)
            assertEquals(name, java.util.concurrent.atomic.AtomicLong::class.java, f.type)
        }
        assertTrue(java.lang.reflect.Modifier.isVolatile(c.getDeclaredField("destroyed").modifiers))
    }
}
