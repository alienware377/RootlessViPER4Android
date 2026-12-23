package me.timschneeberger.rootlessjamesdsp.globalfx

import me.timschneeberger.rootlessjamesdsp.globalfx.EffectRecovery.Decision.GIVE_UP
import me.timschneeberger.rootlessjamesdsp.globalfx.EffectRecovery.Decision.RECREATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EffectRecoveryTest {

    private val min = 60_000L

    @Test
    fun aSingleDropIsRecovered() {
        val r = EffectRecovery()
        assertEquals(RECREATE, r.onDropped(10 * min))
        r.onRecreated(10 * min)
        assertEquals(1, r.recoveries)
        assertEquals(10 * min, r.lastDropMs)
        assertFalse(r.gaveUp)
        assertNull(r.gaveUpReason)
    }

    @Test
    fun aDropSoonAfterTheFirstSetupIsStillRecoveredOnce() {
        // An effect dropped soon after it was first made is still recovered once.
        val r = EffectRecovery()
        assertEquals(RECREATE, r.onDropped(13_000))
        r.onRecreated(13_000)
        assertFalse(r.gaveUp)
    }

    @Test
    fun droppedAgainRightAfterARecoveryGivesUp() {
        val r = EffectRecovery()
        assertEquals(RECREATE, r.onDropped(0))
        r.onRecreated(1_000)
        assertEquals(GIVE_UP, r.onDropped(21_000))
        assertTrue(r.gaveUp)
        assertTrue(r.gaveUpReason!!.contains("20s"))
        // And it stays given up, it does not loop.
        assertEquals(GIVE_UP, r.onDropped(5 * min))
        assertEquals(GIVE_UP, r.onRecreateFailed())
        assertEquals(1, r.recoveries)
    }

    @Test
    fun dropsFarApartKeepBeingRecovered() {
        val r = EffectRecovery()
        for (k in 0 until 10) {
            val t = k * 20 * min
            assertEquals("drop $k", RECREATE, r.onDropped(t))
            r.onRecreated(t)
        }
        assertEquals(10, r.recoveries)
    }

    @Test
    fun tooManyDropsInTheWindowGiveUp() {
        val r = EffectRecovery()
        // Each one lives past the quick-drop limit, but four in ten minutes is too many.
        for (k in 0 until 3) {
            assertEquals(RECREATE, r.onDropped(k * 2 * min))
            r.onRecreated(k * 2 * min)
        }
        assertEquals(GIVE_UP, r.onDropped(6 * min + 1))
        assertNotNull(r.gaveUpReason)
        assertTrue(r.gaveUpReason!!.contains("4 times"))
    }

    @Test
    fun failedRecreatesAreRetriedAFewTimes() {
        val r = EffectRecovery()
        assertEquals(RECREATE, r.onDropped(0))
        assertEquals(RECREATE, r.onRecreateFailed())
        assertEquals(RECREATE, r.onRecreateFailed())
        assertEquals(GIVE_UP, r.onRecreateFailed())
        assertTrue(r.gaveUp)
        assertEquals(0, r.recoveries)
    }

    @Test
    fun aSuccessfulRecreateClearsTheFailures() {
        val r = EffectRecovery()
        r.onDropped(0)
        r.onRecreateFailed()
        r.onRecreateFailed()
        r.onRecreated(20_000)
        // Long after, a new drop with new failures starts from zero.
        r.onDropped(30 * min)
        assertEquals(RECREATE, r.onRecreateFailed())
        assertEquals(RECREATE, r.onRecreateFailed())
    }

    @Test
    fun resetStartsOver() {
        val r = EffectRecovery()
        r.onDropped(0)
        r.onRecreated(0)
        r.onDropped(1_000)
        assertTrue(r.gaveUp)
        r.reset()
        assertFalse(r.gaveUp)
        // Straight after Take back, a drop is recovered again.
        assertEquals(RECREATE, r.onDropped(2_000))
        // The history of what happened stays for the check screen.
        assertEquals(1, r.recoveries)
        assertEquals(2_000, r.lastDropMs)
    }

    @Test
    fun onlyAPlainFailureMeansDead() {
        assertFalse(EffectRecovery.isDead(null))
        // Refused call (no control) and refused value: the effect is still there.
        assertFalse(EffectRecovery.isDead(UnsupportedOperationException("AudioEffect: invalid parameter operation")))
        assertFalse(EffectRecovery.isDead(IllegalArgumentException("AudioEffect: bad parameter value")))
        // What getParameter throws once the audio server is gone.
        assertTrue(EffectRecovery.isDead(RuntimeException("AudioEffect: set/get parameter error")))
        assertTrue(EffectRecovery.isDead(IllegalStateException("getParameter() called on uninitialized AudioEffect.")))
        // Not something a call into the effect throws.
        assertFalse(EffectRecovery.isDead(Exception("checked")))
    }
}
