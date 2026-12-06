package me.timschneeberger.rootlessjamesdsp.interop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
