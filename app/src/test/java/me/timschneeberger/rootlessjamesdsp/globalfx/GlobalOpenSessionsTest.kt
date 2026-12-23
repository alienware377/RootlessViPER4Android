package me.timschneeberger.rootlessjamesdsp.globalfx

import me.timschneeberger.rootlessjamesdsp.globalfx.GlobalMode.BroadcastEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class GlobalOpenSessionsTest {

    private val own = "me.timschneeberger.rootlessjamesdsp"
    private val now = 10_000_000L

    private fun open(agoMs: Long, pkg: String?, session: Int) = BroadcastEntry(now - agoMs, true, pkg, session, 0)
    private fun close(agoMs: Long, pkg: String?, session: Int) = BroadcastEntry(now - agoMs, false, pkg, session, 0)

    @Test
    fun anOpenPlayerIsReplayed() {
        val got = GlobalMode.openSessions(listOf(open(14_000, "com.spotify.music", 6624609)), now, own)
        assertEquals(listOf(6624609), got.map { it.session })
    }

    @Test
    fun aPlayerThatSaidGoodbyeIsNot() {
        // Newest first: the close came after the open.
        val got = GlobalMode.openSessions(listOf(
            close(5_000, "com.spotify.music", 6624609),
            open(60_000, "com.spotify.music", 6624609),
        ), now, own)
        assertEquals(emptyList<Int>(), got.map { it.session })
    }

    @Test
    fun onlyTheNewestWordPerSessionCounts() {
        val got = GlobalMode.openSessions(listOf(
            open(5_000, "org.videolan.vlc", 401),
            close(60_000, "org.videolan.vlc", 401),
            open(120_000, "org.videolan.vlc", 401),
        ), now, own)
        assertEquals(listOf(401), got.map { it.session })
    }

    @Test
    fun staleOwnAndInvalidEntriesAreSkipped() {
        val got = GlobalMode.openSessions(listOf(
            open(1_000, own, 77),
            open(2_000, "com.example.player", 0),
            open(3_000, "com.example.player", -1),
            open(GlobalMode.OPEN_SESSION_MAX_AGE_MS + 1, "com.example.old", 88),
            open(GlobalMode.OPEN_SESSION_MAX_AGE_MS, "com.example.edge", 99),
        ), now, own)
        assertEquals(listOf(99), got.map { it.session })
    }

    @Test
    fun aForgottenSessionIsNoLongerReplayed() {
        GlobalMode.recordBroadcast(true, "com.example.left", 5_551_001, 0, atMs = now - 1_000)
        GlobalMode.recordBroadcast(true, "com.example.stays", 5_551_002, 0, atMs = now - 500)
        GlobalMode.forgetSession(5_551_001)
        val got = GlobalMode.openSessions(GlobalMode.recentBroadcasts(), now, own).map { it.session }
        assertEquals(false, 5_551_001 in got)
        assertEquals(true, 5_551_002 in got)
        GlobalMode.forgetSession(5_551_002)
    }
}
