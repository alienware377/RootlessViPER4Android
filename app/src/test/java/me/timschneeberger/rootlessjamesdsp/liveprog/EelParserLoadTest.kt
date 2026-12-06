package me.timschneeberger.rootlessjamesdsp.liveprog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EelParserLoadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val script = "desc:Test script\ntags: one two\n\n@sample\nspl0 = spl0 * 0.5;\n"

    @Test
    fun loadsDescriptionAndTags() {
        val f = tmp.newFile("a.eel").apply { writeText(script) }
        val p = EelParser()
        assertTrue(p.load(f.absolutePath))
        assertEquals("Test script", p.description)
        assertEquals(listOf("one", "two"), p.tags)
        assertTrue(p.isFileLoaded)
    }

    @Test
    fun unchangedScriptIsNotParsedAgain() {
        val f = tmp.newFile("a.eel").apply { writeText(script) }
        val p = EelParser()
        assertTrue(p.load(f.absolutePath))
        assertFalse(p.load(f.absolutePath))
        // what was parsed the first time is still there
        assertEquals("Test script", p.description)
        assertTrue(p.load(f.absolutePath, force = true))
    }

    @Test
    fun editedScriptIsParsedAgain() {
        val f = tmp.newFile("a.eel").apply { writeText(script) }
        val p = EelParser()
        p.load(f.absolutePath)
        f.writeText(script.replace("Test script", "Changed"))
        assertTrue(p.load(f.absolutePath))
        assertEquals("Changed", p.description)
    }

    @Test
    fun missingFileResets() {
        val p = EelParser()
        assertFalse(p.load(tmp.root.resolve("nope.eel").absolutePath))
        assertFalse(p.isFileLoaded)
    }
}
