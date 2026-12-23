package me.timschneeberger.rootlessjamesdsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The per-app language list (res/xml/locales_config.xml) against the translations
 * that are really there. A listed language needs at least [MIN_SHARE] of the
 * strings, so a translation that is barely started is not offered. A translation
 * that grows past that share should be listed, or nobody can pick it.
 */
class LocaleConfigTest {
    private val res = File("src/main/res")
    private val android = "http://schemas.android.com/apk/res/android"

    private fun parse(file: File) = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(file)

    private fun Element.children(tag: String) = getElementsByTagName(tag).let { list ->
        (0 until list.length).map { list.item(it) as Element }
    }

    private fun stringNames(file: File, translatableOnly: Boolean = false): Set<String> =
        if (!file.isFile) emptySet()
        else parse(file).documentElement.children("string")
            .filter { !translatableOnly || it.getAttribute("translatable") != "false" }
            .map { it.getAttribute("name") }
            .toSet()

    private val baseStrings by lazy { stringNames(File(res, "values/strings.xml"), translatableOnly = true) }

    private fun share(folder: File) =
        (stringNames(File(folder, "strings.xml")) intersect baseStrings).size.toDouble() / baseStrings.size

    private val listed by lazy {
        parse(File(res, "xml/locales_config.xml")).documentElement
            .children("locale").map { it.getAttributeNS(android, "name") }
    }

    /** values-xx[-rYY] folder for a BCP 47 tag; Android keeps the old codes for a few languages. */
    private fun folderFor(tag: String): String {
        val parts = tag.split('-')
        val language = when (parts[0]) {
            "id" -> "in"
            "he" -> "iw"
            "yi" -> "ji"
            else -> parts[0]
        }
        return if (parts.size > 1) "values-$language-r${parts[1]}" else "values-$language"
    }

    private val translationFolders by lazy {
        res.listFiles()!!.filter {
            it.isDirectory && it.name.startsWith("values-") && File(it, "strings.xml").isFile
        }
    }

    @Test
    fun englishComesFirst() {
        assertEquals("en", listed.first())
        assertEquals("no language listed twice", listed.size, listed.toSet().size)
    }

    @Test
    fun listedLanguagesAreTranslated() {
        listed.drop(1).forEach { tag ->
            val folder = File(res, folderFor(tag))
            assertTrue("$tag has no ${folder.name}", File(folder, "strings.xml").isFile)
            assertTrue("$tag is only ${(share(folder) * 100).toInt()}% translated",
                share(folder) >= MIN_SHARE)
        }
    }

    @Test
    fun translatedLanguagesAreListed() {
        val folders = listed.drop(1).map(::folderFor).toSet()
        translationFolders.filter { share(it) >= MIN_SHARE }.forEach {
            assertTrue("${it.name} is ${(share(it) * 100).toInt()}% translated but not in locales_config.xml",
                it.name in folders)
        }
    }

    @Test
    fun manifestPointsAtTheList() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:localeConfig=\"@xml/locales_config\""))
    }

    companion object {
        /** A fifth, as the comment in locales_config.xml says. */
        private const val MIN_SHARE = 0.2
    }
}
