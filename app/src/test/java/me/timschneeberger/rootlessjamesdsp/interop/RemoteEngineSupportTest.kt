package me.timschneeberger.rootlessjamesdsp.interop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteEngineSupportTest {
    @Test
    fun `a found answer is asked for once`() {
        var asked = 0
        val c = CachedLookup { asked++; "engine v9" }
        repeat(10) { assertEquals("engine v9", c.get()) }
        assertEquals(1, asked)
    }

    @Test
    fun `no answer is asked for again every time`() {
        var asked = 0
        val c = CachedLookup<String> { asked++; null }
        repeat(3) { assertNull(c.get()) }
        assertEquals(3, asked)
    }

    @Test
    fun `an answer that turns up later is kept from then on`() {
        var module: String? = null
        var asked = 0
        val c = CachedLookup { asked++; module }
        assertNull(c.get())
        module = "engine v9"
        assertEquals("engine v9", c.get())
        module = null
        assertEquals("engine v9", c.get())
        assertEquals(2, asked)
    }

    @Test
    fun `a lookup that throws is not remembered`() {
        var fail = true
        val c = CachedLookup { if (fail) throw IllegalStateException("binder died") else "engine v9" }
        try { c.get() } catch (_: IllegalStateException) {}
        fail = false
        assertEquals("engine v9", c.get())
    }

    @Test
    fun `invalidating asks again`() {
        var name = "engine v8"
        val c = CachedLookup { name }
        assertEquals("engine v8", c.get())
        name = "engine v9"
        assertEquals("engine v8", c.get())
        c.invalidate()
        assertEquals("engine v9", c.get())
    }

    @Test
    fun `a rate is announced when it changes, not when it repeats`() {
        val a = ChangeAnnouncer()
        assertTrue(a.shouldAnnounce(48000f))
        assertFalse(a.shouldAnnounce(48000f))
        assertFalse(a.shouldAnnounce(48000f))
        assertTrue(a.shouldAnnounce(44100f))
        assertTrue(a.shouldAnnounce(48000f))
    }

    @Test
    fun `a rate is announced again after forgetting`() {
        val a = ChangeAnnouncer()
        assertTrue(a.shouldAnnounce(48000f))
        a.forget()
        assertTrue(a.shouldAnnounce(48000f))
    }

    @Test
    fun `the first rate counts even when it is zero`() {
        val a = ChangeAnnouncer()
        assertTrue(a.shouldAnnounce(0f))
        assertFalse(a.shouldAnnounce(-0f))
    }

    private class Fake(val name: String) {
        var released = 0
        var enabled = false
    }

    private fun slot(log: MutableList<String> = ArrayList()) =
        EffectSlot<Fake> { it.released++; log.add("release ${it.name}") }

    @Test
    fun `a new effect replaces the old one, which is released`() {
        val s = slot()
        val a = Fake("a"); val b = Fake("b")
        assertTrue(s.install(a))
        assertTrue(s.releaseCurrent())
        assertNull(s.current)
        assertEquals(1, a.released)
        assertTrue(s.install(b) { it.enabled = true })
        assertEquals(b, s.current)
        assertTrue(b.enabled)
        assertEquals(0, b.released)
    }

    @Test
    fun `closing releases the effect and leaves none`() {
        val s = slot()
        val a = Fake("a")
        s.install(a)
        s.close()
        assertNull(s.current)
        assertEquals(1, a.released)
        assertTrue(s.closed)
        s.close()
        assertEquals("a second close releases nothing again", 1, a.released)
    }

    @Test
    fun `closed while the new effect was being made, it is released and never held`() {
        val s = slot()
        val old = Fake("old"); val fresh = Fake("fresh")
        s.install(old)
        assertTrue(s.releaseCurrent())
        // The reboot is now creating `fresh`; the engine is closed meanwhile.
        s.close()
        var setUp = false
        assertFalse(s.install(fresh) { setUp = true })
        assertEquals(1, fresh.released)
        assertNull(s.current)
        assertFalse("nothing is set up for a closed engine", setUp)
    }

    @Test
    fun `closed before a reboot starts, nothing is released or made`() {
        val s = slot()
        val a = Fake("a")
        s.install(a)
        s.close()
        assertFalse(s.releaseCurrent())
        assertEquals(1, a.released)
    }

    @Test
    fun `closing waits for the set up of a new effect, then releases it`() {
        val log = java.util.Collections.synchronizedList(ArrayList<String>())
        val s = slot(log)
        val fresh = Fake("fresh")
        val inSetUp = java.util.concurrent.CountDownLatch(1)
        val goOn = java.util.concurrent.CountDownLatch(1)
        val t = Thread {
            s.install(fresh) { log.add("setup start"); inSetUp.countDown(); goOn.await(); log.add("setup end") }
        }
        t.start()
        inSetUp.await()
        val closer = Thread { s.close(); log.add("closed") }
        closer.start()
        // The closer cannot get in until the set up is over.
        closer.join(200)
        assertTrue(closer.isAlive)
        goOn.countDown()
        t.join(); closer.join()
        assertEquals(listOf("setup start", "setup end", "release fresh", "closed"), log.toList())
        assertEquals(1, fresh.released)
    }

    @Test
    fun `many reboots racing a close never leave an effect behind`() {
        repeat(200) {
            val made = java.util.concurrent.atomic.AtomicInteger()
            val released = java.util.concurrent.atomic.AtomicInteger()
            val s = EffectSlot<Fake> { released.incrementAndGet() }
            made.incrementAndGet(); s.install(Fake("first"))
            val reboot = Thread {
                repeat(20) {
                    if (!s.releaseCurrent()) return@Thread
                    made.incrementAndGet()
                    s.install(Fake("n"))
                }
            }
            val closer = Thread { s.close() }
            reboot.start(); closer.start(); reboot.join(); closer.join()
            assertNull(s.current)
            assertEquals("every effect made was released", made.get(), released.get())
        }
    }
}

class LiveprogResultFilterTest {
    @Test
    fun `a refused script is reported once, however many sessions refuse it`() {
        val f = LiveprogResultFilter()
        assertTrue(f.shouldReportRefusal(1, 42))
        repeat(5) { assertFalse(f.shouldReportRefusal(1, 42)) }
    }

    @Test
    fun `a different script on the card, or another card, is new`() {
        val f = LiveprogResultFilter()
        assertTrue(f.shouldReportRefusal(0, 42))
        assertTrue(f.shouldReportRefusal(2, 42))
        assertTrue(f.shouldReportRefusal(0, 43))
        // Back to the first one: the card has shown another error since.
        assertTrue(f.shouldReportRefusal(0, 42))
    }

    @Test
    fun `a compile after a refusal is news once, and lets the refusal show again`() {
        val f = LiveprogResultFilter()
        assertFalse(f.compiled(1))
        assertTrue(f.shouldReportRefusal(1, 42))
        assertTrue(f.compiled(1))
        assertFalse(f.compiled(1))
        assertTrue(f.shouldReportRefusal(1, 42))
    }

    @Test
    fun `only the parser's own codes are errors to show`() {
        for (rc in listOf(0, -1, -2, -3)) assertTrue(LiveprogResultFilter.isParseError(rc))
        for (rc in listOf(1, 2, -4, -100)) assertFalse(LiveprogResultFilter.isParseError(rc))
    }
}
