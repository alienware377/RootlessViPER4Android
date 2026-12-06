package me.timschneeberger.rootlessjamesdsp.api

import me.timschneeberger.rootlessjamesdsp.matcheq.SquigDb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections

class SquigClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val day = 24L * 3600 * 1000
    private val t0 = 1_700_000_000_000L

    private val book = """[{"name":"Acme","phones":[{"name":"One","file":"Acme One"}]}]"""
    private val db1 = SquigDb("A", "IEMs", "https://a.example/")
    private val db2 = SquigDb("B", "IEMs", "https://b.example/")
    private val book1 = db1.baseUrl + "data/phone_book.json"

    private class Call(val url: String, val etag: String?, val modified: String?)

    private class Server : SquigHttp {
        val calls: MutableList<Call> = Collections.synchronizedList(ArrayList())
        val bodies = HashMap<String, SquigReply.Body>()
        val down = HashSet<String>()
        override fun get(url: String, etag: String?, lastModified: String?): SquigReply {
            calls.add(Call(url, etag, lastModified))
            if (url.substringAfter("//").substringBefore('/') in down) throw SocketTimeoutException("timeout")
            val b = bodies[url] ?: throw SquigClient.NotFoundException()
            if (b.etag != null && b.etag == etag) return SquigReply.NotModified
            if (b.etag == null && b.lastModified != null && b.lastModified == lastModified) return SquigReply.NotModified
            return b
        }
    }

    private fun client(dir: File, s: Server, backoff: HostBackoff = HostBackoff(), clock: () -> Long) =
        SquigClient(dir, s, clock, backoff)

    @Test
    fun aStaleCopyIsAskedAboutWithItsEtagAndKeptOnNotModified() {
        val dir = tmp.newFolder("a")
        val s = Server().apply { bodies[book1] = SquigReply.Body(book, "\"v1\"", "Mon, 01 Jan 2024 00:00:00 GMT") }
        var now = t0
        val c = client(dir, s) { now }

        assertEquals(1, c.phoneBook(db1).size)
        assertEquals(1, s.calls.size)
        assertTrue(s.calls[0].etag == null && s.calls[0].modified == null)

        now += day
        c.phoneBook(db1)
        assertEquals("fresh copy, no request", 1, s.calls.size)

        now += 3 * day
        assertEquals(1, c.phoneBook(db1).size)
        assertEquals(2, s.calls.size)
        assertEquals("\"v1\"", s.calls[1].etag)
        assertEquals("Mon, 01 Jan 2024 00:00:00 GMT", s.calls[1].modified)

        // The not-modified answer made the copy young again.
        now += day
        c.phoneBook(db1)
        assertEquals(2, s.calls.size)
    }

    @Test
    fun aChangedFileReplacesTheCopy() {
        val dir = tmp.newFolder("b")
        val s = Server().apply { bodies[book1] = SquigReply.Body(book, "\"v1\"", null) }
        var now = t0
        val c = client(dir, s) { now }
        c.phoneBook(db1)
        s.bodies[book1] = SquigReply.Body(
            """[{"name":"Acme","phones":[{"name":"One","file":"a"},{"name":"Two","file":"b"}]}]""", "\"v2\"", null)
        now += 4 * day
        assertEquals(2, c.phoneBook(db1).size)
        now += 4 * day
        c.phoneBook(db1)
        assertEquals("\"v2\"", s.calls.last().etag)
    }

    @Test
    fun withoutValidatorsTheFileIsDownloadedAgain() {
        val dir = tmp.newFolder("c")
        val s = Server().apply { bodies[book1] = SquigReply.Body(book, null, null) }
        var now = t0
        val c = client(dir, s) { now }
        c.phoneBook(db1)
        now += 4 * day
        c.phoneBook(db1)
        assertEquals(2, s.calls.size)
        assertTrue(s.calls[1].etag == null && s.calls[1].modified == null)
    }

    @Test
    fun aDateAloneIsEnoughForAConditionalRequest() {
        val dir = tmp.newFolder("d")
        val s = Server().apply { bodies[book1] = SquigReply.Body(book, null, "Tue, 02 Jan 2024 00:00:00 GMT") }
        var now = t0
        val c = client(dir, s) { now }
        c.phoneBook(db1)
        now += 4 * day
        c.phoneBook(db1)
        assertEquals("Tue, 02 Jan 2024 00:00:00 GMT", s.calls[1].modified)
        assertEquals(2, s.calls.size)
    }

    @Test
    fun aDeadHostIsWaitedForOnceAndTheRestUseSavedCopies() {
        val dir = tmp.newFolder("e")
        val s = Server()
        val db1b = SquigDb("A", "Headphones", "https://a.example/hp/")
        s.bodies[book1] = SquigReply.Body(book, "\"1\"", null)
        s.bodies[db1b.baseUrl + "data/phone_book.json"] = SquigReply.Body(book, "\"2\"", null)
        var now = t0
        val backoff = HostBackoff()
        val c = client(dir, s, backoff) { now }
        c.phoneBook(db1); c.phoneBook(db1b)

        now += 5 * day
        s.down.add("a.example")
        s.calls.clear()
        assertEquals(1, c.phoneBook(db1).size)
        assertEquals(1, c.phoneBook(db1b).size)
        assertEquals("one attempt for the whole host", 1, s.calls.size)

        // After the hold the host is tried again.
        now += 4 * 60 * 1000L
        s.down.clear()
        c.phoneBook(db1b)
        assertEquals(2, s.calls.size)
    }

    @Test
    fun aDeadHostWithNothingSavedStillFailsAndIsRetriedLater() {
        val dir = tmp.newFolder("f")
        val s = Server().apply { down.add("a.example") }
        var now = t0
        val c = client(dir, s) { now }
        try { c.phoneBook(db1); fail() } catch (e: IOException) { }
        now += 1000
        s.down.clear()
        s.bodies[book1] = SquigReply.Body(book, null, null)
        // Nothing to fall back on, so the request is made despite the hold.
        assertEquals(1, c.phoneBook(db1).size)
    }

    @Test
    fun otherHostsAreNotHeldBack() {
        val dir = tmp.newFolder("g")
        val s = Server().apply { down.add("a.example") }
        s.bodies[db2.baseUrl + "data/phone_book.json"] = SquigReply.Body(book, null, null)
        val c = client(dir, s) { t0 }
        try { c.phoneBook(db1) } catch (e: IOException) { }
        assertEquals(1, c.phoneBook(db2).size)
    }

    @Test
    fun aMissingFileIsNotFoundAndNotAFailureOfTheHost() {
        val dir = tmp.newFolder("h")
        val s = Server()
        val backoff = HostBackoff()
        val c = client(dir, s, backoff) { t0 }
        try { c.phoneBook(db1); fail() } catch (e: SquigClient.NotFoundException) { }
        assertFalse(backoff.isDown("a.example", t0))
    }

    private val curve = (0 until 40).joinToString("\n") { i -> "${20 * Math.pow(1.15, i.toDouble())} ${70 + (i % 3)}" }

    @Test
    fun bothChannelsAreFetchedAndAveraged() {
        val dir = tmp.newFolder("i")
        val s = Server()
        val d = db1.baseUrl + "data/"
        s.bodies[d + "Acme%20One%20L.txt"] = SquigReply.Body(curve, null, null)
        s.bodies[d + "Acme%20One%20R.txt"] = SquigReply.Body(curve, null, null)
        val m = client(dir, s) { t0 }.measurement(db1, "Acme One")
        assertNotNull(m)
        assertEquals(2, s.calls.size)
    }

    @Test
    fun aSingleFileIsUsedWhenThereAreNoChannels() {
        val dir = tmp.newFolder("j")
        val s = Server()
        s.bodies[db1.baseUrl + "data/Acme%20One.txt"] = SquigReply.Body(curve, null, null)
        client(dir, s) { t0 }.measurement(db1, "Acme One")
        assertEquals(3, s.calls.size)
    }

    @Test
    fun oneChannelAloneIsEnough() {
        val dir = tmp.newFolder("k")
        val s = Server()
        s.bodies[db1.baseUrl + "data/Acme%20One%20R.txt"] = SquigReply.Body(curve, null, null)
        client(dir, s) { t0 }.measurement(db1, "Acme One")
        assertEquals(2, s.calls.size)
    }

    @Test
    fun theParsedBookIsReusedWhileTheSavedFileIsUnchanged() {
        val dir = tmp.newFolder("books1")
        val s = Server().apply { bodies[book1] = SquigReply.Body(book, "\"v1\"", null) }
        var now = t0
        val c = client(dir, s) { now }
        val first = c.phoneBook(db1)
        now += day
        assertSame(first, c.phoneBook(db1))
        // Another screen over the same folder gets it too, with no request.
        assertSame(first, client(dir, s) { now }.phoneBook(db1))
        assertEquals(1, s.calls.size)
    }

    @Test
    fun aBookIsParsedAgainOnceItsFileWasReplacedOrConfirmed() {
        val dir = tmp.newFolder("books2")
        val s = Server().apply { bodies[book1] = SquigReply.Body(book, "\"v1\"", null) }
        var now = t0
        val c = client(dir, s) { now }
        val first = c.phoneBook(db1)

        // Too old to use without asking: asked, and 304 makes the file young again.
        now += 4 * day
        val confirmed = c.phoneBook(db1)
        assertEquals(2, s.calls.size)
        assertEquals(first, confirmed)

        s.bodies[book1] = SquigReply.Body(
            """[{"name":"Acme","phones":[{"name":"One","file":"a"},{"name":"Two","file":"b"}]}]""", "\"v2\"", null)
        now += 4 * day
        val changed = c.phoneBook(db1)
        assertEquals(2, changed.size)
        assertNotSame(confirmed, changed)
        assertSame(changed, c.phoneBook(db1))
    }

    @Test
    fun differentFolderKeepsItsOwnBooks() {
        val s = Server().apply { bodies[book1] = SquigReply.Body(book, null, null) }
        val a = client(tmp.newFolder("books3"), s) { t0 }.phoneBook(db1)
        val b = client(tmp.newFolder("books4"), s) { t0 }.phoneBook(db1)
        assertNotSame(a, b)
    }
}
