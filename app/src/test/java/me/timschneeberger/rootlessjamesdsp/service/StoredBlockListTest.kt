package me.timschneeberger.rootlessjamesdsp.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoredBlockListTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aFinishedReadIsReturned() {
        val stored = StoredBlockList(scope) { listOf(10123) }
        assertEquals(listOf(10123), stored.await(2000))
        assertEquals(listOf(10123), stored.now())
    }

    @Test
    fun aSlowReadGivesNothingAfterTheWaitAndTheListOnceDone() {
        val gate = CompletableDeferred<List<Int>>()
        val stored = StoredBlockList(scope) { gate.await() }
        assertNull(stored.await(50))
        assertNull(stored.now())
        gate.complete(listOf(1, 2))
        assertEquals(listOf(1, 2), eventually { stored.await(2000) })
    }

    // Both recorders of one start (the small buffer refused, then the
    // fallback size) ask for the list. Only the first may wait.
    @Test
    fun aWaitThatRanOutIsNotWaitedAgain() {
        val gate = CompletableDeferred<List<Int>>()
        val stored = StoredBlockList(scope) { gate.await() }
        assertNull(stored.await(50))

        val started = System.nanoTime()
        assertNull(stored.await(5000))
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("waited $waitedMs ms", waitedMs < 1000)
        gate.complete(emptyList())
    }

    @Test
    fun aReadThatFinishedInTimeIsStillReturnedLater() {
        val stored = StoredBlockList(scope) { listOf(7) }
        assertEquals(listOf(7), stored.await(2000))
        assertEquals(listOf(7), stored.await(2000))
    }

    @Test
    fun aFailedReadCountsAsNoList() {
        val stored = StoredBlockList(scope) { throw IllegalStateException("no database") }
        assertNull(stored.await(2000))
        assertNull(stored.now())
    }

    @Test
    fun aCancelledScopeDoesNotThrow() {
        val gate = CompletableDeferred<List<Int>>()
        val stored = StoredBlockList(scope) { gate.await() }
        scope.cancel()
        assertNull(stored.await(2000))
        assertNull(stored.now())
    }

    @Test
    fun theFollowedValueWinsOverTheStoredOne() {
        assertEquals(listOf(2), StoredBlockList.pick(listOf(2), listOf(1)))
        assertEquals(emptyList<Int>(), StoredBlockList.pick(emptyList(), listOf(1)))
    }

    @Test
    fun theStoredListIsUsedWhileTheFollowedValueIsMissing() {
        assertEquals(listOf(1), StoredBlockList.pick(null, listOf(1)))
        assertEquals(emptyList<Int>(), StoredBlockList.pick(null, null))
    }

    // The service start in allowlist mode: the first recorder is built before
    // the followed value arrives. With the stored list it is built with the
    // real list, and the value arriving afterwards is not a change.
    @Test
    fun aRecorderBuiltFromTheStoredListIsNotRebuiltWhenTheSameValueArrives() {
        val tracker = BlockListTracker()
        val stored = StoredBlockList(scope) { listOf(10123) }
        stored.await(2000)

        val built = tracker.take { StoredBlockList.pick(null, stored.now()) }

        assertEquals(listOf(10123), built)
        assertFalse(tracker.needsRebuild(listOf(10123)))
    }

    @Test
    fun aListChangedBeforeTheFollowedValueArrivesStillRebuilds() {
        val tracker = BlockListTracker()
        val stored = StoredBlockList(scope) { listOf(10123) }
        stored.await(2000)
        tracker.take { StoredBlockList.pick(null, stored.now()) }

        assertTrue(tracker.needsRebuild(listOf(10123, 10200)))
    }

    // A read that is too slow: the recorder is built without a list and
    // rebuilt when the value arrives.
    @Test
    fun aReadTooSlowForTheFirstRecorderFallsBackToARebuild() {
        val tracker = BlockListTracker()
        val gate = CompletableDeferred<List<Int>>()
        val stored = StoredBlockList(scope) { gate.await() }
        stored.await(20)

        val built = tracker.take { StoredBlockList.pick(null, stored.now()) }

        assertEquals(emptyList<Int>(), built)
        assertTrue(tracker.needsRebuild(listOf(10123)))
    }

    /** The read finishes on another thread, so a result may take a moment to show. */
    private fun <T> eventually(get: () -> T?): T? {
        val until = System.currentTimeMillis() + 2000
        var value = get()
        while (value == null && System.currentTimeMillis() < until) {
            Thread.sleep(10)
            value = get()
        }
        return value
    }
}
