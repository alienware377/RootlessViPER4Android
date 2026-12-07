package me.timschneeberger.rootlessjamesdsp.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentCaptureWatchTest {
    private fun SilentCaptureWatch.feed(silent: Boolean, ms: Long, playing: Boolean, asked: IntArray? = null): Boolean =
        onBlock(silent, ms) { asked?.let { it[0]++ }; playing }

    @Test
    fun `silence while something plays is reported once after the threshold`() {
        val w = SilentCaptureWatch(thresholdMs = 1000, recheckMs = 500)
        var told = 0
        repeat(30) { if (w.feed(true, 100, playing = true)) told++ }
        assertEquals(1, told)
    }

    @Test
    fun `nothing is said before the threshold`() {
        val w = SilentCaptureWatch(thresholdMs = 1000, recheckMs = 500)
        repeat(9) { assertFalse(w.feed(true, 100, playing = true)) }
        assertTrue(w.feed(true, 100, playing = true))
    }

    @Test
    fun `a paused player is not blamed and is asked about only now and then`() {
        val w = SilentCaptureWatch(thresholdMs = 1000, recheckMs = 500)
        val asked = intArrayOf(0)
        repeat(40) { assertFalse(w.feed(true, 100, playing = false, asked = asked)) }
        // 4 s of silence: first look at 1 s, then every 0.5 s, not every block
        assertTrue(asked[0] in 5..8)
    }

    @Test
    fun `it speaks up when the player starts after a long silence`() {
        val w = SilentCaptureWatch(thresholdMs = 1000, recheckMs = 500)
        repeat(20) { assertFalse(w.feed(true, 100, playing = false)) }
        var told = false
        repeat(10) { if (w.feed(true, 100, playing = true)) told = true }
        assertTrue(told)
    }

    @Test
    fun `any sound starts the count again`() {
        val w = SilentCaptureWatch(thresholdMs = 1000, recheckMs = 500)
        repeat(8) { assertFalse(w.feed(true, 100, playing = true)) }
        assertFalse(w.feed(false, 100, playing = true))
        repeat(9) { assertFalse(w.feed(true, 100, playing = true)) }
        assertTrue(w.feed(true, 100, playing = true))
    }

    @Test
    fun `audible sound is never asked about`() {
        val w = SilentCaptureWatch(thresholdMs = 1000, recheckMs = 500)
        val asked = intArrayOf(0)
        repeat(100) { assertFalse(w.feed(false, 100, playing = true, asked = asked)) }
        assertEquals(0, asked[0])
    }

    @Test
    fun `silence is judged on every sample of a block`() {
        assertTrue(SilentCaptureWatch.isSilent(FloatArray(8), 8))
        assertTrue(SilentCaptureWatch.isSilent(floatArrayOf(0f, 1e-9f, -1e-9f, 0f), 4))
        assertFalse(SilentCaptureWatch.isSilent(floatArrayOf(0f, 0f, 0f, 0.001f), 4))
        assertTrue("only the valid part counts", SilentCaptureWatch.isSilent(floatArrayOf(0f, 0f, 0.5f, 0.5f), 2))
        assertTrue(SilentCaptureWatch.isSilent(ShortArray(8), 8))
        assertFalse(SilentCaptureWatch.isSilent(shortArrayOf(0, 0, 0, 1), 4))
    }
}
