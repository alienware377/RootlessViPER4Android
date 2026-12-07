package me.timschneeberger.rootlessjamesdsp.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RootCaptureFilterTest {
    private val own = 10_100

    @Test
    fun `without per app processing everything is taken and the list is ignored`() {
        val f = RootCaptureFilter.create(enhanced = false, allowlistMode = true, listed = listOf(10_200), ownUid = own)
        assertTrue(f.allowed.isEmpty())
        assertEquals(listOf(own), f.excluded)
    }

    @Test
    fun `a block list is left out, with this app`() {
        val f = RootCaptureFilter.create(true, false, listOf(10_200, 10_300), own)
        assertTrue(f.allowed.isEmpty())
        assertEquals(listOf(10_200, 10_300, own), f.excluded)
    }

    @Test
    fun `an allow list is the only thing taken`() {
        val f = RootCaptureFilter.create(true, true, listOf(10_200, 10_300), own)
        assertEquals(listOf(10_200, 10_300), f.allowed)
        assertTrue("a capture may not both match and exclude", f.excluded.isEmpty())
    }

    @Test
    fun `an empty allow list is not set up yet and takes everything`() {
        val f = RootCaptureFilter.create(true, true, emptyList(), own)
        assertTrue(f.allowed.isEmpty())
        assertEquals(listOf(own), f.excluded)
    }

    @Test
    fun `an allow list of only this app counts as empty`() {
        val f = RootCaptureFilter.create(true, true, listOf(own), own)
        assertTrue(f.allowed.isEmpty())
        assertEquals(listOf(own), f.excluded)
    }

    @Test
    fun `this app is never in the allowed list and doubles are dropped`() {
        val f = RootCaptureFilter.create(true, true, listOf(10_200, own, 10_200), own)
        assertEquals(listOf(10_200), f.allowed)
    }

    @Test
    fun `this app is excluded once even when it is on the block list`() {
        val f = RootCaptureFilter.create(true, false, listOf(own, 10_200), own)
        assertEquals(listOf(own, 10_200), f.excluded)
    }
}

class RootCaptureRateTest {
    @Test
    fun `the usual rates are kept`() {
        assertEquals(48000, RootCaptureRate.pick(48000))
        assertEquals(44100, RootCaptureRate.pick(44100))
    }

    @Test
    fun `a higher output rate is captured at 48 kHz`() {
        assertEquals(48000, RootCaptureRate.pick(96000))
        assertEquals(48000, RootCaptureRate.pick(192000))
    }

    @Test
    fun `a lower one is raised to what the engine supports`() {
        assertEquals(44100, RootCaptureRate.pick(32000))
        assertEquals(44100, RootCaptureRate.pick(16000))
    }

    @Test
    fun `an unknown or nonsense rate counts as 48 kHz`() {
        assertEquals(48000, RootCaptureRate.pick(null))
        assertEquals(48000, RootCaptureRate.pick(0))
        assertEquals(48000, RootCaptureRate.pick(-1))
    }
}
