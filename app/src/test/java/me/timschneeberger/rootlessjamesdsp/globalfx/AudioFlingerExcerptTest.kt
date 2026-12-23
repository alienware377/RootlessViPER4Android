package me.timschneeberger.rootlessjamesdsp.globalfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFlingerExcerptTest {

    private val impl = "e0e6539b-1781-7261-676f-6d7573696340"
    private val spotify = 6624609

    private fun effectBlock(
        session: Int,
        name: String,
        uuid: String? = impl,
        type: String? = AudioFlingerExcerpt.DP_TYPE_UUID,
    ) = buildList {
        add("  1 effects for session $session")
        add("\tIn buffer                               Out buffer                                 Active tracks:")
        add("\t0xb400007238aed040 -> 0xb400007238b010a0   0xb400007238b010a0 -> 0xb400007238aed040   1")
        add("\tEffect ID 5020:")
        add("\t\tSession State Registered Internal Enabled Suspended:")
        add("\t\t$session   003   y          n        y       n")
        add("\t\tDescriptor:")
        uuid?.let { add("\t\t- UUID: $it") }
        type?.let { add("\t\t- TYPE: $it") }
        add("\t\t- apiVersion: 00020000")
        add("\t\t- name: $name")
        add("\t\t- implementor: The Android Open Source Project")
        add("\t\t1 Clients:")
        add("\t\t\t  Pid Priority Ctrl Locked client server")
        add("\t\t\t 21345 2147483647  yes   yes  0xb400007238b0d0c0 0xb400007238b050a0")
    }

    /** An output thread with Spotify's track, some filler, then the given chains, then a record thread. */
    private fun dump(chains: List<String>) = buildList {
        add("Output thread 0xb400007248a0f760 type 0 (MIXER):")
        add("  Thread name: AudioOut_D")
        add("  I/O handle: 13")
        add("  Standby: no")
        add("  Sample rate: 48000 Hz")
        add("  Output devices: AUDIO_DEVICE_OUT_SPEAKER (0x2)")
        add("  AudioStreamOut: 0xb4000072389d0c30 flags 0x6 (AUDIO_OUTPUT_FLAG_PRIMARY|AUDIO_OUTPUT_FLAG_FAST)")
        for (k in 0 until 30) add("  Timestamp stat $k")
        add("  2 Tracks of which 1 are active")
        add("    Type     Id Active Client(pid/uid) Session Port Id S  Flags   Format Chn mask  SRate")
        add("             45    yes  12001/10234    $spotify      61 A  0x000 00000005 00000003 48000")
        add("             46     no   1500/1041       401      62 I  0x000 00000001 00000003 48000")
        for (k in 0 until 30) add("  Mixer stat $k")
        add("  Effect Chains:")
        addAll(chains)
        for (k in 0 until 30) add("  Tail stat $k")
        add("Input thread 0xb400007248a1f000 type 3 (RECORD):")
        add("  Thread name: AudioIn_1E")
        add("  Standby: yes")
    }

    @Test
    fun theNameWithoutASpaceIsFound() {
        val r = AudioFlingerExcerpt.build(dump(effectBlock(spotify, "DynamicsProcessing", null, null)), null, emptySet())
        assertTrue(r.effectListed)
        assertTrue(r.text.contains("- name: DynamicsProcessing"))
        // The client table that says who has control comes with it.
        assertTrue(r.text.contains("21345 2147483647"))
    }

    @Test
    fun theNameWithASpaceIsStillFound() {
        val r = AudioFlingerExcerpt.build(dump(effectBlock(spotify, "Dynamics Processing", null, null)), null, emptySet())
        assertTrue(r.effectListed)
        assertTrue(r.text.contains("- name: Dynamics Processing"))
    }

    @Test
    fun theTypeIdAloneIsEnough() {
        val r = AudioFlingerExcerpt.build(dump(effectBlock(spotify, "Vendor DRC", uuid = "1234", type = AudioFlingerExcerpt.DP_TYPE_UUID.uppercase())), null, emptySet())
        assertTrue(r.effectListed)
        assertTrue(r.text.contains("- name: Vendor DRC"))
    }

    @Test
    fun theImplementationIdIsMatchedWhenGiven() {
        val block = effectBlock(spotify, "Vendor DRC", uuid = impl, type = "fa81dbde-588b-11ed-9b6a-0242ac120002")
        assertFalse(AudioFlingerExcerpt.build(dump(block), null, emptySet()).effectListed)
        assertTrue(AudioFlingerExcerpt.build(dump(block), impl.uppercase(), emptySet()).effectListed)
    }

    @Test
    fun noEffectAndNoTargetsGivesOnlyThreadHeaders() {
        // The other vendor effect from the first report, on a session nobody asked about.
        val block = effectBlock(401, "DAP_offload", uuid = "9d4921da-8225-4f29-aefa-39537a04bcaa",
            type = "fa81dbde-588b-11ed-9b6a-0242ac120002")
        val r = AudioFlingerExcerpt.build(dump(block), impl, emptySet())
        assertFalse(r.effectListed)
        assertFalse(r.text.contains("DAP_offload"))
        assertTrue(r.text.contains("Output thread 0xb400007248a0f760 type 0 (MIXER):"))
    }

    @Test
    fun anEmptyDumpGivesNothing() {
        val r = AudioFlingerExcerpt.build(emptyList(), impl, setOf(spotify))
        assertFalse(r.effectListed)
        assertEquals("", r.text)
    }

    @Test
    fun theSessionZeroChainIsKept() {
        val block = effectBlock(0, "DAP_offload", uuid = "9d4921da-8225-4f29-aefa-39537a04bcaa",
            type = "fa81dbde-588b-11ed-9b6a-0242ac120002")
        val r = AudioFlingerExcerpt.build(dump(block), impl, emptySet())
        assertFalse(r.effectListed)
        assertTrue(r.text.contains("1 effects for session 0"))
        assertTrue(r.text.contains("DAP_offload"))
    }

    @Test
    fun aTargetSessionsTrackLineIsKeptWithItsHeader() {
        val r = AudioFlingerExcerpt.build(dump(emptyList()), impl, setOf(spotify))
        assertTrue(r.text.contains("12001/10234    $spotify"))
        assertTrue(r.text.contains("Type     Id Active Client(pid/uid) Session"))
        // Another player's track is not.
        assertFalse(r.text.contains("1500/1041"))
    }

    @Test
    fun aTargetSessionsChainIsKeptEvenWithoutOurEffect() {
        val block = effectBlock(spotify, "Vendor EQ", uuid = "1111", type = "2222")
        val r = AudioFlingerExcerpt.build(dump(block), impl, setOf(spotify))
        assertFalse(r.effectListed)
        assertTrue(r.text.contains("- name: Vendor EQ"))
    }

    @Test
    fun threadHeadersAreSingleLines() {
        val r = AudioFlingerExcerpt.build(dump(effectBlock(spotify, "DynamicsProcessing")), impl, setOf(spotify))
        val text = r.text
        listOf("Thread name: AudioOut_D", "Standby: no", "Output devices:", "AudioStreamOut:", "2 Tracks of which 1 are active")
            .forEach { assertTrue(it, text.contains(it)) }
        // Nothing around them comes along.
        assertFalse(text.contains("I/O handle"))
        assertFalse(text.contains("Sample rate"))
        assertFalse(text.contains("Timestamp stat 10"))
        assertFalse(text.contains("Mixer stat 10"))
        assertFalse(text.contains("Tail stat 25"))
        // Nor the record thread's.
        assertFalse(text.contains("AudioIn_1E"))
        assertFalse(text.contains("Standby: yes"))
    }

    @Test
    fun gapsAreMarked() {
        val r = AudioFlingerExcerpt.build(dump(effectBlock(spotify, "DynamicsProcessing")), impl, emptySet())
        assertTrue(r.text.lines().first() == "  ...")
        assertTrue(r.text.lines().count { it == "  ..." } >= 2)
    }
}
