package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.utils.PresetLinks.Resolved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresetLinksTest {
    private val links = mapOf("speaker" to "Flat.tar", "bluetooth_aa_bb" to "Bass.tar", "analog" to "Bass.tar")

    @Test
    fun `links come back as they were saved`() {
        assertEquals(links, PresetLinks.decode(PresetLinks.encode(links)))
    }

    @Test
    fun `the same links always give the same text`() {
        // Backups compare file contents, so the order a map was built in must not show
        val a = PresetLinks.encode(linkedMapOf("speaker" to "A.tar", "analog" to "B.tar"))
        val b = PresetLinks.encode(linkedMapOf("analog" to "B.tar", "speaker" to "A.tar"))
        assertEquals(a, b)
        assertEquals("""{"analog":"B.tar","speaker":"A.tar"}""", a)
    }

    @Test
    fun `unreadable or empty text gives no links`() {
        assertEquals(emptyMap<String, String>(), PresetLinks.decode(null))
        assertEquals(emptyMap<String, String>(), PresetLinks.decode(""))
        assertEquals(emptyMap<String, String>(), PresetLinks.decode("{}"))
        assertEquals(emptyMap<String, String>(), PresetLinks.decode("not json"))
        assertEquals(emptyMap<String, String>(), PresetLinks.decode("""["speaker"]"""))
        assertEquals(mapOf("usb_dac" to "A.tar"), PresetLinks.decode("""{"usb_dac":"A.tar","speaker":"","":"B.tar"}"""))
    }

    @Test
    fun `an output loads its preset only while the file is there`() {
        val present = setOf("Flat.tar")
        assertEquals(Resolved.Linked("Flat.tar"), PresetLinks.resolve(links, "speaker", present::contains))
        assertEquals(Resolved.Missing("Bass.tar"), PresetLinks.resolve(links, "analog", present::contains))
        assertEquals(Resolved.Own, PresetLinks.resolve(links, "usb_dac", present::contains))
    }

    @Test
    fun `setting and clearing a link`() {
        val set = PresetLinks.withLink(links, "usb_dac", "Flat.tar")
        assertEquals("Flat.tar", set["usb_dac"])
        assertEquals(links, PresetLinks.withLink(set, "usb_dac", null))
        assertEquals(links - "speaker", PresetLinks.withLink(links, "speaker", ""))
    }

    @Test
    fun `renaming a preset moves every link to it`() {
        val moved = PresetLinks.renamed(links, "Bass.tar", "Deep bass.tar")
        assertEquals(mapOf("speaker" to "Flat.tar", "bluetooth_aa_bb" to "Deep bass.tar", "analog" to "Deep bass.tar"), moved)
    }

    @Test
    fun `deleting a preset drops the links to it`() {
        assertEquals(mapOf("speaker" to "Flat.tar"), PresetLinks.removed(links, "Bass.tar"))
        assertEquals(links, PresetLinks.removed(links, "Other.tar"))
    }

    @Test
    fun `deleting the preset the playing output loads reloads that output`() {
        assertTrue(PresetLinks.removalHitsPlaying(links, "analog", "Bass.tar"))
        assertFalse(PresetLinks.removalHitsPlaying(links, "speaker", "Bass.tar"))
        assertFalse(PresetLinks.removalHitsPlaying(links, "usb_dac", "Bass.tar"))
        assertFalse(PresetLinks.removalHitsPlaying(links, null, "Bass.tar"))
    }

    @Test
    fun `deleting a profile drops its link`() {
        assertEquals(mapOf("speaker" to "Flat.tar"), PresetLinks.withoutProfiles(links, listOf("analog", "bluetooth_aa_bb")))
    }

    @Test
    fun `copying a profile copies its link`() {
        val copied = PresetLinks.copied(links, "speaker", listOf("analog", "usb_dac"))
        assertEquals("Flat.tar", copied["analog"])
        assertEquals("Flat.tar", copied["usb_dac"])
        // An output without a link passes on its own settings, so the destination's link goes
        val cleared = PresetLinks.copied(links, "usb_dac", listOf("analog"))
        assertEquals(null, cleared["analog"])
        assertEquals("Bass.tar", cleared["bluetooth_aa_bb"])
    }

    @Test
    fun `settings from a linked preset never count as own settings`() {
        val linked = Resolved.Linked("Bass.tar")
        val missing = Resolved.Missing("Bass.tar")
        // Known from the last load: that wins, even when the link changed since
        assertTrue(PresetLinks.playingFromLink(true, Resolved.Own))
        assertFalse(PresetLinks.playingFromLink(false, linked))
        // Not known (the app restarted): a link in use means the preset is playing
        assertTrue(PresetLinks.playingFromLink(null, linked))
        assertFalse(PresetLinks.playingFromLink(null, missing))
        assertFalse(PresetLinks.playingFromLink(null, Resolved.Own))
    }
}
