package me.timschneeberger.rootlessjamesdsp.interop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class SyncCoalescerTest {
    private val pool = Executors.newCachedThreadPool()
    private val scope = CoroutineScope(SupervisorJob() + pool.asCoroutineDispatcher() + CoroutineExceptionHandler { _, _ -> })

    @After
    fun tearDown() {
        scope.cancel()
        pool.shutdownNow()
    }

    private fun awaitIdle(c: SyncCoalescer) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!c.idle) {
            check(System.nanoTime() < end) { "coalescer did not go idle" }
            Thread.sleep(1)
        }
    }

    @Test
    fun aSingleRequestRunsAtOnceWithoutWaiting() {
        var pauses = 0
        val ran = AtomicInteger()
        val c = SyncCoalescer(scope, 30, pause = { pauses++ }) { ran.incrementAndGet() }
        c.request()
        awaitIdle(c)
        assertEquals(1, ran.get())
        assertEquals(0, pauses)
    }

    @Test
    fun aBurstDuringARunCostsOneExtraRun() {
        val gate = CompletableDeferred<Unit>()
        val started = CountDownLatch(1)
        val batches = CopyOnWriteArrayList<Set<String>>()
        val c = SyncCoalescer(scope, 0) { forced ->
            batches += forced
            if (batches.size == 1) {
                started.countDown()
                gate.await()
            }
        }
        c.request(listOf("first"))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        repeat(1000) { c.request(listOf("n${it % 3}")) }
        gate.complete(Unit)
        awaitIdle(c)

        assertEquals(2, c.runs)
        assertEquals(setOf("first"), batches[0])
        assertEquals(setOf("n0", "n1", "n2"), batches[1])
    }

    @Test
    fun aBurstDuringTheWaitBetweenRunsIsOneRun() {
        val release = CompletableDeferred<Unit>()
        val waiting = CountDownLatch(1)
        var now = 0L
        val ran = AtomicInteger()
        val c = SyncCoalescer(scope, 30, clockMs = { now }, pause = {
            waiting.countDown()
            release.await()
        }) { ran.incrementAndGet() }

        c.request()
        awaitIdle(c)
        assertEquals(1, ran.get())

        now = 10 // a drag tick 10 ms later has to wait out the interval
        c.request()
        assertTrue(waiting.await(5, TimeUnit.SECONDS))
        repeat(50) { c.request() }
        release.complete(Unit)
        awaitIdle(c)
        assertEquals(2, ran.get())
    }

    @Test
    fun theWaitIsNeverLongerThanTheInterval() {
        val waits = CopyOnWriteArrayList<Long>()
        var now = 0L
        val c = SyncCoalescer(scope, 30, clockMs = { now }, pause = { waits += it; now += it }) { }
        c.request()
        awaitIdle(c)
        now = 10
        c.request()
        awaitIdle(c)
        now += 100 // quiet for longer than the interval: no wait at all
        c.request()
        awaitIdle(c)
        assertEquals(listOf(20L), waits.toList())
        assertEquals(3, c.runs)
    }

    @Test
    fun theLastWriteAlwaysReachesTheEngine() {
        repeat(20) {
            val written = AtomicInteger()
            val applied = AtomicInteger(-1)
            val c = SyncCoalescer(scope, 0) {
                // Reads the latest value at the start, then takes its time, so
                // writes land during the run.
                val seen = written.get()
                delay((seen % 3).toLong())
                applied.set(seen)
            }
            val writers = List(6) {
                thread {
                    repeat(500) {
                        written.incrementAndGet()
                        c.request()
                    }
                }
            }
            writers.forEach { it.join() }
            awaitIdle(c)
            assertEquals(written.get(), applied.get())
        }
    }

    @Test
    fun forcedNamespacesAreNeverDropped() {
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val c = SyncCoalescer(scope, 0) { forced ->
            seen += forced
            delay(1)
        }
        val writers = List(4) { t ->
            thread { repeat(300) { c.request(listOf("t$t-$it")) } }
        }
        writers.forEach { it.join() }
        awaitIdle(c)
        assertEquals(4 * 300, seen.size)
    }

    @Test
    fun aFailedRunDoesNotStopLaterOnes() {
        val ran = AtomicInteger()
        val c = SyncCoalescer(scope, 0) {
            if (ran.incrementAndGet() == 1) throw IllegalStateException("boom")
        }
        c.request()
        awaitIdle(c)
        c.request()
        awaitIdle(c)
        assertEquals(2, ran.get())
    }
}
