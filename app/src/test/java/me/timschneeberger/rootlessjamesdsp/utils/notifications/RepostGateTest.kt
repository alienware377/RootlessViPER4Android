package me.timschneeberger.rootlessjamesdsp.utils.notifications

import me.timschneeberger.rootlessjamesdsp.utils.notifications.RepostGate.Content
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RepostGateTest {
    private val idle = Content("Processing", "Idle")
    private val playing = Content("Processing", "Spotify")

    @Test
    fun theFirstPostAlwaysGoesThrough() {
        assertTrue(RepostGate().shouldPost(idle, 1_000))
    }

    @Test
    fun anIdenticalPostIsSkipped() {
        val gate = RepostGate()
        assertTrue(gate.shouldPost(idle, 1_000))
        assertFalse(gate.shouldPost(idle, 1_050))
        assertFalse(gate.shouldPost(idle, 20_000))
    }

    @Test
    fun aChangeInAnyFieldGoesThrough() {
        val gate = RepostGate()
        assertTrue(gate.shouldPost(idle, 0))
        assertTrue(gate.shouldPost(playing, 10))
        assertTrue(gate.shouldPost(playing.copy(recording = true), 20))
        assertTrue(gate.shouldPost(playing.copy(recording = true, shizuku = true), 30))
        assertTrue(gate.shouldPost(playing.copy(title = "Recording"), 40))
    }

    @Test
    fun aNewLanguageGoesThroughWithTheSameText() {
        val gate = RepostGate()
        assertTrue(gate.shouldPost(idle.copy(locales = "en-US"), 0))
        assertTrue(gate.shouldPost(idle.copy(locales = "de-DE"), 10))
        assertFalse(gate.shouldPost(idle.copy(locales = "de-DE"), 20))
    }

    @Test
    fun goingBackToEarlierTextPostsAgain() {
        val gate = RepostGate()
        gate.shouldPost(idle, 0)
        gate.shouldPost(playing, 10)
        assertTrue(gate.shouldPost(idle, 20))
    }

    @Test
    fun anOldIdenticalPostIsRefreshed() {
        val gate = RepostGate(refreshAfterMs = 60_000)
        assertTrue(gate.shouldPost(idle, 0))
        assertFalse(gate.shouldPost(idle, 59_999))
        assertTrue(gate.shouldPost(idle, 60_001))
        // The refresh counts as a post
        assertFalse(gate.shouldPost(idle, 60_100))
    }

    @Test
    fun forgetLetsTheSameContentThrough() {
        val gate = RepostGate()
        gate.shouldPost(idle, 0)
        gate.forget()
        assertTrue(gate.shouldPost(idle, 10))
    }

    @Test
    fun aClockThatWentBackwardsDoesNotSuppressForever() {
        val gate = RepostGate()
        gate.shouldPost(idle, 100_000)
        assertTrue(gate.shouldPost(idle, 5))
    }

    @Test
    fun countsOnlyTheRealPostsForABurst() {
        val gate = RepostGate()
        val burst = listOf(idle, playing, playing, playing, idle, idle)
        val posted = burst.count { gate.shouldPost(it, 1_000) }
        assertEquals(3, posted)
    }
}
