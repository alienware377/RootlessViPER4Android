package me.timschneeberger.rootlessjamesdsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PipelineThreadTest {
    /** A blocking read that an interrupt does not wake, only [release] does. */
    private class BlockingCall {
        private val gate = Semaphore(0)
        fun block() = gate.acquireUninterruptibly()
        fun release() = gate.release()
    }

    @Test
    fun stopWakesACallThatIgnoresInterrupts() {
        val call = BlockingCall()
        val inCall = CountDownLatch(1)
        val t = PipelineThread("test", wake = { call.release() }) { token ->
            while (!token.requested) {
                inCall.countDown()
                call.block()
            }
        }
        t.start()
        assertTrue(inCall.await(2, TimeUnit.SECONDS))
        val done = CountDownLatch(1)
        t.stop { done.countDown() }
        assertTrue("the thread never left its blocking call", done.await(2, TimeUnit.SECONDS))
        assertTrue(t.hasExited)
    }

    @Test
    fun wakeIsRepeatedWhenTheThreadGoesBackIntoTheCall() {
        // The loop re-enters the blocking call once after the first wake, as a
        // thread that restarts its recorder between two checks would.
        val call = BlockingCall()
        val entered = AtomicInteger()
        val inCall = CountDownLatch(1)
        val t = PipelineThread("test", wake = { call.release() }) { token ->
            while (!token.requested) {
                inCall.countDown()
                entered.incrementAndGet()
                call.block()
                if (entered.get() == 1) {
                    // Looks like it was woken for nothing and blocks again
                    call.block()
                }
            }
        }
        t.start()
        assertTrue(inCall.await(2, TimeUnit.SECONDS))
        val done = CountDownLatch(1)
        t.stop { done.countDown() }
        assertTrue(done.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun followUpNeverRunsWhileTheThreadIsStillInsideTheBody() {
        val running = AtomicInteger()
        val sawOverlap = AtomicInteger()
        repeat(40) {
            val call = BlockingCall()
            val inCall = CountDownLatch(1)
            val t = PipelineThread("test", wake = { call.release() }) { token ->
                running.incrementAndGet()
                try {
                    inCall.countDown()
                    while (!token.requested) call.block()
                    // A slow exit: cleanup after the stop was seen
                    Thread.sleep(2)
                } finally {
                    running.decrementAndGet()
                }
            }
            t.start()
            assertTrue(inCall.await(2, TimeUnit.SECONDS))
            val done = CountDownLatch(1)
            t.stop {
                // This is where the next pipeline would start
                if (running.get() != 0) sawOverlap.incrementAndGet()
                done.countDown()
            }
            assertTrue(done.await(3, TimeUnit.SECONDS))
        }
        assertEquals(0, sawOverlap.get())
    }

    @Test
    fun stopTwiceRunsEveryFollowUpOnceAndAfterTheExit() {
        val call = BlockingCall()
        val inCall = CountDownLatch(1)
        val t = PipelineThread("test", wake = { call.release() }) { token ->
            inCall.countDown()
            while (!token.requested) call.block()
        }
        t.start()
        assertTrue(inCall.await(2, TimeUnit.SECONDS))
        val runs = AtomicInteger()
        val done = CountDownLatch(2)
        t.stop { runs.incrementAndGet(); done.countDown() }
        t.stop { runs.incrementAndGet(); done.countDown() }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(2, runs.get())

        // Asked once the thread is long gone: runs straight away
        val late = CountDownLatch(1)
        // The watcher marks itself finished just after the callbacks; give it a moment
        Thread.sleep(50)
        t.stop { late.countDown() }
        assertTrue(late.await(1, TimeUnit.SECONDS))
        assertEquals(2, runs.get())
    }

    @Test
    fun awaitExitTimesOutWhileBlockedAndSucceedsAfter() {
        val call = BlockingCall()
        val inCall = CountDownLatch(1)
        val t = PipelineThread("test", wake = { call.release() }) { token ->
            inCall.countDown()
            while (!token.requested) call.block()
        }
        t.start()
        assertTrue(inCall.await(2, TimeUnit.SECONDS))
        assertFalse(t.awaitExit(30))
        t.stop()
        assertTrue(t.awaitExit(2000))
    }

    @Test
    fun aWakeThatThrowsDoesNotKeepTheThreadFromBeingStopped() {
        val calls = AtomicInteger()
        val spin = CountDownLatch(1)
        val t = PipelineThread("test", wake = {
            calls.incrementAndGet()
            throw IllegalStateException("recorder already released")
        }) { token ->
            spin.countDown()
            // Stays until the wake has been tried twice, so the first failure did not end the watching
            while (calls.get() < 2) Thread.yield()
        }
        t.start()
        assertTrue(spin.await(2, TimeUnit.SECONDS))
        val done = CountDownLatch(1)
        t.stop { done.countDown() }
        assertTrue(done.await(3, TimeUnit.SECONDS))
        assertTrue(calls.get() >= 2)
    }

    @Test
    fun aBodyThatThrowsStillCountsAsExited() {
        val t = PipelineThread("test", wake = {}) { throw IllegalStateException("boom") }
        t.start()
        assertTrue(t.awaitExit(2000))
        val done = CountDownLatch(1)
        t.stop { done.countDown() }
        assertTrue(done.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun aStopBeforeStartStillRunsTheBodySoItCanCleanUp() {
        val sawFlag = AtomicInteger()
        val t = PipelineThread("test", wake = {}) { token -> if (token.requested) sawFlag.incrementAndGet() }
        val done = CountDownLatch(1)
        t.stop { done.countDown() }
        t.start()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(1, sawFlag.get())
    }
}
