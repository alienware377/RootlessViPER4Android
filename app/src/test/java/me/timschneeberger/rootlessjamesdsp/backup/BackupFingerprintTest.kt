package me.timschneeberger.rootlessjamesdsp.backup

import me.timschneeberger.rootlessjamesdsp.backup.BackupFingerprint.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BackupFingerprintTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val base = 1_700_000_000_000L

    private fun file(dir: File, name: String, text: String, time: Long = base): File =
        File(dir, name).apply {
            parentFile!!.mkdirs()
            writeText(text)
            setLastModified(time)
        }

    private class Set(val dir: File, val sources: List<Source>)

    private fun library(): Set {
        val dir = tmp.newFolder()
        val sources = listOf(
            Source("shared_prefs/dsp_a.xml", file(dir, "p/dsp_a.xml", "<map>a</map>")),
            Source("shared_prefs/dsp_b.xml", file(dir, "p/dsp_b.xml", "<map>b</map>")),
            Source("profiles/one/x.xml", file(dir, "pr/x.xml", "<map>x</map>")),
            Source("Convolver/big.wav", file(dir, "c/big.wav", "0123456789")),
            Source("DDC/a.vdc", file(dir, "d/a.vdc", "ddc")),
        )
        return Set(dir, sources)
    }

    @Test
    fun `the same files give the same code`() {
        val lib = library()
        assertEquals(BackupFingerprint.of(lib.sources), BackupFingerprint.of(lib.sources))
    }

    @Test
    fun `the order the files are listed in does not matter`() {
        val lib = library()
        assertEquals(
            BackupFingerprint.of(lib.sources),
            BackupFingerprint.of(lib.sources.reversed())
        )
    }

    @Test
    fun `an edited setting changes it even at the same size and time`() {
        val lib = library()
        val before = BackupFingerprint.of(lib.sources)
        file(lib.dir, "p/dsp_a.xml", "<map>Z</map>", base)
        assertNotEquals(before, BackupFingerprint.of(lib.sources))
    }

    @Test
    fun `an edited profile changes it even at the same size and time`() {
        val lib = library()
        val before = BackupFingerprint.of(lib.sources)
        file(lib.dir, "pr/x.xml", "<map>y</map>", base)
        assertNotEquals(before, BackupFingerprint.of(lib.sources))
    }

    @Test
    fun `a library file with another size or time changes it`() {
        val lib = library()
        val before = BackupFingerprint.of(lib.sources)

        file(lib.dir, "c/big.wav", "0123456789", base + 5000)
        val retimed = BackupFingerprint.of(lib.sources)
        assertNotEquals(before, retimed)

        file(lib.dir, "c/big.wav", "0123456789ab", base + 5000)
        assertNotEquals(retimed, BackupFingerprint.of(lib.sources))
    }

    @Test
    fun `an added or a removed file changes it`() {
        val lib = library()
        val before = BackupFingerprint.of(lib.sources)

        val added = lib.sources + Source("DDC/new.vdc", file(lib.dir, "d/new.vdc", "n"))
        val withNew = BackupFingerprint.of(added)
        assertNotEquals(before, withNew)

        File(lib.dir, "d/new.vdc").delete()
        assertEquals(before, BackupFingerprint.of(lib.sources))
        assertNotEquals(before, BackupFingerprint.of(lib.sources.drop(1)))
    }

    @Test
    fun `a file renamed to the same contents changes it`() {
        val lib = library()
        val renamed = lib.sources.map {
            if (it.entryPath == "DDC/a.vdc") Source("DDC/b.vdc", it.file) else it
        }
        assertNotEquals(BackupFingerprint.of(lib.sources), BackupFingerprint.of(renamed))
    }

    @Test
    fun `a different app version or setting changes it`() {
        val lib = library()
        assertNotEquals(
            BackupFingerprint.of(lib.sources, listOf("1", "fdroid", "false")),
            BackupFingerprint.of(lib.sources, listOf("2", "fdroid", "false"))
        )
        assertNotEquals(
            BackupFingerprint.of(lib.sources, listOf("1", "fdroid", "false")),
            BackupFingerprint.of(lib.sources, listOf("1", "fdroid", "true"))
        )
    }

    @Test
    fun `a library of a thousand files is fingerprinted from file stats alone`() {
        val dir = tmp.newFolder()
        val sources = (0 until 1000).map {
            Source("Convolver/ir_$it.wav", file(dir, "c/ir_$it.wav", "x".repeat(10)))
        }
        val t0 = System.nanoTime()
        val code = BackupFingerprint.of(sources)
        println("fingerprint of 1000 library files: %.1f ms".format((System.nanoTime() - t0) / 1e6))
        assertEquals(code, BackupFingerprint.of(sources))
    }

    @Test
    fun `retention keeps the newest and never removes the one just written`() {
        val names = listOf(
            "jamesdsp_backup_2026-12-01_10-00.tar.gz",
            "jamesdsp_backup_2026-12-02_10-00.tar.gz",
            "jamesdsp_backup_2026-12-03_10-00.tar.gz",
            "jamesdsp_backup_2026-12-04_10-00.tar.gz"
        )
        assertEquals(names.take(2), BackupFingerprint.expired(names, 2, names[3]).sorted())
        assertEquals(names.take(3), BackupFingerprint.expired(names, 1, names[3]).sorted())
        assertEquals(emptyList<String>(), BackupFingerprint.expired(names, 4, names[3]))
        assertEquals(emptyList<String>(), BackupFingerprint.expired(names, 9, null))
        // A clock that went back leaves the new one sorting oldest; it still stays
        assertEquals(
            names.drop(1).take(2).reversed(),
            BackupFingerprint.expired(names, 1, names[0]).sortedDescending()
        )
    }

    @Test
    fun `a keep of zero or less still keeps one`() {
        val names = listOf("a", "b", "c")
        assertEquals(listOf("b", "a"), BackupFingerprint.expired(names, 0, "c"))
        assertEquals(listOf("b", "a"), BackupFingerprint.expired(names, -3, "c"))
    }
}
