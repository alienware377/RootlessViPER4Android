package me.timschneeberger.rootlessjamesdsp.utils.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.kamranzafar.jtar.TarEntry
import org.kamranzafar.jtar.TarHeader
import org.kamranzafar.jtar.TarInputStream
import org.kamranzafar.jtar.TarOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real archives on real temporary folders. */
class TarTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun source(vararg files: Pair<String, String>): File {
        val dir = tmp.newFolder()
        files.forEach { (name, text) -> File(dir, name).writeText(text) }
        return dir
    }

    private fun compose(
        meta: Map<String, String>,
        vararg files: Pair<String, String>
    ): ByteArray {
        val dir = source(*files)
        val out = ByteArrayOutputStream()
        Tar.Composer(out).use { c ->
            c.metadata = meta.toMutableMap()
            files.forEach { (name, _) -> c.add(File(dir, name)) }
        }
        return out.toByteArray()
    }

    private fun extract(bytes: ByteArray, target: File, known: (String) -> Boolean = { true }) =
        Tar.Reader(ByteArrayInputStream(bytes), known).extract(target)

    @Test
    fun `an archive comes back with the same files and metadata`() {
        val meta = mapOf("version" to "3", "app_flavor" to "rootless", "min_version_code" to "26")
        val bytes = compose(meta, "dsp_a.xml" to "<map>a</map>", "dsp_b.xml" to "<map>b</map>")
        val target = File(tmp.root, "out")

        val read = extract(bytes, target)

        assertEquals(meta, read)
        assertEquals("<map>a</map>", File(target, "dsp_a.xml").readText())
        assertEquals("<map>b</map>", File(target, "dsp_b.xml").readText())
    }

    @Test
    fun `an entry can sit in a subfolder and keeps its name`() {
        val dir = source("x.xml" to "<map/>")
        val out = ByteArrayOutputStream()
        Tar.Composer(out).use { c ->
            c.metadata = mutableMapOf("k" to "v")
            c.add(File(dir, "x.xml"), "shared_prefs/x.xml")
        }
        val target = File(tmp.root, "out")
        assertEquals(mapOf("k" to "v"), extract(out.toByteArray(), target))
        assertEquals("<map/>", File(target, "shared_prefs/x.xml").readText())
    }


    @Test
    fun `old files in the target folder never reach a later extract`() {
        val target = File(tmp.root, "preset")
        File(target, "sub").mkdirs()
        File(target, "dsp_b.xml").writeText("stale")
        File(target, "sub/old.txt").writeText("stale")

        val read = extract(compose(mapOf("version" to "3"), "dsp_a.xml" to "<map/>"), target)

        assertNotNull(read)
        assertEquals(setOf("dsp_a.xml", "metadata"), target.list()!!.toSet())
    }

    @Test
    fun `a failed extract leaves nothing for the next one`() {
        val target = File(tmp.root, "preset")
        val good = compose(
            mapOf("version" to "3"),
            "dsp_a.xml" to "<map>a</map>", "dsp_b.xml" to "<map>b</map>"
        )
        // Cut inside the second file's header, then follow with junk
        val damaged = good.copyOf(1024 + 512 + 512 + 100) + ByteArray(600) { 0x7f }
        var failed = false
        try {
            val r = extract(damaged, target)
            failed = r == null
        } catch (_: Exception) {
            failed = true
        }
        // Whatever the damaged one did, it must not stay behind
        if (failed) assertFalse("failed extract kept files", target.exists() && target.list()!!.isNotEmpty())

        // Left over from an earlier failure, in the same folder
        File(target, "dsp_b.xml").apply { parentFile!!.mkdirs() }.writeText("stale")
        val read = extract(compose(mapOf("version" to "3"), "dsp_a.xml" to "<map>new</map>"), target)

        assertNotNull(read)
        assertEquals("<map>new</map>", File(target, "dsp_a.xml").readText())
        assertFalse(File(target, "dsp_b.xml").exists())
    }

    @Test
    fun `a stream that stops half way gives no result and no files`() {
        val target = File(tmp.root, "preset")
        val bytes = compose(mapOf("version" to "3"), "dsp_a.xml" to "<map>a</map>")
        val broken = object : java.io.InputStream() {
            var n = 0
            override fun read(): Int {
                if (n++ > 700) throw java.io.IOException("gone")
                return bytes[n - 1].toInt() and 0xff
            }
        }
        val read = Tar.Reader(broken).extract(target)
        assertNull(read)
        assertFalse(target.exists() && target.list()!!.isNotEmpty())
    }

    @Test
    fun `a work folder is empty at the start and gone at the end`() {
        var seen: File? = null
        Tar.withWorkFolder(tmp.root, "preset") { f ->
            seen = f
            assertTrue(f.isDirectory)
            assertEquals(0, f.list()!!.size)
            File(f, "x").writeText("1")
        }
        assertFalse(seen!!.exists())
    }

    @Test
    fun `a work folder is removed when the work fails`() {
        var seen: File? = null
        try {
            Tar.withWorkFolder(tmp.root, "preset") { f ->
                seen = f
                File(f, "x").writeText("1")
                throw IllegalStateException("boom")
            }
            fail()
        } catch (_: IllegalStateException) {
        }
        assertFalse(seen!!.exists())
    }

    @Test
    fun `work folders at the same time are separate`() {
        Tar.withWorkFolder(tmp.root, "preset") { a ->
            Tar.withWorkFolder(tmp.root, "preset") { b ->
                assertTrue(a != b)
                File(a, "x").writeText("1")
                assertEquals(0, b.list()!!.size)
            }
        }
    }

    @Test
    fun `an old leftover folder is cleared at the next use`() {
        val stale = File(tmp.root, "preset-1-1").apply { mkdirs() }
        File(stale, "dsp_old.xml").writeText("x")
        stale.setLastModified(System.currentTimeMillis() - 24L * 60 * 60 * 1000)
        val fresh = File(tmp.root, "preset-2-2").apply { mkdirs() }
        val legacy = File(tmp.root, "preset").apply { mkdirs() }
        File(legacy, "dsp_old.xml").writeText("x")

        Tar.withWorkFolder(tmp.root, "preset") { }

        assertFalse(stale.exists())
        assertFalse(legacy.exists())
        assertTrue("a folder another load may still be using stays", fresh.exists())
    }

    @Test
    fun `an entry that points outside the folder is left out`() {
        val out = ByteArrayOutputStream()
        TarOutputStream(out).use { t ->
            for ((name, text) in listOf(
                "dsp_ok.xml" to "ok",
                "../dsp_outside.xml" to "evil",
                "sub/../../dsp_outside2.xml" to "evil",
                "metadata" to "version=3"
            )) {
                val bytes = text.toByteArray()
                t.putNextEntry(TarEntry(TarHeader.createHeader(name, bytes.size.toLong(), 0L, false, 420)))
                t.write(bytes)
            }
        }
        val target = File(tmp.root, "preset")

        val read = extract(out.toByteArray(), target) { it.contains("dsp_") }

        assertEquals(mapOf("version" to "3"), read)
        assertEquals("ok", File(target, "dsp_ok.xml").readText())
        assertFalse(File(tmp.root, "dsp_outside.xml").exists())
        assertFalse(File(tmp.root, "dsp_outside2.xml").exists())
    }

    @Test
    fun `a folder with no usable time is not taken for an old one`() {
        // lastModified() gives 0 for a folder that is missing for a moment
        val unknown = File(tmp.root, "preset-3-3").apply { mkdirs() }
        File(unknown, "dsp_a.xml").writeText("x")
        assertTrue(unknown.setLastModified(0L))
        assertEquals(0L, unknown.lastModified())

        Tar.withWorkFolder(tmp.root, "preset") { }

        assertTrue(unknown.exists())
        assertTrue(File(unknown, "dsp_a.xml").exists())
    }

    @Test
    fun `an empty folder that is already there is extracted into as it is`() {
        val target = File(tmp.root, "given").apply { mkdirs() }
        val read = extract(compose(mapOf("version" to "3"), "dsp_a.xml" to "<map/>"), target)
        assertNotNull(read)
        assertTrue(File(target, "dsp_a.xml").isFile)
    }
}
