package me.timschneeberger.rootlessjamesdsp.liveprog

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveprogResultTargetTest {
    private val open = "/data/user/0/app/files/Liveprog/gainControl.eel"

    @Test
    fun matchesTheOpenScriptByFileName() {
        assertTrue(LiveprogResultTarget.concerns("gainControl.eel", open))
    }

    @Test
    fun ignoresResultsForOtherScripts() {
        assertFalse(LiveprogResultTarget.concerns("swapChannels.eel", open))
        // The editor shows the name without extension; the id carries it.
        assertFalse(LiveprogResultTarget.concerns("gainControl", open))
    }

    @Test
    fun resultsWithoutANameReachEveryEditor() {
        assertTrue(LiveprogResultTarget.concerns(null, open))
        assertTrue(LiveprogResultTarget.concerns("", open))
    }

    @Test
    fun noOpenScriptTakesOnlyUnnamedResults() {
        assertFalse(LiveprogResultTarget.concerns("gainControl.eel", null))
        assertTrue(LiveprogResultTarget.concerns(null, null))
    }
}
