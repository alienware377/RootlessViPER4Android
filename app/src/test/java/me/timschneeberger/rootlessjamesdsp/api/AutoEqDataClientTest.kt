package me.timschneeberger.rootlessjamesdsp.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AutoEqDataClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val old = "a".repeat(40)
    private val new = "b".repeat(40)
    private val day = 24L * 3600 * 1000

    private class Net(val replies: MutableMap<String, String> = HashMap()) {
        val asked = ArrayList<String>()
        var down = false
        fun get(url: String): String {
            asked.add(url)
            if (down) throw IOException("unreachable")
            return replies[url] ?: throw AutoEqDataClient.NotFoundException()
        }
    }

    private fun version(commit: String) = """[{"commit":"$commit"}]"""

    private fun client(root: File, net: Net, clock: () -> Long) = AutoEqDataClient(root, net::get, clock)

    @Test
    fun aStaleCommitIsAskedForOnceWhenTheNetworkIsDown() {
        val root = tmp.newFolder("c1")
        File(root, "commit.txt").apply { writeText(old); setLastModified(1_000_000_000L) }
        val net = Net().apply { down = true }
        val now = 1_000_000_000L + 8 * day
        val c = client(root, net) { now }
        repeat(3) { assertEquals(old, c.commit()) }
        // A second screen over the same folder also holds off.
        assertEquals(old, client(root, net) { now + 1000 }.commit())
        assertEquals(1, net.asked.size)
    }

    @Test
    fun theLookupIsTriedAgainAfterAnHour() {
        val root = tmp.newFolder("c2")
        File(root, "commit.txt").apply { writeText(old); setLastModified(1_000_000_000L) }
        val net = Net().apply { down = true }
        var now = 1_000_000_000L + 8 * day
        val c = client(root, net) { now }
        c.commit()
        now += 59 * 60 * 1000L
        c.commit()
        assertEquals(1, net.asked.size)
        now += 2 * 60 * 1000L
        net.down = false
        net.replies[AutoEqDataClient.VERSION_URL] = version(new)
        assertEquals(new, c.commit())
        assertEquals(2, net.asked.size)
    }

    @Test
    fun withNothingCachedTheMainBranchStandsInOnlyBrieflyAfterAFailure() {
        val root = tmp.newFolder("c3")
        val net = Net().apply { down = true }
        var now = 5_000_000_000L
        val c = client(root, net) { now }
        assertEquals("master", c.commit())
        assertEquals("master", c.commit())
        assertEquals("one attempt for the pick", 1, net.asked.size)

        // Back online a minute later: the search service's commit, not master.
        now += 60_000L
        net.down = false
        net.replies[AutoEqDataClient.VERSION_URL] = version(new)
        assertEquals(new, c.commit())
        assertEquals(2, net.asked.size)
    }

    @Test
    fun aFreshCommitFileMeansNoRequest() {
        val root = tmp.newFolder("c4")
        File(root, "commit.txt").apply { writeText(old); setLastModified(1_000_000_000L) }
        val net = Net()
        assertEquals(old, client(root, net) { 1_000_000_000L + 6 * day }.commit())
        assertTrue(net.asked.isEmpty())
    }

    @Test
    fun aNewCommitRemovesTheFoldersOfOlderOnes() {
        val root = tmp.newFolder("c5")
        File(root, "commit.txt").apply { writeText(old); setLastModified(1_000_000_000L) }
        File(root, "$old/results/x").apply { parentFile!!.mkdirs(); writeText("x") }
        File(root, "master/y").apply { parentFile!!.mkdirs(); writeText("y") }
        val net = Net().apply { replies[AutoEqDataClient.VERSION_URL] = version(new) }
        File(root, "$new/keep").apply { parentFile!!.mkdirs(); writeText("k") }
        assertEquals(new, client(root, net) { 1_000_000_000L + 9 * day }.commit())
        assertFalse(File(root, old).exists())
        assertFalse(File(root, "master").exists())
        assertTrue(File(root, "$new/keep").exists())
        assertEquals(new, File(root, "commit.txt").readText())
    }

    @Test
    fun theSameCommitFoundAgainKeepsItsFolders() {
        val root = tmp.newFolder("c6")
        File(root, "commit.txt").apply { writeText(old); setLastModified(1_000_000_000L) }
        File(root, "$old/f").apply { parentFile!!.mkdirs(); writeText("x") }
        val net = Net().apply { replies[AutoEqDataClient.VERSION_URL] = version(old) }
        assertEquals(old, client(root, net) { 1_000_000_000L + 9 * day }.commit())
        assertTrue(File(root, "$old/f").exists())
    }

    @Test
    fun aMalformedVersionReplyIsAFailure() {
        val root = tmp.newFolder("c7")
        val net = Net().apply { replies[AutoEqDataClient.VERSION_URL] = """[{"commit":"nope"}]""" }
        assertEquals("master", client(root, net) { 5_000_000_000L }.commit())
    }

    @Test
    fun filesAreDownloadedOnceAndFindWorksOnTheCachedIndex() {
        val root = tmp.newFolder("c8")
        val index = "- [Acme One](./oratory1990/over-ear/Acme%20One) by oratory1990\n"
        val net = Net().apply {
            replies["https://raw.githubusercontent.com/jaakkopasanen/AutoEq/$old/results/INDEX.md"] = index
        }
        val c = client(root, net) { 1L }
        assertEquals("oratory1990/over-ear/Acme One", c.find(old, "Acme One", "oratory1990")!!.path)
        assertEquals("oratory1990/over-ear/Acme One", c.find(old, "acme one", null)!!.path)
        assertEquals(1, net.asked.size)
    }
}
