package me.timschneeberger.rootlessjamesdsp.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RecordingWorkerTest {
    private fun threadsNamed(name: String) =
        Thread.getAllStackTraces().keys.count { it.name == name && it.isAlive }

    @Test
    fun `no thread exists until there is a job`() {
        val name = "worker-test-none"
        val worker = RecordingWorker.create(name)
        assertEquals(0, threadsNamed(name))
        worker.shutdown()
    }

    @Test
    fun `jobs run one at a time in the order they came`() {
        val worker = RecordingWorker.create("worker-test-order")
        val seen = ArrayList<Int>()
        val running = AtomicInteger()
        val overlap = AtomicInteger()
        val done = CountDownLatch(50)
        repeat(50) { i ->
            worker.execute {
                if (running.incrementAndGet() > 1) overlap.incrementAndGet()
                seen.add(i)
                running.decrementAndGet()
                done.countDown()
            }
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals((0 until 50).toList(), seen)
        assertEquals(0, overlap.get())
        worker.shutdown()
    }

    @Test
    fun `the thread goes away when idle and comes back for the next job`() {
        val name = "worker-test-idle"
        val worker = RecordingWorker.create(name, keepAliveMs = 50)
        val first = CountDownLatch(1)
        worker.execute { first.countDown() }
        assertTrue(first.await(2, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (threadsNamed(name) > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(0, threadsNamed(name))

        val second = CountDownLatch(1)
        worker.execute { second.countDown() }
        assertTrue(second.await(2, TimeUnit.SECONDS))
        worker.shutdown()
    }

    @Test
    fun `a stopped worker refuses new jobs`() {
        val worker = RecordingWorker.create("worker-test-stop")
        worker.shutdown()
        var refused = false
        try { worker.execute { } } catch (e: java.util.concurrent.RejectedExecutionException) { refused = true }
        assertTrue(refused)
    }
}

class RecoverySweepTest {
    @Test
    fun `a new process has to look`() {
        assertTrue(RecoverySweep().needed)
    }

    @Test
    fun `a pass that left nothing behind ends the looking`() {
        val sweep = RecoverySweep()
        sweep.passFinished(true)
        assertFalse(sweep.needed)
    }

    @Test
    fun `a pass that could not finish a file is repeated`() {
        val sweep = RecoverySweep()
        sweep.passFinished(false)
        assertTrue(sweep.needed)
    }

    @Test
    fun `a file that could not be published brings the looking back`() {
        val sweep = RecoverySweep()
        sweep.passFinished(true)
        sweep.leftoverAppeared()
        assertTrue(sweep.needed)
        sweep.passFinished(true)
        assertFalse(sweep.needed)
    }
}
