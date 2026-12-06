package me.timschneeberger.rootlessjamesdsp.interop

import me.timschneeberger.rootlessjamesdsp.utils.Constants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveprogReloadTest {
    private val all = arrayOf(
        Constants.PREF_LIVEPROG, Constants.PREF_LIVEPROG2, Constants.PREF_LIVEPROG3, Constants.PREF_LIVEPROG4,
    )

    private val running = listOf(
        Constants.PREF_LIVEPROG to "/data/files/Liveprog/a.eel",
        Constants.PREF_LIVEPROG2 to "/data/files/Liveprog/b.eel",
        Constants.PREF_LIVEPROG3 to "",
        Constants.PREF_LIVEPROG4 to "/data/files/Liveprog/./c.eel",
    )

    @Test
    fun onlyTheSlotRunningTheFileIsReloaded() {
        assertArrayEquals(arrayOf(Constants.PREF_LIVEPROG2), LiveprogReload.pick("/data/files/Liveprog/b.eel", running))
        assertArrayEquals(arrayOf(Constants.PREF_LIVEPROG4), LiveprogReload.pick("/data/files/Liveprog/c.eel", running))
    }

    @Test
    fun aFileRunInTwoSlotsReloadsBoth() {
        val twice = running.map { if (it.first == Constants.PREF_LIVEPROG3) it.first to "/data/files/Liveprog/a.eel" else it }
        assertArrayEquals(
            arrayOf(Constants.PREF_LIVEPROG, Constants.PREF_LIVEPROG3),
            LiveprogReload.pick("/data/files/Liveprog/a.eel", twice),
        )
    }

    @Test
    fun onlySlotsThatRunTheFileAreCompiledWhenSwitchedOff() {
        assertEquals(listOf(Constants.PREF_LIVEPROG2), LiveprogReload.exact("/data/files/Liveprog/b.eel", running))
        assertEquals(emptyList<String>(), LiveprogReload.exact("/data/files/Liveprog/other.eel", running))
        assertEquals(emptyList<String>(), LiveprogReload.exact(null, running))
    }

    @Test
    fun anUnknownFileOrNoFileReloadsAllFour() {
        assertArrayEquals(all, LiveprogReload.pick(null, running))
        assertArrayEquals(all, LiveprogReload.pick("/data/files/Liveprog/other.eel", running))
        assertArrayEquals(all, LiveprogReload.pick("", running.map { it.first to "" }))
    }
}
