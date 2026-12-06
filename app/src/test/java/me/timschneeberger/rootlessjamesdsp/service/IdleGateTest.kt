package me.timschneeberger.rootlessjamesdsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class IdleGateTest {
    @Test
    fun returnsAtOnceWhenThereIsNothingToWaitFor() {
        val gate = IdleGate(timeoutMs = 5000)
        val start = System.nanoTime()
        gate.awaitWhile { false }
        assertTrue(System.nanoTime() - start < 500_000_000L)
    }

    @Test
    fun aPokeWakesTheWaiterLongBeforeTheTimeout() {
        val gate = IdleGate(timeoutMs = 10_000)
        val idle = AtomicBoolean(true)
        val woke = CountDownLatch(1)
        val waiter = Thread {
            gate.awaitWhile { idle.get() }
            woke.countDown()
        }
        waiter.start()
        Thread.sleep(50)
        val start = System.nanoTime()
        idle.set(false)
        gate.poke()
        assertTrue(woke.await(2, TimeUnit.SECONDS))
        assertTrue(System.nanoTime() - start < 1_000_000_000L)
    }

    @Test
    fun aTimeoutReturnsSoTheCallerCanLookAgain() {
        val gate = IdleGate(timeoutMs = 60)
        val start = System.nanoTime()
        gate.awaitWhile { true }
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("returned after $ms ms", ms in 40..1000)
    }

    @Test
    fun interruptEndsTheWait() {
        val gate = IdleGate(timeoutMs = 10_000)
        val interrupted = CountDownLatch(1)
        val waiter = Thread {
            try {
                gate.awaitWhile { true }
            } catch (e: InterruptedException) {
                interrupted.countDown()
            }
        }
        waiter.start()
        Thread.sleep(50)
        waiter.interrupt()
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun aChangeRightAfterTheCheckIsNotMissed() {
        // The state flips and is poked from another thread while the waiter is
        // between its check and its wait, over and over. Every round must end
        // well before the 5 s timeout.
        val gate = IdleGate(timeoutMs = 5000)
        val slow = AtomicInteger()
        repeat(300) {
            val idle = AtomicBoolean(true)
            val done = CountDownLatch(1)
            val waiter = Thread {
                gate.awaitWhile { idle.get() }
                done.countDown()
            }
            waiter.start()
            val poker = Thread {
                idle.set(false)
                gate.poke()
            }
            poker.start()
            if (!done.await(2, TimeUnit.SECONDS)) slow.incrementAndGet()
            waiter.join()
            poker.join()
        }
        assertEquals(0, slow.get())
    }

    @Test
    fun aPokeHandsControlBackEvenIfTheConditionStillHolds() {
        val gate = IdleGate(timeoutMs = 5000)
        val idle = AtomicBoolean(true)
        val checks = AtomicInteger()
        val done = CountDownLatch(1)
        Thread {
            gate.awaitWhile { checks.incrementAndGet(); idle.get() }
            done.countDown()
        }.start()
        Thread.sleep(30)
        gate.poke()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertFalse(checks.get() == 0)
    }
}
