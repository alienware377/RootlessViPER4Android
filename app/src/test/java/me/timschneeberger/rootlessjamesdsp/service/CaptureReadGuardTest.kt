package me.timschneeberger.rootlessjamesdsp.service

import me.timschneeberger.rootlessjamesdsp.service.CaptureReadGuard.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureReadGuardTest {
    private val dead = -6 // AudioRecord.ERROR_DEAD_OBJECT

    @Test
    fun aFullReadIsProcessedInFull() {
        val g = CaptureReadGuard()
        assertEquals(Verdict.Process, g.onRead(8192, 8192))
        assertEquals(8192, g.validSamples)
    }

    @Test
    fun aShortReadKeepsOnlyWhatArrived() {
        val g = CaptureReadGuard()
        assertEquals(Verdict.Process, g.onRead(3000, 8192))
        assertEquals(3000, g.validSamples)
    }

    @Test
    fun deadObjectNeverProcessesTheOldBuffer() {
        val g = CaptureReadGuard()
        repeat(20) {
            val v = g.onRead(dead, 8192)
            assertTrue(v != Verdict.Process)
        }
    }

    @Test
    fun errorsEscalateFromWaitToRebuildToGiveUp() {
        val g = CaptureReadGuard()
        val seen = ArrayList<Verdict>()
        repeat(8) { seen += g.onRead(dead, 8192) }
        assertEquals(
            listOf(Verdict.Wait, Verdict.Wait, Verdict.Rebuild, Verdict.Rebuild,
                Verdict.Rebuild, Verdict.Rebuild, Verdict.Rebuild, Verdict.GiveUp),
            seen,
        )
    }

    @Test
    fun everyFailureHasAPauseSoTheLoopCannotSpin() {
        val g = CaptureReadGuard()
        var total = 0L
        repeat(7) {
            g.onRead(dead, 8192)
            assertTrue("pause ${g.pauseMs} after failure ${it + 1}", g.pauseMs > 0)
            total += g.pauseMs
        }
        // The capture is given up on after a couple of seconds, not retried forever
        assertTrue(total in 1_000..5_000)
    }

    @Test
    fun rebuildPausesGrowAndAreCapped() {
        val g = CaptureReadGuard()
        val pauses = ArrayList<Long>()
        repeat(7) {
            g.onRead(dead, 8192)
            pauses += g.pauseMs
        }
        assertEquals(listOf(20L, 20L, 100L, 200L, 400L, 800L, 1000L), pauses)
    }

    @Test
    fun aGoodReadClearsTheCount() {
        val g = CaptureReadGuard()
        repeat(6) { g.onRead(dead, 8192) }
        assertEquals(Verdict.Process, g.onRead(8192, 8192))
        assertEquals(Verdict.Wait, g.onRead(dead, 8192))
    }

    @Test
    fun anEmptyReadIsTreatedLikeAnErrorSoItCannotSpinEither() {
        val g = CaptureReadGuard()
        assertEquals(Verdict.Wait, g.onRead(0, 8192))
        assertTrue(g.pauseMs > 0)
    }
}
