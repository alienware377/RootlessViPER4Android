package me.timschneeberger.rootlessjamesdsp.session.rootless

import android.content.ContextWrapper
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.session.dump.SessionlessPlayers
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioPolicyServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber

/** Bookkeeping for players the audio service lists without a session id (AAudio streams). */
class SessionlessPlayersTest {

    private fun media(uid: Int) = AudioSessionDumpEntry(uid, "pkg.u$uid", "USAGE_MEDIA", "CONTENT_TYPE_UNKNOWN")
    private fun voice(uid: Int) = AudioSessionDumpEntry(uid, "pkg.u$uid", "AUDIO_USAGE_VOICE_COMMUNICATION", "AUDIO_CONTENT_TYPE_SPEECH")

    private fun policy(vararg sessions: Pair<Int, AudioSessionDumpEntry>) =
        AudioPolicyServiceDump(hashMapOf(*sessions), hashMapOf())

    private fun database(muteEffects: Boolean): RootlessSessionDatabase {
        val db = RootlessSessionDatabase(object : ContextWrapper(null) {
            override fun getPackageName() = "test.app"
        })
        db.nameForUid = { "pkg.u$it" }
        db.ownUid = { 10999 }
        db.attachMuteEffects = muteEffects
        return db
    }

    // Two sessionless players from different uids, and one from a uid that also has a player
    // with a real session id. Nothing in the policy dump for them.
    private val mixed = AudioServiceDump(
        hashMapOf(123 to media(10300)),
        listOf(media(10228), media(10229), media(10300))
    )

    @Test
    fun keysDoNotCollide() {
        val resolved = SessionlessPlayers.resolve(mixed, null)
        assertEquals(
            setOf(123, SessionlessPlayers.keyFor(10228), SessionlessPlayers.keyFor(10229)),
            resolved.sessions.keys
        )
        assertEquals(10228, resolved.sessions[SessionlessPlayers.keyFor(10228)]!!.uid)
        assertEquals(10229, resolved.sessions[SessionlessPlayers.keyFor(10229)]!!.uid)
        // The real session is untouched.
        assertEquals(media(10300), resolved.sessions[123])
        assertTrue(resolved.sessions.keys.none { it == 0 || it == -1 })
        assertTrue(SessionlessPlayers.isPlaceholder(SessionlessPlayers.keyFor(0)))
        assertFalse(SessionlessPlayers.isPlaceholder(-1))
        assertFalse(SessionlessPlayers.isPlaceholder(0))
    }

    @Test
    fun twoSessionlessPlayersOfOneUidShareOneEntry() {
        val resolved = SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(), listOf(media(10228), media(10228))), null)
        assertEquals(setOf(SessionlessPlayers.keyFor(10228)), resolved.sessions.keys)
    }

    @Test
    fun thePolicyDumpSuppliesTheRealSession() {
        val resolved = SessionlessPlayers.resolve(
            mixed,
            policy(
                4321 to media(10228),
                4322 to voice(10228),       // not captured, so never muted
                123 to media(10300),        // already listed
                0 to media(10229),          // the output mix is never a match
                77 to media(10555),         // another app
            )
        )
        assertEquals(
            setOf(123, 4321, SessionlessPlayers.keyFor(10229)),
            resolved.sessions.keys
        )
    }

    @Test
    fun playersThatAreNotCapturedAreIgnored() {
        val resolved = SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(), listOf(voice(10228))), policy(4322 to voice(10228)))
        assertTrue(resolved.sessions.isEmpty())
    }

    @Test
    fun withoutSessionlessPlayersTheDumpIsUnchanged() {
        val dump = AudioServiceDump(hashMapOf(123 to media(10300)))
        assertTrue(dump === SessionlessPlayers.resolve(dump, policy(4321 to media(10228))))
    }

    @Test
    fun withoutMuteEffectsEveryPlayerIsTracked() {
        val db = database(muteEffects = false)
        db.update(SessionlessPlayers.resolve(mixed, null))
        assertEquals(setOf(10228, 10229, 10300), db.sessionList.values.map { it.uid }.toSet())
        assertEquals(3, db.sessionList.size)

        // The excluded apps list applies to them as to any other.
        db.setExcludedUids(arrayOf(10228))
        assertEquals(setOf(10229, 10300), db.sessionList.values.map { it.uid }.toSet())
        db.update(SessionlessPlayers.resolve(mixed, null))
        assertEquals(setOf(10229, 10300), db.sessionList.values.map { it.uid }.toSet())

        // A player that stops is removed, without touching the others.
        db.setExcludedUids(arrayOf())
        db.update(SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(123 to media(10300)), listOf(media(10228))), null))
        assertEquals(setOf(10228, 10300), db.sessionList.values.map { it.uid }.toSet())
        db.update(AudioServiceDump(hashMapOf(123 to media(10300))))
        assertEquals(setOf(123), db.sessionList.keys)
    }

    @Test
    fun withMuteEffectsPlaceholdersAreNotProcessed() {
        val db = database(muteEffects = true)
        var problems = 0
        db.setOnAppProblemListener(object : RootlessSessionDatabase.OnAppProblemListener {
            override fun onAppProblemDetected(uid: Int) { problems++ }
        })

        db.update(SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(), listOf(media(10228), media(10229))), null))
        assertTrue(db.sessionList.isEmpty())

        // The reserved ids never get an effect, and that is not reported as a broken app.
        db.addSession(-1, 10228, "pkg.u10228")
        db.addSession(0, 10228, "pkg.u10228")
        assertTrue(db.sessionList.isEmpty())
        assertEquals(0, problems)
    }

    private fun track(uid: Int, usage: String = "AUDIO_USAGE_MEDIA", flags: Int = 0) =
        AudioSessionDumpEntry(uid, "pkg.u$uid", usage, "AUDIO_CONTENT_TYPE_UNKNOWN", flags)

    @Test
    fun onlySessionsWithThePlayersUsageAreTaken() {
        // A recording client prints usage UNKNOWN; a stream that plays has the player's usage.
        val resolved = SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(), listOf(media(10228))),
            policy(4400 to track(10228, "AUDIO_USAGE_UNKNOWN"), 4321 to track(10228))
        )
        assertEquals(setOf(4321), resolved.sessions.keys)
        assertEquals(setOf(4321), resolved.resolvedSessions)

        // With only the other one listed, the player keeps its placeholder.
        val alone = SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(), listOf(media(10228))),
            policy(4400 to track(10228, "AUDIO_USAGE_UNKNOWN"))
        )
        assertEquals(setOf(SessionlessPlayers.keyFor(10228)), alone.sessions.keys)
        assertTrue(alone.resolvedSessions.isEmpty())
    }

    @Test
    fun sessionsThatOptedOutOfCaptureAreNotTaken() {
        val game = AudioSessionDumpEntry(10400, "pkg.u10400", "USAGE_GAME", "CONTENT_TYPE_UNKNOWN")
        val resolved = SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(), listOf(game)),
            policy(4600 to track(10400, "AUDIO_USAGE_GAME", flags = 0x1400),
                4601 to track(10400, "AUDIO_USAGE_GAME", flags = 0x800))
        )
        assertEquals(setOf(4601), resolved.sessions.keys)
    }

    @Test
    fun aSessionThatIsNotCapturedDoesNotHideThePlayer() {
        // The uid's call session is dropped by the database, so the player still needs its entry.
        val resolved = SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(200 to voice(10228)), listOf(media(10228))), null)
        assertEquals(setOf(200, SessionlessPlayers.keyFor(10228)), resolved.sessions.keys)

        val db = database(muteEffects = false)
        db.update(resolved)
        assertEquals(setOf(SessionlessPlayers.keyFor(10228)), db.sessionList.keys)
    }

    @Test
    fun aLookupSessionWithoutAMuteEffectIsSkippedQuietly() {
        val db = database(muteEffects = true)
        var problems = 0
        var makes = 0
        db.makeMuteEffect = { _, _ -> makes++; null }
        db.setOnAppProblemListener(object : RootlessSessionDatabase.OnAppProblemListener {
            override fun onAppProblemDetected(uid: Int) { problems++ }
        })
        val chrome = SessionlessPlayers.resolve(
            AudioServiceDump(hashMapOf(), listOf(media(10228))), policy(4321 to track(10228)))

        db.update(chrome)
        db.update(chrome)
        assertTrue(db.sessionList.isEmpty())
        assertEquals(0, problems)
        // Not tried again while it stays listed.
        assertEquals(1, makes)

        // Once it is gone it may be tried again.
        db.update(AudioServiceDump(hashMapOf()))
        db.update(chrome)
        assertEquals(2, makes)
        assertEquals(0, problems)

        // A session the audio service lists itself is still reported when it fails.
        db.update(AudioServiceDump(hashMapOf(500 to media(10300))))
        assertEquals(1, problems)
    }

    @Test
    fun aRefusedPlaceholderIsWarnedAboutOnce() {
        val warnings = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (priority >= 5 /* Log.WARN */) warnings.add(message)
            }
        }
        Timber.plant(tree)
        try {
            val db = database(muteEffects = true)
            val chrome = SessionlessPlayers.resolve(
                AudioServiceDump(hashMapOf(), listOf(media(10228))), null)
            repeat(3) { db.update(chrome) }
            assertEquals(1, warnings.size)

            // It leaves and comes back: that is worth a new warning.
            db.update(AudioServiceDump(hashMapOf()))
            db.update(chrome)
            assertEquals(2, warnings.size)
        } finally {
            Timber.uproot(tree)
        }
    }
}
