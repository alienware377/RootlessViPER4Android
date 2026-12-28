package me.timschneeberger.rootlessjamesdsp.session.rootless

import me.timschneeberger.rootlessjamesdsp.R
import android.content.Intent
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.model.rootless.SessionRecordingPolicyEntry
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioPolicyServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.rootless.CaptureBlockNotice.App
import me.timschneeberger.rootlessjamesdsp.session.rootless.CaptureBlockNotice.ShizukuHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureBlockNoticeTest {

    private val browser = AudioSessionDumpEntry(10228, "com.example.browser", "USAGE_MEDIA", "CONTENT_TYPE_MUSIC")
    private val player = AudioSessionDumpEntry(10300, "com.example.player", "USAGE_MEDIA", "CONTENT_TYPE_MUSIC")
    private val game = AudioSessionDumpEntry(10400, "com.example.game", "USAGE_GAME", "CONTENT_TYPE_SONIFICATION")

    private val browserBlocks = SessionRecordingPolicyEntry(10228, "com.example.browser", isRestricted = true)
    private val playerBlocks = SessionRecordingPolicyEntry(10300, "com.example.player", isRestricted = true)
    private val gameAllows = SessionRecordingPolicyEntry(10400, "com.example.game", isRestricted = false)

    private fun CaptureBlockNotice.run(
        sessions: List<AudioSessionDumpEntry>,
        policies: List<SessionRecordingPolicyEntry>,
        screenCapture: Boolean = true,
        skipped: (Int, String) -> Boolean = { _, _ -> false },
        dismissed: Set<String> = emptySet(),
    ) = update(screenCapture, sessions, policies, skipped) { dismissed }

    @Test
    fun `a playing app that blocks capture gets a notice`() {
        val result = CaptureBlockNotice().run(listOf(browser, game), listOf(browserBlocks, gameAllows))
        assertEquals(listOf(App(10228, "com.example.browser")), result.playing)
        assertEquals(listOf(App(10228, "com.example.browser")), result.fresh)
    }

    @Test
    fun `an app that blocks capture but is not playing gets none`() {
        val result = CaptureBlockNotice().run(listOf(game), listOf(browserBlocks, gameAllows))
        assertTrue(result.playing.isEmpty())
        assertTrue(result.fresh.isEmpty())
    }

    @Test
    fun `an app that allows capture gets none`() {
        val result = CaptureBlockNotice().run(listOf(game), listOf(gameAllows))
        assertTrue(result.playing.isEmpty())
    }

    @Test
    fun `a call or notification sound from a blocking app gets none`() {
        val call = browser.copy(usage = "USAGE_VOICE_COMMUNICATION")
        val result = CaptureBlockNotice().run(listOf(call), listOf(browserBlocks))
        assertTrue(result.playing.isEmpty())
    }

    @Test
    fun `nothing is said with the Shizuku method`() {
        val result = CaptureBlockNotice().run(listOf(browser), listOf(browserBlocks), screenCapture = false)
        assertTrue(result.playing.isEmpty())
        assertTrue(result.fresh.isEmpty())
    }

    @Test
    fun `an app left out by the app list gets none`() {
        val result = CaptureBlockNotice().run(
            listOf(browser, player),
            listOf(browserBlocks, playerBlocks),
            skipped = { uid, _ -> uid == browser.uid },
        )
        assertEquals(listOf("com.example.player"), result.playing.map { it.packageName })
    }

    @Test
    fun `an app dismissed for good gets none`() {
        val result = CaptureBlockNotice().run(listOf(browser), listOf(browserBlocks), dismissed = setOf("com.example.browser"))
        assertTrue(result.playing.isEmpty())
        assertTrue(result.fresh.isEmpty())
        // Still not processed, so it stays out of the "Active apps" line
        assertEquals(listOf(App(10228, "com.example.browser")), result.blocked)
    }

    @Test
    fun `every playing blocking app is listed as blocked, named or not`() {
        val result = CaptureBlockNotice().run(
            listOf(player, browser),
            listOf(browserBlocks, playerBlocks),
            dismissed = setOf("com.example.player"),
        )
        assertEquals(listOf("com.example.browser", "com.example.player"), result.blocked.map { it.packageName })
        assertEquals(listOf("com.example.browser"), result.playing.map { it.packageName })
        assertEquals(listOf("com.example.browser"), result.fresh.map { it.packageName })
    }

    @Test
    fun `the notice is given once per start`() {
        val notice = CaptureBlockNotice()
        assertEquals(1, notice.run(listOf(browser), listOf(browserBlocks)).fresh.size)

        // Still playing: the status line keeps naming it, without a new notice
        val again = notice.run(listOf(browser), listOf(browserBlocks))
        assertEquals(1, again.playing.size)
        assertTrue(again.fresh.isEmpty())

        // Stopped and started playing again in the same run: still no new notice
        assertTrue(notice.run(emptyList(), listOf(browserBlocks)).playing.isEmpty())
        assertTrue(notice.run(listOf(browser), listOf(browserBlocks)).fresh.isEmpty())

        // A new processing start
        notice.reset()
        assertEquals(1, notice.run(listOf(browser), listOf(browserBlocks)).fresh.size)
    }

    @Test
    fun `several apps are each reported once`() {
        val notice = CaptureBlockNotice()
        val first = notice.run(listOf(browser, game), listOf(browserBlocks, playerBlocks, gameAllows))
        assertEquals(listOf("com.example.browser"), first.fresh.map { it.packageName })

        val second = notice.run(listOf(player, browser, game), listOf(browserBlocks, playerBlocks, gameAllows))
        assertEquals(listOf("com.example.browser", "com.example.player"), second.playing.map { it.packageName })
        assertEquals(listOf("com.example.player"), second.fresh.map { it.packageName })
    }

    @Test
    fun `an app with several sessions is named once`() {
        val result = CaptureBlockNotice().run(listOf(browser, browser.copy(content = "CONTENT_TYPE_MOVIE")), listOf(browserBlocks))
        assertEquals(1, result.playing.size)
        assertEquals(1, result.fresh.size)
    }

    @Test
    fun `a session is matched by package when the uid lookup failed`() {
        val unknownUid = browserBlocks.copy(uid = -1)
        val result = CaptureBlockNotice().run(listOf(browser), listOf(unknownUid))
        assertEquals(listOf(App(10228, "com.example.browser")), result.playing)
    }

    @Test
    fun `a session listed only by uid is matched by uid`() {
        // The dump shows the uid as the package when no package was found for it
        val result = CaptureBlockNotice().run(listOf(browser.copy(packageName = "10228")), listOf(browserBlocks))
        assertEquals(listOf(App(10228, "com.example.browser")), result.playing)
    }

    @Test
    fun `the dismissed list is only read when there is something to report`() {
        var reads = 0
        val notice = CaptureBlockNotice()
        notice.update(true, listOf(game), listOf(browserBlocks, gameAllows), { _, _ -> false }) { reads++; emptySet() }
        notice.update(true, listOf(browser), emptyList(), { _, _ -> false }) { reads++; emptySet() }
        assertEquals(0, reads)
        notice.update(true, listOf(browser), listOf(browserBlocks), { _, _ -> false }) { reads++; emptySet() }
        assertEquals(1, reads)
    }

    @Test
    fun `Shizuku is only suggested on rootless builds with Android 13 or newer`() {
        assertEquals(ShizukuHint.TurnOn, CaptureBlockNotice.shizukuHint(isRootless = true, sdkInt = 33, settingOn = false))
        assertEquals(ShizukuHint.TurnOn, CaptureBlockNotice.shizukuHint(isRootless = true, sdkInt = 35, settingOn = false))
        assertEquals(ShizukuHint.None, CaptureBlockNotice.shizukuHint(isRootless = true, sdkInt = 32, settingOn = false))
        assertEquals(ShizukuHint.None, CaptureBlockNotice.shizukuHint(isRootless = false, sdkInt = 35, settingOn = false))
        assertEquals(ShizukuHint.None, CaptureBlockNotice.shizukuHint(isRootless = false, sdkInt = 35, settingOn = true))
    }

    @Test
    fun `with Capture with Shizuku already on the notice does not say to turn it on`() {
        // This run fell back to screen capture, for example after a restart without Shizuku
        val hint = CaptureBlockNotice.shizukuHint(isRootless = true, sdkInt = 34, settingOn = true)
        assertEquals(ShizukuHint.StartShizuku, hint)
        val parts = CaptureBlockNotice.messageParts(hint, muted = false)
        assertFalse(R.string.capture_blocked_hint_shizuku_off in parts)
        assertTrue(R.string.capture_blocked_hint_shizuku_start in parts)
        assertFalse(CaptureBlockNotice.opensSettings(hint, muted = false))
    }

    @Test
    fun `the notice text fits the settings`() {
        assertEquals(
            listOf(R.string.capture_blocked_text),
            CaptureBlockNotice.messageParts(ShizukuHint.None, muted = false)
        )
        assertEquals(
            listOf(R.string.capture_blocked_text, R.string.capture_blocked_hint_shizuku_off),
            CaptureBlockNotice.messageParts(ShizukuHint.TurnOn, muted = false)
        )
        // Unsupported apps not excluded: the app is muted, so the notice says so and how to hear it
        assertEquals(
            listOf(R.string.capture_blocked_text_muted, R.string.capture_blocked_hint_exclude),
            CaptureBlockNotice.messageParts(ShizukuHint.None, muted = true)
        )
        assertEquals(
            listOf(R.string.capture_blocked_text_muted, R.string.capture_blocked_hint_shizuku_off, R.string.capture_blocked_hint_exclude),
            CaptureBlockNotice.messageParts(ShizukuHint.TurnOn, muted = true)
        )
        assertTrue(CaptureBlockNotice.opensSettings(ShizukuHint.TurnOn, muted = false))
        assertTrue(CaptureBlockNotice.opensSettings(ShizukuHint.None, muted = true))
        assertFalse(CaptureBlockNotice.opensSettings(ShizukuHint.None, muted = false))
    }

    @Test
    fun `a blocked app is left out of the active apps`() {
        val blocked = listOf(App(10228, "com.example.browser"))
        assertTrue(CaptureBlockNotice.isBlockedSession(10228, "com.example.browser", blocked))
        // Rootless sessions may carry only the uid
        assertTrue(CaptureBlockNotice.isBlockedSession(10228, "10228", blocked))
        assertFalse(CaptureBlockNotice.isBlockedSession(10300, "com.example.player", blocked))
        assertFalse(CaptureBlockNotice.isBlockedSession(10228, "com.example.browser", emptyList()))
    }

    @Test
    fun `a paused or idle player does not count as playing`() {
        val dump = AudioServiceDump(
            hashMapOf(1 to browser, 2 to player, 3 to game),
            quietSessions = setOf(1, 3)
        )
        val playing = CaptureBlockNotice.playingSessions(dump)
        assertEquals(listOf(player), playing)

        val notice = CaptureBlockNotice()
        val result = notice.run(playing, listOf(browserBlocks, playerBlocks))
        assertEquals(listOf("com.example.player"), result.playing.map { it.packageName })
    }

    @Test
    fun `a dump without player states counts every session as playing`() {
        val dump = AudioPolicyServiceDump(hashMapOf(1 to browser, 2 to player), hashMapOf())
        assertEquals(setOf(browser, player), CaptureBlockNotice.playingSessions(dump).toSet())
    }

    private data class Taken(override var uid: Int, override var packageName: String) : IEffectSession

    @Test
    fun `an app is muted only when it was taken in and unsupported apps are not excluded`() {
        val app = App(10228, "com.example.browser")
        val taken = listOf(Taken(10228, "com.example.browser"), Taken(10300, "com.example.player"))
        assertTrue(CaptureBlockNotice.isMuted(excludeRestricted = false, app, taken))
        // Excluded: never captured, never muted
        assertFalse(CaptureBlockNotice.isMuted(excludeRestricted = true, app, taken))
        // Not taken in (only a placeholder for it): it is heard, unprocessed
        assertFalse(CaptureBlockNotice.isMuted(excludeRestricted = false, app, listOf(Taken(10300, "com.example.player"))))
        assertFalse(CaptureBlockNotice.isMuted(excludeRestricted = false, app, emptyList()))
    }

    private val ignored = setOf("com.example.assistant")
    private fun leftOut(allowlist: Boolean, listed: List<Int>, uid: Int, pkg: String = "pkg.u$uid") =
        CaptureBlockNotice.isLeftOut(allowlist, listed, ignored::contains, uid, pkg)

    @Test
    fun `the app list decides which apps are left out`() {
        // Blocklist: the listed apps are left out, all others are captured
        assertTrue(leftOut(allowlist = false, listed = listOf(10228), uid = 10228))
        assertFalse(leftOut(allowlist = false, listed = listOf(10228), uid = 10300))
        assertFalse(leftOut(allowlist = false, listed = emptyList(), uid = 10300))

        // Allowlist: only the listed apps are captured
        assertFalse(leftOut(allowlist = true, listed = listOf(10228), uid = 10228))
        assertTrue(leftOut(allowlist = true, listed = listOf(10228), uid = 10300))
        // An empty allowlist captures every app
        assertFalse(leftOut(allowlist = true, listed = emptyList(), uid = 10300))

        // Apps that are never processed are left out in both modes
        assertTrue(leftOut(allowlist = false, listed = emptyList(), uid = 10500, pkg = "com.example.assistant"))
        assertTrue(leftOut(allowlist = true, listed = listOf(10500), uid = 10500, pkg = "com.example.assistant"))
        assertTrue(leftOut(allowlist = true, listed = emptyList(), uid = 10500, pkg = "com.example.assistant"))
    }

    @Test
    fun `a notice still showing is posted again in a new language`() {
        val notice = CaptureBlockNotice()
        val browserNotice = CaptureBlockNotice.Posted(ShizukuHint.TurnOn, muted = true, locales = "en-US")
        val playerNotice = CaptureBlockNotice.Posted(ShizukuHint.None, muted = false, locales = "en-US")
        notice.posted("com.example.browser", browserNotice)
        notice.posted("com.example.player", playerNotice)

        // Same language: nothing to do
        assertTrue(notice.toRepost(setOf("com.example.browser", "com.example.player"), "en-US").isEmpty())

        // The player notice was swiped away or turned off: only the other one comes back, as it was
        assertEquals(
            mapOf("com.example.browser" to browserNotice),
            notice.toRepost(setOf("com.example.browser"), "de-DE")
        )

        // Once posted in the new language it is not posted again
        notice.posted("com.example.browser", browserNotice.copy(locales = "de-DE"))
        assertTrue(notice.toRepost(setOf("com.example.browser"), "de-DE").isEmpty())

        // A new start forgets them; their notices were taken down
        notice.reset()
        assertTrue(notice.toRepost(setOf("com.example.browser"), "fr-FR").isEmpty())
    }

    @Test
    fun `the settings open on top of the app instead of replacing it`() {
        val settings = CaptureBlockNotice.openFlags(opensSettings = true)
        assertEquals(0, settings and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        assertTrue(settings and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        val main = CaptureBlockNotice.openFlags(opensSettings = false)
        assertTrue(main and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0)
    }
}
