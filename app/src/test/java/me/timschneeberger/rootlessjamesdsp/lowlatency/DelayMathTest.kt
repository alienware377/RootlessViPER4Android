package me.timschneeberger.rootlessjamesdsp.lowlatency

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DelayMathTest {
    @Test
    fun `capture age is the time since the stamp less what has been read past it`() {
        // Frame 9000 was captured at t0; 30 ms later 10000 frames have been read,
        // 1000 past the stamp (20.83 ms at 48 kHz), so the newest read frame is 9.17 ms old.
        val t0 = 5_000_000_000L
        val age = DelayMath.captureAgeMs(10_000, 9_000, t0, t0 + 30_000_000L, 48_000)!!
        assertEquals(9.1667, age, 0.001)
    }

    @Test
    fun `a stamp from after the newest frame was captured counts as just captured`() {
        val t0 = 5_000_000_000L
        // The stamp is 2 ms newer than the frame we hold: the frame is 2 ms older than now minus nothing.
        val age = DelayMath.captureAgeMs(9_000, 9_096, t0, t0, 48_000)
        // 96 frames is 2 ms; the frame is 2 ms before the stamp, and the stamp is now.
        assertEquals(2.0, age!!, 1e-6)
    }

    @Test
    fun `readings that make no sense are dropped`() {
        val t0 = 5_000_000_000L
        assertNull(DelayMath.captureAgeMs(0, 100_000, t0, t0, 48_000))
        assertNull(DelayMath.captureAgeMs(100_000, 0, t0, t0, 48_000))
        assertNull(DelayMath.captureAgeMs(1, 1, t0, t0, 0))
    }

    @Test
    fun `the total needs both ends`() {
        assertEquals(42.0, DelayMath.totalMs(12.0, 30.0)!!, 1e-9)
        assertNull(DelayMath.totalMs(null, 30.0))
        assertNull(DelayMath.totalMs(12.0, null))
    }
}
