package me.timschneeberger.rootlessjamesdsp.utils.extensions

import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.destinationFor
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.isGzipped
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.unpackedIf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class AssetManagerExtensionsTest {
    @Test
    fun gzippedAssetIsWrittenWithoutTheSuffix() {
        assertEquals("/data/Convolver/Church.wav", destinationFor("Convolver/Church.wav.packed", "/data"))
        assertEquals("/data/DDC/a.vdc", destinationFor("DDC/a.vdc", "/data"))
        assertTrue(isGzipped("Convolver/Church.wav.packed"))
        assertFalse(isGzipped("Convolver/SwapChannels.wav"))
    }

    @Test
    fun unpackingGivesBackTheOriginalBytes() {
        val original = ByteArray(300_000) { (it * 31 + it / 7).toByte() }
        val packed = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(original) } }.toByteArray()
        assertArrayEquals(original, ByteArrayInputStream(packed).unpackedIf(true).readBytes())
        assertArrayEquals(original, ByteArrayInputStream(original).unpackedIf(false).readBytes())
    }

    /** The shipped file must unpack to exactly the Church.wav that used to be stored as is. */
    @Test
    fun churchImpulseResponseIsUnchanged() {
        val packed = File("src/main/assets/Convolver/Church.wav.packed")
        assertTrue("run from the app module: ${packed.absolutePath}", packed.isFile)
        val digest = MessageDigest.getInstance("SHA-256")
        packed.inputStream().unpackedIf(true).use { s ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        assertEquals("28aca4dc43f449f3f7609470473fc9cb66e19acb284be265ad801539d8c7bf81", hex)
    }
}
