package me.timschneeberger.rootlessjamesdsp.utils.extensions

import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.AssetSource
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.destinationFor
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.isPacked
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.unpackedIf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class AssetManagerExtensionsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** The real bundled folder, read the way the AssetManager would serve it. */
    private val shipped = object : AssetSource {
        private val root = File("src/main/assets")

        override fun list(path: String): Array<String>? = File(root, path).list()

        override fun open(path: String): InputStream {
            val f = File(root, path)
            if (!f.isFile) throw FileNotFoundException(path)
            return f.inputStream()
        }
    }

    private fun sha256(f: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun packedAssetIsWrittenWithoutTheSuffix() {
        val root = File("/data")
        assertEquals(File(root, "Convolver/Church.wav"), destinationFor("Convolver/Church.wav.packed", root))
        assertEquals(File(root, "DDC/a.vdc"), destinationFor("DDC/a.vdc", root))
        assertTrue(isPacked("Convolver/Church.wav.packed"))
        assertFalse(isPacked("Convolver/SwapChannels.wav"))
    }

    @Test
    fun unpackingGivesBackTheOriginalBytes() {
        val original = ByteArray(300_000) { (it * 31 + it / 7).toByte() }
        val packed = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(original) } }.toByteArray()
        assertArrayEquals(original, ByteArrayInputStream(packed).unpackedIf(true).readBytes())
        assertArrayEquals(original, ByteArrayInputStream(original).unpackedIf(false).readBytes())
    }

    /** The shipped file must install as exactly the Church.wav that used to be stored as is. */
    @Test
    fun churchImpulseResponseInstallsUnchanged() {
        assertTrue("run from the app module", File("src/main/assets/Convolver/Church.wav.packed").isFile)
        val root = tmp.newFolder()
        assertTrue(AssetManagerExtensions.install(shipped, root, force = false))
        assertEquals(
            "28aca4dc43f449f3f7609470473fc9cb66e19acb284be265ad801539d8c7bf81",
            sha256(File(root, "Convolver/Church.wav"))
        )
        val left = File(root, "Convolver").list()!!.filter { it.endsWith(".part") || it.endsWith(".packed") }
        assertTrue("left over: $left", left.isEmpty())
    }

    @Test
    fun editedChurchFileSurvivesWithoutForceAndIsReplacedWithIt() {
        val root = tmp.newFolder()
        AssetManagerExtensions.install(shipped, root, force = false)
        val church = File(root, "Convolver/Church.wav")
        val original = sha256(church)
        church.writeText("mine")
        AssetManagerExtensions.install(shipped, root, force = false)
        assertEquals("mine", church.readText())
        AssetManagerExtensions.install(shipped, root, force = true)
        assertEquals(original, sha256(church))
    }
}
