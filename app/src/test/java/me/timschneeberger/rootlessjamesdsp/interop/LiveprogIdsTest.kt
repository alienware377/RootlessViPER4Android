package me.timschneeberger.rootlessjamesdsp.interop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LiveprogIdsTest {
    private val slots = 0..LiveprogIds.EXTRA_SLOTS

    private val hal: String by lazy {
        listOf("src/main/cpp/hal/JamesDspHalEffect.cpp", "app/src/main/cpp/hal/JamesDspHalEffect.cpp")
            .map(::File).first { it.isFile }.readText()
    }

    @Test
    fun `each card uses the ids the module answers to`() {
        assertEquals(listOf(1213, 1214, 1215, 1216), slots.map(LiveprogIds::enable))
        assertEquals(listOf(10010, 10012, 10013, 10014), slots.map(LiveprogIds::commit))
        assertEquals(listOf(25002, 25005, 25006, 25007), slots.map(LiveprogIds::hashWrite))
        assertEquals(listOf(30002, 30005, 30006, 30007), slots.map(LiveprogIds::hashRead))
        assertEquals(listOf(30010, 30011, 30012, 30013), slots.map(LiveprogIds::result))
    }

    @Test
    fun `no card uses the head set's ids`() {
        for (slot in slots) {
            assertTrue(LiveprogIds.commit(slot) != 10011)
            assertTrue(LiveprogIds.hashWrite(slot) != 25004)
            assertTrue(LiveprogIds.hashRead(slot) != 30004)
        }
    }

    @Test
    fun `the module handles every one of those ids`() {
        for (slot in slots) {
            assertTrue("commit ${LiveprogIds.commit(slot)}", hal.contains("case ${LiveprogIds.commit(slot)}:"))
            assertTrue("hash ${LiveprogIds.hashRead(slot)}", hal.contains("case ${LiveprogIds.hashRead(slot)}:"))
            assertTrue("result ${LiveprogIds.result(slot)}", hal.contains("case ${LiveprogIds.result(slot)}:"))
        }
        // The module turns a commit back into its slot, and stores the hashes
        // and the extra cards' switches by range.
        assertTrue(hal.contains("const int slot = id - 10011;"))
        assertTrue(hal.contains("id >= 25000 && id <= 25007"))
        assertTrue(hal.contains("data = c->hashSlot[cmd - 30000]"))
        assertTrue(hal.contains("data = c->lastLiveprogRc[cmd - 30010]"))
        assertTrue(hal.contains("id >= 1214 && id <= 1216 && !c->haveLiveprogSlot[id - 1214]"))
        assertFalse(hal.contains("case 10015:"))
    }

    @Test
    fun `each card's hash is kept only for its own script, and read back from the same place`() {
        // The module keeps hash 25000+i only while loaded[i] holds.
        val loaded = Regex("""const bool loaded\[8\] = \{([^}]*)\}""").find(hal)!!.groupValues[1]
            .split(',').map { it.trim() }
        assertEquals(8, loaded.size)
        for (slot in slots) {
            val i = LiveprogIds.hashWrite(slot) - 25000
            assertEquals("c->liveprogLastOk[$slot]", loaded[i])
            assertEquals(i, LiveprogIds.hashRead(slot) - 30000)
        }
    }
}
