package me.timschneeberger.rootlessjamesdsp.utils.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.time.Duration.Companion.hours

class CacheCleanupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(root: File, path: String): File =
        File(root, path).apply { parentFile!!.mkdirs(); writeText("x") }

    private fun fakeCacheDir(): File = tmp.newFolder("cache").also {
        listOf(
            "squig/site_ab_12", "matcheq/commit.txt", "matcheq/abc/INDEX.md", "github/1.c",
            "application.log", "releases/old.apk", "releases/new.apk", "temporary/t1",
            "preset/dsp_eq.xml", "preset_layout/layout", "restore/dsp_x.xml", "liveprog", "metadata",
        ).forEach { p -> file(it, p) }
    }

    @Test
    fun startRemovesOnlyTheLeftoversOfInterruptedLoads() {
        val dir = fakeCacheDir()
        Cache.removeLeftovers(dir)
        listOf("preset", "preset_layout", "restore", "liveprog", "metadata").forEach {
            assertFalse("$it should be gone", File(dir, it).exists())
        }
        listOf(
            "squig/site_ab_12", "matcheq/commit.txt", "matcheq/abc/INDEX.md", "github/1.c",
            "application.log", "releases/old.apk", "temporary/t1",
        ).forEach { assertTrue("$it should stay", File(dir, it).exists()) }
    }

    @Test
    fun leftoversAreMovedAsideAndDeletedLater() {
        val dir = fakeCacheDir()
        Cache.removeLeftovers(dir)
        val aside = dir.listFiles()!!.filter { it.name.startsWith(".stale-") }
        assertTrue(aside.size == 5)
        assertTrue(aside.any { File(it, "dsp_eq.xml").exists() })

        // The next run (or the clean-up thread) deletes them; nothing else goes.
        Cache.cleanup(dir, aged = emptyList())
        assertTrue(dir.listFiles()!!.none { it.name.startsWith(".stale-") })
        assertTrue(File(dir, "squig/site_ab_12").exists())
        assertTrue(File(dir, "application.log").exists())
    }

    @Test
    fun aNewLoadStartsInAFreshFolderAfterTheMoveAside() {
        val dir = fakeCacheDir()
        Cache.removeLeftovers(dir)
        assertFalse(File(dir, "preset").exists())
        File(dir, "preset/dsp_new.xml").apply { parentFile!!.mkdirs(); writeText("n") }
        Cache.cleanup(dir, aged = emptyList())
        assertTrue(File(dir, "preset/dsp_new.xml").exists())
    }

    @Test
    fun removingLeftoversFromAnEmptyCacheIsHarmless() {
        Cache.removeLeftovers(tmp.newFolder("empty"))
    }

    @Test
    fun agingRemovesOnlyOldReleaseAndTemporaryFiles() {
        val dir = fakeCacheDir()
        val now = 1_000_000_000_000L
        val used = mapOf(
            "old.apk" to now / 1000 - 48 * 3600L,
            "new.apk" to now / 1000 - 3600L,
            "t1" to now / 1000 - 2 * 3600L,
        )
        Cache.cleanup(
            dir,
            aged = listOf(Pair("releases", 24.hours), Pair("temporary", 1.hours)),
            lastUsed = { used[it.name] },
            nowMs = now,
        )
        assertFalse(File(dir, "releases/old.apk").exists())
        assertTrue(File(dir, "releases/new.apk").exists())
        assertFalse(File(dir, "temporary/t1").exists())
        listOf("squig/site_ab_12", "matcheq/commit.txt", "github/1.c", "application.log", "preset/dsp_eq.xml")
            .forEach { assertTrue("$it should stay", File(dir, it).exists()) }
    }

    @Test
    fun agingEverythingEmptiesTheTwoFoldersAndNothingElse() {
        val dir = fakeCacheDir()
        Cache.cleanup(
            dir,
            aged = listOf(Pair("releases", kotlin.time.Duration.ZERO), Pair("temporary", kotlin.time.Duration.ZERO)),
            lastUsed = { null },
        )
        assertFalse(File(dir, "releases/old.apk").exists())
        assertFalse(File(dir, "releases/new.apk").exists())
        assertFalse(File(dir, "temporary/t1").exists())
        assertTrue(File(dir, "squig/site_ab_12").exists())
    }

    @Test
    fun anUnreadableAccessTimeKeepsTheFile() {
        val dir = fakeCacheDir()
        Cache.cleanup(dir, aged = listOf(Pair("releases", 24.hours)), lastUsed = { null })
        assertTrue(File(dir, "releases/old.apk").exists())
    }
}
