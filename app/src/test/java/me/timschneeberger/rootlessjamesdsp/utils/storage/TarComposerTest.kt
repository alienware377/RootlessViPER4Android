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
import org.kamranzafar.jtar.TarInputStream
import org.kamranzafar.jtar.TarOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Writing archives: the metadata entry and writers at the same time. */
class TarComposerTest {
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
    fun `the metadata entry keeps the layout older builds read`() {
        val bytes = compose(mapOf("a" to "1", "b" to "2"), "dsp_a.xml" to "x")
        TarInputStream(ByteArrayInputStream(bytes)).use { tis ->
            val seen = mutableMapOf<String, String>()
            var e: TarEntry? = tis.nextEntry
            while (e != null) {
                val body = ByteArrayOutputStream()
                tis.copyTo(body)
                seen[e.name] = body.toString()
                assertEquals(body.size().toLong(), e.size)
                e = tis.nextEntry
            }
            assertEquals(setOf("dsp_a.xml", "metadata"), seen.keys)
            assertEquals("a=1\nb=2", seen["metadata"])
        }
    }

    @Test
    fun `an archive written the old way still reads`() {
        // What the previous Composer produced: metadata taken from a file
        val dir = source("metadata" to "version=3\nis_backup=true", "dsp_a.xml" to "<map/>")
        val out = ByteArrayOutputStream()
        TarOutputStream(out).use { t ->
            for (n in listOf("dsp_a.xml", "metadata")) {
                val f = File(dir, n)
                t.putNextEntry(TarEntry(f, n))
                t.write(f.readBytes())
            }
        }
        val target = File(tmp.root, "out")
        val read = extract(out.toByteArray(), target)
        assertEquals(mapOf("version" to "3", "is_backup" to "true"), read)
        assertTrue(File(target, "dsp_a.xml").isFile)
    }

    @Test
    fun `archives written at the same time keep their own metadata`() {
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val problem = AtomicReference<String?>(null)
        val rounds = 150
        val jobs = (0 until 4).map { w ->
            pool.submit {
                start.await()
                for (i in 0 until rounds) {
                    val tag = "w$w-$i"
                    val isBackup = w % 2 == 0
                    val dir = tmp.newFolder()
                    File(dir, "dsp_$tag.xml").writeText("<map>$tag</map>")
                    val out = ByteArrayOutputStream()
                    Tar.Composer(out).use { c ->
                        c.metadata = mutableMapOf(
                            "is_backup" to isBackup.toString(),
                            "app_version" to tag
                        )
                        c.add(File(dir, "dsp_$tag.xml"))
                    }
                    val target = tmp.newFolder()
                    val read = Tar.Reader(ByteArrayInputStream(out.toByteArray())).extract(target)
                    if (read?.get("app_version") != tag || read["is_backup"] != isBackup.toString())
                        problem.compareAndSet(null, "$tag read $read")
                    if (File(target, "dsp_$tag.xml").readText() != "<map>$tag</map>")
                        problem.compareAndSet(null, "$tag files")
                }
            }
        }
        start.countDown()
        jobs.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        assertNull(problem.get(), problem.get())
    }
}
