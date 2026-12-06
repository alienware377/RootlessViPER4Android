package me.timschneeberger.rootlessjamesdsp.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockListTrackerTest {
    @Test
    fun nothingToRebuildBeforeAnyRecorderWasBuilt() {
        assertFalse(BlockListTracker().needsRebuild(listOf(1, 2)))
    }

    @Test
    fun theFirstEmptyValueAfterAnEmptyBuildDoesNotRebuild() {
        val t = BlockListTracker()
        t.take { emptyList() }
        assertFalse(t.needsRebuild(emptyList()))
    }

    @Test
    fun aListThatArrivesAfterAnEmptyBuildRebuilds() {
        val t = BlockListTracker()
        t.take { emptyList() }
        assertTrue(t.needsRebuild(listOf(10123)))
    }

    @Test
    fun theSameListInAnotherOrderIsNotAChange() {
        val t = BlockListTracker()
        t.take { listOf(3, 1, 2) }
        assertFalse(t.needsRebuild(listOf(1, 2, 3)))
    }

    @Test
    fun removingAnAppIsAChange() {
        val t = BlockListTracker()
        t.take { listOf(1, 2) }
        assertTrue(t.needsRebuild(listOf(1)))
    }

    @Test
    fun aRebuildRecordsTheNewList() {
        val t = BlockListTracker()
        t.take { listOf(1) }
        assertTrue(t.needsRebuild(listOf(1, 2)))
        t.take { listOf(1, 2) }
        assertFalse(t.needsRebuild(listOf(1, 2)))
    }

    @Test
    fun takeReturnsWhatWasRead() {
        assertEquals(listOf(5, 6), BlockListTracker().take { listOf(5, 6) })
    }
}
