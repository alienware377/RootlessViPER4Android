package me.timschneeberger.rootlessjamesdsp.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The release list is asked for with the saved ETag, and the saved copy stands in for a 304. */
class GithubUpdaterEtagTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val list = """[{"tag_name":"v4.5.0","draft":false,"prerelease":false,"body":"x","assets":[]}]"""
    private val store get() = File(tmp.root, "updater/releases")

    private class Net(var reply: GithubUpdater.ReleaseReply) {
        val asked = ArrayList<String?>()
        fun send(etag: String?): GithubUpdater.ReleaseReply { asked.add(etag); return reply }
    }

    @Test
    fun firstCheckDownloadsAndKeepsTheEtag() {
        val net = Net(GithubUpdater.ReleaseReply(200, "W/\"abc\"", list))
        assertEquals(list, GithubUpdater.releaseText(store, net::send))
        assertEquals(listOf<String?>(null), net.asked)
        assertTrue(store.readText().startsWith("W/\"abc\"\n"))
    }

    @Test
    fun notModifiedReturnsTheSavedList() {
        val net = Net(GithubUpdater.ReleaseReply(200, "\"e1\"", list))
        GithubUpdater.releaseText(store, net::send)
        net.reply = GithubUpdater.ReleaseReply(304, null, null)
        assertEquals(list, GithubUpdater.releaseText(store, net::send))
        assertEquals("\"e1\"", net.asked[1])
        // Still the same copy afterwards.
        assertEquals(list, GithubUpdater.releaseText(store, net::send))
    }

    @Test
    fun aNewListReplacesTheSavedOne() {
        val net = Net(GithubUpdater.ReleaseReply(200, "\"e1\"", list))
        GithubUpdater.releaseText(store, net::send)
        val newer = list.replace("v4.5.0", "v4.6.0")
        net.reply = GithubUpdater.ReleaseReply(200, "\"e2\"", newer)
        assertEquals(newer, GithubUpdater.releaseText(store, net::send))
        net.reply = GithubUpdater.ReleaseReply(304, null, null)
        assertEquals(newer, GithubUpdater.releaseText(store, net::send))
        assertEquals("\"e2\"", net.asked.last())
    }

    @Test
    fun aMissingCopyIsNeverAskedAboutAndANotModifiedWithoutOneFails() {
        val net = Net(GithubUpdater.ReleaseReply(304, null, null))
        try { GithubUpdater.releaseText(store, net::send); fail() } catch (e: IllegalStateException) { }
        assertNull(net.asked[0])
    }

    @Test
    fun withoutAnEtagNothingIsKeptAndAnOldCopyIsDropped() {
        val net = Net(GithubUpdater.ReleaseReply(200, "\"e1\"", list))
        GithubUpdater.releaseText(store, net::send)
        net.reply = GithubUpdater.ReleaseReply(200, null, list)
        GithubUpdater.releaseText(store, net::send)
        assertFalse(store.exists())
        GithubUpdater.releaseText(store, net::send)
        assertNull(net.asked.last())
    }

    @Test
    fun errorsAreFailuresAndKeepTheCopy() {
        val net = Net(GithubUpdater.ReleaseReply(200, "\"e1\"", list))
        GithubUpdater.releaseText(store, net::send)
        net.reply = GithubUpdater.ReleaseReply(403, null, null)
        try { GithubUpdater.releaseText(store, net::send); fail() } catch (e: IllegalStateException) { }
        assertTrue(store.exists())
    }

    @Test
    fun aDamagedCopyIsIgnored() {
        store.parentFile!!.mkdirs()
        store.writeText("\"e1\"\n")
        val net = Net(GithubUpdater.ReleaseReply(200, "\"e2\"", list))
        assertEquals(list, GithubUpdater.releaseText(store, net::send))
        assertNull(net.asked[0])
    }
}
