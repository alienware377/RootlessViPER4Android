package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.utils.ProfileCarryOver.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileCarryOverTest {
    private val car = "bluetooth_cc_dd"

    private fun decide(
        newId: String = car,
        legacyId: String? = "other",
        done: Set<String> = emptySet(),
        newHasData: Boolean = false,
        legacyHasData: Boolean = true,
    ) = ProfileCarryOver.decide(newId, legacyId, done, newHasData, legacyHasData)

    @Test
    fun `an output that used to share Unknown starts from it`() {
        assertEquals(Step.Copy("other"), decide())
        assertEquals(Step.Copy("other"), decide(newId = "usb_car_audio"))
    }

    @Test
    fun `an output that has settings of its own keeps them`() {
        assertEquals(Step.MarkDone, decide(newHasData = true))
    }

    @Test
    fun `nothing saved under Unknown means nothing to carry`() {
        assertEquals(Step.MarkDone, decide(legacyHasData = false))
    }

    @Test
    fun `it happens once per output`() {
        // Deleting the new profile afterwards must not bring Unknown back
        assertEquals(Step.None, decide(done = setOf(car)))
        // Another output still gets its turn
        assertEquals(Step.Copy("other"), decide(done = setOf("usb_dac")))
    }

    @Test
    fun `an output whose id did not change is left alone`() {
        assertEquals(Step.None, decide(newId = "other", legacyId = "other"))
        assertEquals(Step.None, decide(newId = "speaker", legacyId = "speaker"))
        assertEquals(Step.None, decide(legacyId = null))
    }

    @Test
    fun `another real output's settings are never copied`() {
        // With two of a kind connected, older versions took the first one
        assertEquals(Step.None, decide(legacyId = "bluetooth_aa_bb"))
        assertEquals(Step.None, decide(legacyId = "speaker"))
    }

    @Test
    fun `the processing choice follows`() {
        assertEquals(setOf("other", car), ProfileCarryOver.offAfterCopy(setOf("other"), "other", car))
        assertEquals(setOf("speaker"), ProfileCarryOver.offAfterCopy(setOf("speaker"), "other", car))
    }

    @Test
    fun `the list of handled outputs comes back as saved`() {
        val done = setOf(car, "usb_dac")
        assertEquals(done, ProfileCarryOver.decodeDone(ProfileCarryOver.encodeDone(done)))
        // Sorted, so an unchanged list gives the same text
        assertEquals("""["bluetooth_cc_dd","usb_dac"]""", ProfileCarryOver.encodeDone(setOf("usb_dac", car)))
        assertEquals(emptySet<String>(), ProfileCarryOver.decodeDone(null))
        assertEquals(emptySet<String>(), ProfileCarryOver.decodeDone("not json"))
    }
}
