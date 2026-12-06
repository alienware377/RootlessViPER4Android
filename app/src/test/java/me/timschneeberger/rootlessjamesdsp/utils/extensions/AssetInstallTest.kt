package me.timschneeberger.rootlessjamesdsp.utils.extensions

import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.AssetSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

class AssetInstallTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** Folders list their children; opening a folder fails like the real AssetManager does. */
    private class FakeAssets(files: Map<String, String>) : AssetSource {
        private val data = files
        var listCalls = 0

        override fun list(path: String): Array<String>? {
            listCalls++
            val prefix = "$path/"
            val kids = data.keys.filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix).substringBefore('/') }
                .distinct()
            return kids.toTypedArray()
        }

        override fun open(path: String): InputStream {
            val v = data[path] ?: throw FileNotFoundException(path)
            return ByteArrayInputStream(v.toByteArray())
        }
    }

    private val bundled = mapOf(
        "Convolver/a.wav" to "wav",
        "DDC/one.vdc" to "ddc1",
        "DDC/two.vdc" to "ddc2",
        "Liveprog/s.eel" to "script",
        "Liveprog/sub/n.eel" to "nested",
    )

    @Test
    fun freshInstallCopiesEverything() {
        val root = tmp.newFolder()
        assertTrue(AssetManagerExtensions.install(FakeAssets(bundled), root, force = false))
        for ((path, text) in bundled)
            assertEquals(text, File(root, path).readText())
    }

    @Test
    fun listsOncePerFolderNotOncePerFile() {
        val src = FakeAssets(bundled)
        AssetManagerExtensions.install(src, tmp.newFolder(), force = false)
        // three folders, plus the one nested folder found when opening it failed
        assertEquals(4, src.listCalls)
    }

    @Test
    fun existingFilesAreKeptWithoutForce() {
        val root = tmp.newFolder()
        File(root, "Liveprog").mkdirs()
        File(root, "Liveprog/s.eel").writeText("edited")
        AssetManagerExtensions.install(FakeAssets(bundled), root, force = false)
        assertEquals("edited", File(root, "Liveprog/s.eel").readText())
        assertEquals("ddc1", File(root, "DDC/one.vdc").readText())
    }

    @Test
    fun forceOverwrites() {
        val root = tmp.newFolder()
        File(root, "Liveprog").mkdirs()
        File(root, "Liveprog/s.eel").writeText("edited")
        AssetManagerExtensions.install(FakeAssets(bundled), root, force = true)
        assertEquals("script", File(root, "Liveprog/s.eel").readText())
    }

    @Test
    fun updateAddsNewBundledFilesOnly() {
        val root = tmp.newFolder()
        AssetManagerExtensions.install(FakeAssets(bundled), root, force = false)
        File(root, "DDC/one.vdc").writeText("mine")
        val newer = bundled + ("DDC/three.vdc" to "ddc3")
        AssetManagerExtensions.install(FakeAssets(newer), root, force = false)
        assertEquals("ddc3", File(root, "DDC/three.vdc").readText())
        assertEquals("mine", File(root, "DDC/one.vdc").readText())
    }

    @Test
    fun countsOnlyTheFilesItWrote() {
        val root = tmp.newFolder()
        assertEquals(5, AssetManagerExtensions.installCounting(FakeAssets(bundled), root, force = false).copied)
        // nothing missing, so nothing written and nobody needs telling
        assertEquals(0, AssetManagerExtensions.installCounting(FakeAssets(bundled), root, force = false).copied)
        File(root, "DDC/two.vdc").delete()
        assertEquals(1, AssetManagerExtensions.installCounting(FakeAssets(bundled), root, force = false).copied)
    }

    @Test
    fun noPartFilesLeftBehind() {
        val root = tmp.newFolder()
        AssetManagerExtensions.install(FakeAssets(bundled), root, force = true)
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test
    fun aFailedCopyIsReportedAndLeavesNoHalfFile() {
        val root = tmp.newFolder()
        val broken = object : AssetSource {
            val inner = FakeAssets(bundled)
            override fun list(path: String) = inner.list(path)
            override fun open(path: String): InputStream =
                if (path == "DDC/two.vdc") object : InputStream() {
                    override fun read(): Int = throw java.io.IOException("cut short")
                } else inner.open(path)
        }
        assertFalse(AssetManagerExtensions.install(broken, root, force = false))
        assertFalse(File(root, "DDC/two.vdc").exists())
        assertTrue(root.walkTopDown().none { it.name.endsWith(".part") })
        // the rest still arrived
        assertEquals("ddc1", File(root, "DDC/one.vdc").readText())
        // and a later run completes the missing one
        assertTrue(AssetManagerExtensions.install(FakeAssets(bundled), root, force = false))
        assertEquals("ddc2", File(root, "DDC/two.vdc").readText())
    }
}
