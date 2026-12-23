package me.timschneeberger.rootlessjamesdsp.session.shared

import android.content.ContextWrapper
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionFilterTest {
    private class Session(override var uid: Int, override var packageName: String) : IEffectSession

    private class Db : BaseSessionDatabase(object : ContextWrapper(null) {
        override fun getPackageName() = "test.app"
    }) {
        val removed = mutableListOf<Int>()
        override fun shouldAcceptSessionDump(id: Int, session: AudioSessionDumpEntry) = true
        override fun shouldAddSession(id: Int, uid: Int, packageName: String) = true
        override fun createSession(id: Int, uid: Int, packageName: String): IEffectSession = Session(uid, packageName)
        override fun onSessionRemoved(item: IEffectSession) { removed += item.uid }
    }

    private val db = Db()

    @Test
    fun anEmptyAllowListTakesNothingIn() {
        db.setAllowedUids(arrayOf())
        db.addSession(1, 10123, "a")
        db.addSession(2, 10200, "b")
        assertTrue(db.sessionList.isEmpty())
    }

    // The service holds every session back until its first recorder sets the
    // real filter, and the sessions polled after that follow the filter.
    @Test
    fun sessionsFollowTheFilterSetAfterTheHold() {
        db.setAllowedUids(arrayOf())
        db.addSession(1, 10123, "a")

        db.setAllowedUids(arrayOf(10123))
        db.setExcludedUids(arrayOf())
        db.addSession(1, 10123, "a")
        db.addSession(2, 10200, "b")

        assertEquals(setOf(10123), db.sessionList.values.map { it.uid }.toSet())
    }

    @Test
    fun theExcludeModeTakesEverythingNotExcludedAfterTheHold() {
        db.setAllowedUids(arrayOf())
        db.setAllowedUids(null)
        db.setExcludedUids(arrayOf(10200))
        db.addSession(1, 10123, "a")
        db.addSession(2, 10200, "b")

        assertEquals(setOf(10123), db.sessionList.values.map { it.uid }.toSet())
    }

    @Test
    fun settingTheAllowListDropsSessionsItLeavesOut() {
        db.addSession(1, 10123, "a")
        db.addSession(2, 10200, "b")

        db.setAllowedUids(arrayOf(10123))

        assertEquals(setOf(10123), db.sessionList.values.map { it.uid }.toSet())
        assertEquals(listOf(10200), db.removed)
    }
}
