package me.timschneeberger.rootlessjamesdsp.backup

import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp
import me.timschneeberger.rootlessjamesdsp.preference.BackupMaximumPreference
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.ProfileCarryOver
import me.timschneeberger.rootlessjamesdsp.utils.ProfileManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateBackupTest {

    @Test
    fun `app settings come back with their types`() {
        val settings = mapOf(
            "appearance_theme_mode" to "2",
            "appearance_pure_black" to true,
            "editor_font_size" to 14,
            "some_long" to 1234567890123L,
            "some_float" to 0.25f,
            "some_set" to setOf("b", "a"),
        )
        val back = AppStateBackup.decodeSettings(AppStateBackup.encodeSettings(settings, emptySet()))
        assertEquals(settings, back)
    }

    @Test
    fun `settings tied to this phone are left out`() {
        val json = AppStateBackup.encodeSettings(mapOf("backup_location" to "content://x", "keep" to "1"), setOf("backup_location"))
        assertEquals(mapOf("keep" to "1"), AppStateBackup.decodeSettings(json))
    }

    @Test
    fun `the same settings always give the same file`() {
        // The unchanged check compares file contents, so order must not matter
        val a = AppStateBackup.encodeSettings(linkedMapOf("b" to 1, "a" to setOf("y", "x")), emptySet())
        val b = AppStateBackup.encodeSettings(linkedMapOf("a" to setOf("x", "y"), "b" to 1), emptySet())
        assertEquals(a, b)
    }

    @Test
    fun `an unreadable entry does not lose the others`() {
        val back = AppStateBackup.decodeSettings("""{"a":{"type":"int","value":"x"},"b":{"type":"string","value":"ok"},"c":{"type":"what","value":1}}""")
        assertEquals(mapOf("b" to "ok"), back)
    }

    @Test
    fun `preset links per output go into a backup`() {
        // An app setting is carried unless it is listed as tied to this phone
        assertFalse(R.string.key_profile_preset_links in AppStateBackup.localKeys)
        val links = """{"bluetooth_aa_bb":"Bass.tar","speaker":"Flat.tar"}"""
        val back = AppStateBackup.decodeSettings(AppStateBackup.encodeSettings(mapOf("profile_preset_links" to links), emptySet()))
        assertEquals(mapOf("profile_preset_links" to links), back)
    }

    @Test
    fun `the carry over state goes into a backup with the profiles`() {
        // Kept next to the profile folders, so a restore puts back or replaces both together
        assertTrue(BackupManager.isKnownFile("profiles/${ProfileCarryOver.FILE_STATE}"))
        assertFalse(ProfileCarryOver.FILE_STATE.contains('/'))
        assertNotEquals(ProfileManager.FILE_PROFILE, ProfileCarryOver.FILE_STATE)
    }

    @Test
    fun `excluded apps are kept by package name`() {
        val apps = listOf(BlockedApp(10123, "com.example.player", "Player"), BlockedApp(10001, null, "Broken"))
        val back = AppStateBackup.decodeExcludedApps(AppStateBackup.encodeExcludedApps(apps))
        assertEquals(listOf(BlockedApp(10123, "com.example.player", "Player")), back)
    }

    @Test
    fun `apps dismissed from the capture block notice go into a backup`() {
        // A choice, not a fact about this phone, so it is carried over
        assertFalse(R.string.key_capture_blocked_dismissed in AppStateBackup.localKeys)
        val dismissed = mapOf("capture_blocked_dismissed" to setOf("com.example.player", "com.example.browser"))
        val back = AppStateBackup.decodeSettings(AppStateBackup.encodeSettings(dismissed, emptySet()))
        assertEquals(dismissed, back)
    }

    @Test
    fun `the new files go into a backup and older versions skip them`() {
        assertTrue(BackupManager.isKnownFile(AppStateBackup.FILE_SETTINGS))
        assertTrue(BackupManager.isKnownFile(AppStateBackup.FILE_EXCLUDED_APPS))
        // What 4.7.1 and earlier extract: dsp_ settings, the layout, sources,
        // profiles and library files. The app files must match none of those.
        for (name in listOf(AppStateBackup.FILE_SETTINGS, AppStateBackup.FILE_EXCLUDED_APPS)) {
            assertFalse(name.contains("dsp_"))
            assertFalse(name.startsWith("profiles/"))
            assertFalse(listOf("Convolver", "Liveprog", "DDC", "Presets", "Sofa").any { name.contains(it) })
        }
    }

    /**
     * Every settings file the app keeps must be in a backup or be left out on
     * purpose. A new PREF_ name that is neither fails here until it is placed.
     */
    @Test
    fun `every settings file is backed up or deliberately left out`() {
        val inBackup = setOf(Constants.PREF_APP, Constants.PREF_FILELIBRARY_SOURCES)
        // Internal state only: setup flags, notices, the installed asset version
        val leftOut = setOf(Constants.PREF_VAR)
        val names = Constants::class.java.fields
            .filter { it.name.startsWith("PREF_") && it.type == String::class.java }
            .map { it.get(null) as String }
        for (name in names) {
            assertTrue(
                "$name is neither backed up nor listed as left out",
                name.startsWith("dsp_") || name in inBackup || name in leftOut
            )
        }
    }

    @Test
    fun `maximum backups slider ends in unlimited and typed numbers go past it`() {
        assertEquals(0, BackupMaximumPreference.fromSlider(101))
        assertEquals(1, BackupMaximumPreference.fromSlider(1))
        assertEquals(100, BackupMaximumPreference.fromSlider(100))
        assertEquals(101, BackupMaximumPreference.sliderPosition(0))
        assertEquals(100, BackupMaximumPreference.sliderPosition(250))
        assertEquals(4, BackupMaximumPreference.parse("4"))
        assertEquals(250, BackupMaximumPreference.parse("250"))
        assertEquals(0, BackupMaximumPreference.parse("0"))
        assertEquals(2, BackupMaximumPreference.parse("x"))
    }
}
