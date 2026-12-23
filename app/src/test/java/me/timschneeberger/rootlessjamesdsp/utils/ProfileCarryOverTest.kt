package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.utils.ProfileCarryOver.State
import me.timschneeberger.rootlessjamesdsp.utils.ProfileCarryOver.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProfileCarryOverTest {
    private val car = "bluetooth_cc_dd"
    private val open = State(open = true)

    private fun decide(
        newId: String = car,
        legacyId: String? = "other",
        state: State = open,
        newHasData: Boolean = false,
        legacyHasData: Boolean = true,
    ) = ProfileCarryOver.decide(newId, legacyId, state, newHasData, legacyHasData)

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
        assertEquals(Step.None, decide(state = open.copy(done = setOf(car))))
        // Another output still gets its turn
        assertEquals(Step.Copy("other"), decide(state = open.copy(done = setOf("usb_dac"))))
    }

    @Test
    fun `an output whose id did not change is left alone`() {
        assertEquals(Step.None, decide(newId = "other", legacyId = "other"))
        assertEquals(Step.None, decide(newId = "speaker", legacyId = "speaker"))
        assertEquals(Step.None, decide(legacyId = null))
    }

    private val buds = "bluetooth_aa_bb"

    @Test
    fun `another output's settings are only copied when an older version saved them`() {
        // Not saved before the update: what this version saved there is that output's own
        assertEquals(Step.None, decide(legacyId = buds))
        assertEquals(Step.None, decide(legacyId = "speaker"))
        // With two of a kind connected, older versions saved under the first one
        val older = State(open = false, older = setOf(buds))
        assertEquals(Step.Copy(buds), decide(legacyId = buds, state = older))
        assertEquals(Step.MarkDone, decide(legacyId = buds, state = older, newHasData = true))
        assertEquals(Step.MarkDone, decide(legacyId = buds, state = older, legacyHasData = false))
        assertEquals(Step.None, decide(legacyId = buds, state = older.copy(done = setOf(car))))
        // Not looked at yet counts as closed here too
        assertEquals(Step.None, decide(legacyId = buds, state = older.copy(open = null)))
        // "Unknown" still goes by its own flag
        assertEquals(Step.None, decide(state = State(open = false, older = setOf("other"))))
    }

    @Test
    fun `nothing is carried unless an older version left settings behind`() {
        assertEquals(Step.None, decide(state = State(open = false)))
        // Not looked at yet counts as closed
        assertEquals(Step.None, decide(state = State()))
    }

    @Test
    fun `the first start settles it once`() {
        // Fresh install: nothing under Unknown yet, and whatever this version
        // saves there later is never carried
        assertEquals(State(open = false), ProfileCarryOver.settled(null, sharedHasData = false))
        // Update from a version that used Unknown
        assertEquals(State(open = true), ProfileCarryOver.settled(null, sharedHasData = true))
        // Already settled: later starts change nothing
        val closed = State(open = false)
        assertEquals(closed, ProfileCarryOver.settled(closed, sharedHasData = true))
        assertEquals(open, ProfileCarryOver.settled(open, sharedHasData = false))
    }

    @Test
    fun `the first start lists the other outputs an older version saved`() {
        assertEquals(State(open = false, older = setOf(buds, "speaker")),
            ProfileCarryOver.settled(null, sharedHasData = false, saved = setOf(buds, "speaker")))
        // Unknown has its flag and is not listed
        assertEquals(State(open = true, older = setOf(buds)),
            ProfileCarryOver.settled(null, sharedHasData = true, saved = setOf(buds, "other")))
        // Already settled: outputs saved since are not old
        val settled = State(open = false, older = setOf(buds))
        assertEquals(settled, ProfileCarryOver.settled(settled, sharedHasData = false, saved = setOf(buds, car)))
        // A backup from before is looked at anew
        assertEquals(State(open = null, done = setOf(car)),
            ProfileCarryOver.afterOldBackup(settled.copy(done = setOf(car))))
    }

    @Test
    fun `a backup from before brings Unknown back to be looked at again`() {
        val state = State(open = false, done = setOf(car))
        val reopened = ProfileCarryOver.afterOldBackup(state)
        assertEquals(State(open = null, done = setOf(car)), reopened)
        assertEquals(State(open = true, done = setOf(car)), ProfileCarryOver.settled(reopened, sharedHasData = true))
        // A clean restore already removed the file
        assertNull(ProfileCarryOver.afterOldBackup(null))
    }

    @Test
    fun `the processing choice follows`() {
        assertEquals(setOf("other", car), ProfileCarryOver.offAfterCopy(setOf("other"), "other", car))
        assertEquals(setOf("speaker"), ProfileCarryOver.offAfterCopy(setOf("speaker"), "other", car))
    }

    @Test
    fun `the state comes back as saved`() {
        val state = State(open = true, done = setOf("usb_dac", car))
        assertEquals(state, ProfileCarryOver.decodeState(ProfileCarryOver.encodeState(state)))
        // Sorted, so an unchanged state gives the same text
        assertEquals("""{"open":true,"done":["bluetooth_cc_dd","usb_dac"]}""", ProfileCarryOver.encodeState(state))
        val older = state.copy(older = setOf(car, buds))
        assertEquals(older, ProfileCarryOver.decodeState(ProfileCarryOver.encodeState(older)))
        assertEquals("""{"open":true,"done":["bluetooth_cc_dd","usb_dac"],"older":["bluetooth_aa_bb","bluetooth_cc_dd"]}""",
            ProfileCarryOver.encodeState(older))
        assertEquals(State(open = false), ProfileCarryOver.decodeState("""{"open":false}"""))
        assertNull(ProfileCarryOver.decodeState(null))
        // An empty file was cut short while it was written: settled, and closed
        assertEquals(State(open = false), ProfileCarryOver.decodeState(""))
        // Unreadable text never lets anything be copied
        assertEquals(State(open = false), ProfileCarryOver.decodeState("not json"))
        assertEquals(State(open = false), ProfileCarryOver.decodeState("""["bluetooth_cc_dd"]"""))
    }

    private class FakeStore(var state: String?, val withData: MutableSet<String>) : ProfileCarryOver.Store {
        val copies = mutableListOf<Pair<String, String>>()
        var writes = 0
        var active: String? = null
        override fun activeId() = active
        override fun readState() = state
        override fun writeState(json: String) { state = json; writes++ }
        override fun hasData(id: String) = id in withData
        override fun savedIds() = withData.toSet()
        override fun copy(from: String, to: ProfileManager.Profile) {
            copies += from to to.id
            withData += to.id
        }
    }

    private val carProfile = ProfileManager.Profile("Car (Bluetooth)", car, "BLUETOOTH")

    @Test
    fun `a copy gives the output its settings and marks it handled`() {
        val store = FakeStore(ProfileCarryOver.encodeState(open), mutableSetOf("other"))
        assertEquals(Step.Copy("other"), ProfileCarryOver.run(store, carProfile, "other"))
        assertEquals(listOf("other" to car), store.copies)
        assertEquals(setOf(car), ProfileCarryOver.decodeState(store.state)!!.done)
        // Next time nothing happens
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, "other"))
        assertEquals(1, store.copies.size)
        assertEquals(1, store.writes)
    }

    @Test
    fun `an output with data of its own is only marked handled`() {
        val store = FakeStore(ProfileCarryOver.encodeState(open), mutableSetOf("other", car))
        assertEquals(Step.MarkDone, ProfileCarryOver.run(store, carProfile, "other"))
        assertTrue(store.copies.isEmpty())
        assertEquals(State(open = true, done = setOf(car)), ProfileCarryOver.decodeState(store.state))
    }

    @Test
    fun `nothing is written when nothing is due`() {
        for (state in listOf(null, ProfileCarryOver.encodeState(State(open = false)), "not json", "")) {
            val store = FakeStore(state, mutableSetOf("other"))
            assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, "other"))
            assertTrue(store.copies.isEmpty())
            assertEquals(0, store.writes)
        }
        val store = FakeStore(ProfileCarryOver.encodeState(open), mutableSetOf("other"))
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, "bluetooth_aa_bb"))
        assertEquals(0, store.writes)
    }

    @Test
    fun `settling runs once`() {
        val store = FakeStore(null, mutableSetOf())
        ProfileCarryOver.settle(store)
        assertEquals(State(open = false), ProfileCarryOver.decodeState(store.state))
        // Unknown saved by this version later on does not open it
        store.withData += "other"
        ProfileCarryOver.settle(store)
        assertEquals(1, store.writes)
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, "other"))
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakePower(val off: MutableSet<String> = mutableSetOf()) : ProfileCarryOver.Power {
        override fun isOn(id: String) = id !in off
        override fun copyChoice(from: String, to: String) {
            val next = ProfileCarryOver.offAfterCopy(off.toSet(), from, to)
            off.clear()
            off.addAll(next)
        }
    }

    private class FakeLinks(val links: MutableMap<String, String> = mutableMapOf()) : ProfileCarryOver.Links {
        override fun isLinked(id: String) = id in links
        override fun copyLink(from: String, to: String) {
            val next = PresetLinks.copied(links.toMap(), from, listOf(to))
            links.clear()
            links.putAll(next)
        }
    }

    private fun files(power: FakePower = FakePower(), links: FakeLinks = FakeLinks()) =
        ProfileCarryOver.Files(tmp.root, power, links)

    private fun saveOwn(id: String, tar: String? = "tar of $id") {
        val dir = File(tmp.root, id).apply { mkdirs() }
        ProfileManager.Profile(id, id, "OTHER").save(File(dir, ProfileManager.FILE_PROFILE))
        if (tar != null)
            File(dir, ProfileManager.FILE_PROFILE_PRESET).writeText(tar)
    }

    @Test
    fun `any saved choice counts as data`() {
        val power = FakePower()
        val links = FakeLinks()
        val store = files(power, links)
        assertFalse(store.hasData(car))

        power.off += car
        assertTrue(store.hasData(car))
        power.off.clear()

        links.links[car] = "Bass.tar"
        assertTrue(store.hasData(car))
        links.links.clear()

        File(tmp.root, car).mkdirs()
        assertFalse(store.hasData(car))
        File(tmp.root, "$car/${ProfileManager.FILE_PROFILE_PRESET}").writeText("x")
        assertTrue(store.hasData(car))
        File(tmp.root, "$car/${ProfileManager.FILE_PROFILE_PRESET}").delete()
        File(tmp.root, "$car/${ProfileManager.FILE_PROFILE}").writeText("{}")
        assertTrue(store.hasData(car))
    }

    @Test
    fun `an update carries settings, processing choice and link to the new output`() {
        saveOwn("other")
        val power = FakePower(mutableSetOf("other"))
        val links = FakeLinks(mutableMapOf("other" to "Car.tar"))
        val store = files(power, links)

        ProfileCarryOver.settle(store)
        assertEquals(Step.Copy("other"), ProfileCarryOver.run(store, carProfile, "other"))

        val dir = File(tmp.root, car)
        assertEquals("tar of other", File(dir, ProfileManager.FILE_PROFILE_PRESET).readText())
        assertEquals(carProfile, ProfileManager.Profile.from(File(dir, ProfileManager.FILE_PROFILE)))
        assertFalse(power.isOn(car))
        assertEquals("Car.tar", links.links[car])
        // The old profile stays as it was
        assertEquals("tar of other", File(tmp.root, "other/${ProfileManager.FILE_PROFILE_PRESET}").readText())
        assertFalse(power.isOn("other"))
        assertEquals("Car.tar", links.links["other"])
        assertEquals(State(open = true, done = setOf(car)),
            ProfileCarryOver.decodeState(File(tmp.root, ProfileCarryOver.FILE_STATE).readText()))

        // Deleting the new profile later does not bring Unknown back
        dir.deleteRecursively()
        power.off -= car
        links.links -= car
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, "other"))
        assertFalse(dir.exists())
    }

    @Test
    fun `an Unknown with only a processing choice still carries it`() {
        val power = FakePower(mutableSetOf("other"))
        val store = files(power)
        ProfileCarryOver.settle(store)
        assertEquals(Step.Copy("other"), ProfileCarryOver.run(store, carProfile, "other"))
        assertFalse(power.isOn(car))
        // No settings to copy, so the output starts from defaults
        assertFalse(File(tmp.root, "$car/${ProfileManager.FILE_PROFILE_PRESET}").exists())
        assertTrue(File(tmp.root, "$car/${ProfileManager.FILE_PROFILE}").isFile)
    }

    @Test
    fun `a new output that already has anything keeps it`() {
        saveOwn("other")
        saveOwn(car, tar = "own tar")
        val store = files()
        ProfileCarryOver.settle(store)
        assertEquals(Step.MarkDone, ProfileCarryOver.run(store, carProfile, "other"))
        assertEquals("own tar", File(tmp.root, "$car/${ProfileManager.FILE_PROFILE_PRESET}").readText())

        // Only a link of its own is enough too
        val usb = ProfileManager.Profile("DAC (USB)", "usb_dac", "USB")
        val links = FakeLinks(mutableMapOf("usb_dac" to "Flat.tar"))
        val linked = files(links = links)
        assertEquals(Step.MarkDone, ProfileCarryOver.run(linked, usb, "other"))
        assertFalse(File(tmp.root, "usb_dac").exists())
        assertEquals("Flat.tar", links.links["usb_dac"])
    }

    @Test
    fun `settling counts Unknown that was playing`() {
        val store = FakeStore(null, mutableSetOf())
        store.active = "other"
        ProfileCarryOver.settle(store)
        assertEquals(State(open = true), ProfileCarryOver.decodeState(store.state))

        val other = FakeStore(null, mutableSetOf())
        other.active = "speaker"
        ProfileCarryOver.settle(other)
        // An output playing at the update was saved by the older version too
        assertEquals(State(open = false, older = setOf("speaker")), ProfileCarryOver.decodeState(other.state))
    }

    @Test
    fun `an Unknown that was playing at the update is carried as it sounds`() {
        // Older versions saved settings only when leaving an output, so the
        // folder of the one playing is still empty
        File(tmp.root, "other").mkdirs()
        ProfileManager.Profile("Unknown", "other", "OTHER").save(File(tmp.root, ProfileManager.FILE_PROFILE))
        val store = files()
        assertEquals("other", store.activeId())
        assertFalse(store.hasData("other"))

        ProfileCarryOver.settle(store)
        assertEquals(State(open = true),
            ProfileCarryOver.decodeState(File(tmp.root, ProfileCarryOver.FILE_STATE).readText()))

        // The first change of output stores what is playing under Unknown
        saveOwn("other", tar = "playing")
        assertEquals(Step.Copy("other"), ProfileCarryOver.run(store, carProfile, "other"))
        assertEquals("playing", File(tmp.root, "$car/${ProfileManager.FILE_PROFILE_PRESET}").readText())
    }

    @Test
    fun `no saved active output reads as none`() {
        assertNull(files().activeId())
        File(tmp.root, ProfileManager.FILE_PROFILE).writeText("not json")
        assertNull(files().activeId())
    }

    @Test
    fun `the state file is replaced whole`() {
        val store = files()
        val file = File(tmp.root, ProfileCarryOver.FILE_STATE)
        assertNull(store.readState())
        store.writeState(ProfileCarryOver.encodeState(open))
        store.writeState(ProfileCarryOver.encodeState(open.copy(done = setOf(car))))
        assertEquals(open.copy(done = setOf(car)), ProfileCarryOver.decodeState(file.readText()))
        // Nothing is left next to it
        assertEquals(listOf(ProfileCarryOver.FILE_STATE), tmp.root.list()!!.toList())
    }

    @Test
    fun `a state file cut short or unreadable counts as closed`() {
        saveOwn("other")
        val file = File(tmp.root, ProfileCarryOver.FILE_STATE)
        file.writeText("")
        val store = files()
        // Not settled anew, which would find this version's Unknown and open it
        ProfileCarryOver.settle(store)
        assertEquals("", file.readText())
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, "other"))
        assertFalse(File(tmp.root, car).exists())

        file.delete()
        file.mkdirs()
        assertEquals("", store.readState())
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, "other"))
        assertFalse(File(tmp.root, car).exists())
    }

    @Test
    fun `an output that used to share another one's profile starts from it`() {
        // Buds and a car: older versions saved what played under the buds
        saveOwn(buds, tar = "tar of buds")
        saveOwn("speaker")
        val power = FakePower(mutableSetOf(buds))
        val store = files(power)
        ProfileCarryOver.settle(store)
        assertEquals(State(open = false, older = setOf(buds, "speaker")),
            ProfileCarryOver.decodeState(store.readState()))

        assertEquals(Step.Copy(buds), ProfileCarryOver.run(store, carProfile, buds))
        assertEquals("tar of buds", File(tmp.root, "$car/${ProfileManager.FILE_PROFILE_PRESET}").readText())
        assertFalse(power.isOn(car))
        // The buds keep theirs, and it happens once
        assertEquals("tar of buds", File(tmp.root, "$buds/${ProfileManager.FILE_PROFILE_PRESET}").readText())
        File(tmp.root, car).deleteRecursively()
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, buds))
        assertFalse(File(tmp.root, car).exists())
    }

    @Test
    fun `an output with a profile of its own is never overwritten from another one`() {
        saveOwn(buds, tar = "tar of buds")
        saveOwn(car, tar = "tar of car")
        val store = files()
        ProfileCarryOver.settle(store)
        assertEquals(Step.MarkDone, ProfileCarryOver.run(store, carProfile, buds))
        assertEquals("tar of car", File(tmp.root, "$car/${ProfileManager.FILE_PROFILE_PRESET}").readText())
    }

    @Test
    fun `outputs saved by this version are never carried to another one`() {
        val store = files()
        ProfileCarryOver.settle(store)
        saveOwn(buds)
        ProfileCarryOver.settle(store)
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, buds))
        assertFalse(File(tmp.root, car).exists())
    }

    @Test
    fun `a fresh install never carries anything`() {
        val store = files()
        ProfileCarryOver.settle(store)
        // This version saves the earpiece under Unknown, then a car comes on
        saveOwn("other")
        ProfileCarryOver.settle(store)
        assertEquals(Step.None, ProfileCarryOver.run(store, carProfile, "other"))
        assertFalse(File(tmp.root, car).exists())
    }
}
