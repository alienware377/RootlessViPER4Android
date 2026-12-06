package me.timschneeberger.rootlessjamesdsp.interop

import org.junit.Assert.assertEquals
import org.junit.Test

class RateReportGateTest {
    @Test
    fun ratesAreAnnouncedUntilTheCloseAndTheCloseSaysZero() {
        val sent = ArrayList<Float>()
        val gate = RateReportGate { sent += it }
        gate.publish(48000f)
        gate.close()
        assertEquals(listOf(48000f, 0f), sent)
    }

    @Test
    fun aRateThatFinishesAfterTheCloseIsDropped() {
        val sent = ArrayList<Float>()
        val gate = RateReportGate { sent += it }
        gate.close()
        gate.publish(44100f)
        assertEquals(listOf(0f), sent)
    }
}
