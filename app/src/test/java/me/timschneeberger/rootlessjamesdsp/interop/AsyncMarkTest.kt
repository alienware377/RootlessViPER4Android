package me.timschneeberger.rootlessjamesdsp.interop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AsyncMarkTest {
    @Test
    fun requestReturnsWhileTheWriteIsStillRunning() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val mark = AsyncMark { started.countDown(); release.await() }
        val before = System.nanoTime()
        mark.request()
        // The caller is not held up by a slow write
        assertTrue(System.nanoTime() - before < 200_000_000L)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        release.countDown()
        mark.close()
    }

    @Test
    fun theWriteRunsOnAnotherThread() {
        val where = AtomicReference<Thread>()
        val done = CountDownLatch(1)
        val mark = AsyncMark { where.set(Thread.currentThread()); done.countDown() }
        mark.request()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertNotEquals(Thread.currentThread(), where.get())
        mark.close()
    }

    @Test
    fun requestsThatPileUpBehindASlowWriteAreFolded() {
        val release = CountDownLatch(1)
        val runs = AtomicInteger()
        val started = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val mark = AsyncMark(executor) { runs.incrementAndGet(); started.countDown(); release.await() }
        mark.request()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        // The first is running; one more may queue behind it, the rest fold into that one
        repeat(1000) { mark.request() }
        release.countDown()
        mark.close()
        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
        assertTrue("ran ${runs.get()} times", runs.get() in 1..2)
    }

    @Test
    fun aFailingWriteDoesNotStopLaterOnes() {
        val runs = AtomicInteger()
        val second = CountDownLatch(1)
        val mark = AsyncMark {
            if (runs.incrementAndGet() == 1) throw IllegalStateException("disk full")
            second.countDown()
        }
        mark.request()
        // Wait until the first has run
        val deadline = System.nanoTime() + 2_000_000_000L
        while (runs.get() < 1 && System.nanoTime() < deadline) Thread.sleep(2)
        mark.request()
        assertTrue(second.await(2, TimeUnit.SECONDS))
        assertEquals(2, runs.get())
        mark.close()
    }

    @Test
    fun requestAfterCloseDoesNothingAndDoesNotThrow() {
        val runs = AtomicInteger()
        val mark = AsyncMark(Executors.newSingleThreadExecutor()) { runs.incrementAndGet() }
        mark.close()
        mark.request()
        mark.request()
        assertEquals(0, runs.get())
    }
}
