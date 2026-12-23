package me.timschneeberger.rootlessjamesdsp.session.dump

import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.session.dump.DumpManager.Method
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioPolicyServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionPolicyInfoDump
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionDumpSelectorTest {

    private val order = listOf(Method.AudioPolicyService, Method.AudioService, Method.AudioFlingerService)

    private enum class Out { NULL, EMPTY, FILLED, THROWS }

    private val entry = AudioSessionDumpEntry(10001, "com.example.player", "USAGE_MEDIA", "CONTENT_TYPE_MUSIC")

    private fun policy(out: Out): ISessionInfoDump? = when (out) {
        Out.NULL -> null
        Out.EMPTY -> AudioPolicyServiceDump(hashMapOf(), hashMapOf("com.example.player" to true))
        Out.FILLED -> AudioPolicyServiceDump(hashMapOf(5 to entry), hashMapOf("com.example.player" to false))
        Out.THROWS -> throw IllegalStateException("policy")
    }

    private fun service(out: Out): ISessionInfoDump? = when (out) {
        Out.NULL -> null
        Out.EMPTY -> AudioServiceDump(hashMapOf())
        Out.FILLED -> AudioServiceDump(hashMapOf(7 to entry))
        Out.THROWS -> throw IllegalStateException("service")
    }

    /** Providers with call counters, set to answer the same every time (the system's state is fixed here). */
    private class Fake(val p: Out, val s: Out, val owner: SessionDumpSelectorTest) {
        var policyCalls = 0
        var serviceCalls = 0
        fun dump(m: Method): ISessionInfoDump? = when (m) {
            Method.AudioPolicyService -> { policyCalls++; owner.policy(p) }
            Method.AudioService -> { serviceCalls++; owner.service(s) }
            Method.AudioFlingerService -> null
        }
    }

    /** The code this replaced: dumpSessions and, in the rootless manager, dumpCaptureAllowlistLog. */
    private fun legacy(active: Method, allowFallback: Boolean, f: Fake): Pair<ISessionInfoDump?, ISessionPolicyInfoDump?> {
        fun dumpSessions(): ISessionInfoDump? {
            var dump: ISessionInfoDump? = null
            try { dump = f.dump(active) } catch (ex: Exception) { }
            if (!allowFallback || (dump != null && dump.sessions.isNotEmpty())) return dump
            order.forEach {
                if (it != active) dump = f.dump(it)
                if (dump != null && dump!!.sessions.isNotEmpty()) return dump
            }
            return null
        }
        val sessions = dumpSessions()
        val log = if (sessions is ISessionPolicyInfoDump) sessions else try {
            f.dump(Method.AudioPolicyService) as? ISessionPolicyInfoDump
        } catch (ex: Exception) { null }
        return sessions to log
    }

    private fun run(active: Method, allowFallback: Boolean, wantPolicy: Boolean, f: Fake) =
        SessionDumpSelector.select(order, active, allowFallback, wantPolicy) { f.dump(it) }

    @Test
    fun sameResultAsBeforeForEveryCombination() {
        var cases = 0
        for (active in Method.values()) for (allow in listOf(true, false))
            for (p in Out.values()) for (s in Out.values()) {
                val old = Fake(p, s, this)
                val new = Fake(p, s, this)
                val expected = runCatching { legacy(active, allow, old) }
                val actual = runCatching { run(active, allow, true, new) }
                val label = "active=$active allow=$allow policy=$p service=$s"
                assertEquals(label, expected.isSuccess, actual.isSuccess)
                if (expected.isSuccess) {
                    assertEquals(label, expected.getOrThrow().first, actual.getOrThrow().sessions)
                    assertEquals(label, expected.getOrThrow().second, actual.getOrThrow().policy)
                    assertTrue("$label: policy read ${new.policyCalls}x vs ${old.policyCalls}x before",
                        new.policyCalls <= old.policyCalls)
                    assertTrue(label, new.serviceCalls <= old.serviceCalls)
                }
                cases++
            }
        assertEquals(3 * 2 * 4 * 4, cases)
    }

    @Test
    fun sessionsAreTheSameWhenThePolicyIsNotWanted() {
        for (active in Method.values()) for (p in Out.values()) for (s in Out.values()) {
            val a = Fake(p, s, this)
            val b = Fake(p, s, this)
            val expected = runCatching { legacy(active, true, a).first }
            val actual = runCatching { run(active, true, false, b).sessions }
            assertEquals(expected.isSuccess, actual.isSuccess)
            if (expected.isSuccess) assertEquals(expected.getOrThrow(), actual.getOrThrow())
            assertNull(runCatching { run(active, true, false, Fake(p, s, this)).policy }.getOrNull())
        }
    }

    @Test
    fun idlePollWithAudioServiceReadsThePolicyOnce() {
        // The usual state while nothing plays: the audio service has no sessions, so the policy
        // service is tried as a fallback. Before, it was read a second time for the allowlist.
        val old = Fake(Out.EMPTY, Out.EMPTY, this)
        val new = Fake(Out.EMPTY, Out.EMPTY, this)
        legacy(Method.AudioService, true, old)
        val r = run(Method.AudioService, true, true, new)
        assertEquals(2, old.policyCalls)
        assertEquals(1, new.policyCalls)
        assertEquals(1, new.serviceCalls)
        assertNull(r.sessions)
        assertEquals(mapOf("com.example.player" to true), r.policy!!.capturePermissionLog)
    }

    @Test
    fun policyIsReadOnceWhenItIsThePreferredMethod() {
        val f = Fake(Out.FILLED, Out.FILLED, this)
        val r = run(Method.AudioPolicyService, true, true, f)
        assertEquals(1, f.policyCalls)
        assertEquals(0, f.serviceCalls)
        assertSame(r.sessions, r.policy)
    }

    @Test
    fun audioServiceWithSessionsStillGetsItsAllowlistLog() {
        // The audio service answers, so the policy service was not read on the way: one read for the log.
        val f = Fake(Out.FILLED, Out.FILLED, this)
        val r = run(Method.AudioService, true, true, f)
        assertEquals(1, f.serviceCalls)
        assertEquals(1, f.policyCalls)
        assertEquals(setOf(7), r.sessions!!.sessions.keys)
        assertEquals(mapOf("com.example.player" to false), r.policy!!.capturePermissionLog)
    }

    @Test
    fun sessionlessPlayersAreMatchedWithThePolicyDump() {
        val chrome = AudioSessionDumpEntry(10228, "pkg.chrome", "USAGE_MEDIA", "CONTENT_TYPE_UNKNOWN")
        val track = AudioSessionDumpEntry(10228, "pkg.chrome", "AUDIO_USAGE_MEDIA", "AUDIO_CONTENT_TYPE_UNKNOWN")
        val policyDump = AudioPolicyServiceDump(hashMapOf(4321 to track), hashMapOf("pkg.chrome" to true))
        var policyCalls = 0
        val dump = { m: Method ->
            when (m) {
                Method.AudioPolicyService -> { policyCalls++; policyDump }
                Method.AudioService -> AudioServiceDump(hashMapOf(7 to entry), listOf(chrome))
                Method.AudioFlingerService -> null
            }
        }

        val r = SessionDumpSelector.select(order, Method.AudioService, true, true, dump)
        assertEquals(setOf(7, 4321), r.sessions!!.sessions.keys)
        assertSame(policyDump, r.policy)
        assertEquals(1, policyCalls)

        // Without the policy wanted (the root manager) nothing is added.
        policyCalls = 0
        val root = SessionDumpSelector.select(order, Method.AudioService, true, false, dump)
        assertEquals(setOf(7), root.sessions!!.sessions.keys)
        assertEquals(0, policyCalls)
    }

    @Test
    fun aDumpWithOnlySessionlessPlayers() {
        val chrome = AudioSessionDumpEntry(10228, "pkg.chrome", "USAGE_MEDIA", "CONTENT_TYPE_UNKNOWN")
        var policyCalls = 0
        fun dump(policyDump: AudioPolicyServiceDump) = { m: Method ->
            when (m) {
                Method.AudioPolicyService -> { policyCalls++; policyDump }
                Method.AudioService -> AudioServiceDump(hashMapOf(), listOf(chrome))
                Method.AudioFlingerService -> null
            }
        }
        val empty = AudioPolicyServiceDump(hashMapOf(), hashMapOf())

        // The policy lists nothing for it: a placeholder keeps it in the list, from one policy read.
        val r = SessionDumpSelector.select(order, Method.AudioService, true, true, dump(empty))
        assertEquals(setOf(SessionlessPlayers.keyFor(10228)), r.sessions!!.sessions.keys)
        assertEquals(1, policyCalls)

        // The root manager falls back to the policy method, as it did for an empty dump.
        val withTrack = AudioPolicyServiceDump(hashMapOf(4321 to chrome), hashMapOf())
        val root = SessionDumpSelector.select(order, Method.AudioService, true, false, dump(withTrack))
        assertSame(withTrack, root.sessions)
    }

    private val soundPool = AudioSessionDumpEntry(10050, "pkg.sounds", "USAGE_ASSISTANCE_SONIFICATION", "CONTENT_TYPE_SONIFICATION")

    @Test
    fun anIdleSoundPoolPlayerDoesNotCauseAFallback() {
        // Nothing plays, but a SoundPool player on session 0 is listed, as it usually is. That
        // used to be a session entry, so no other method was tried, and it still is not.
        val policyDump = AudioPolicyServiceDump(hashMapOf(9 to entry), hashMapOf("com.example.player" to true))
        var policyCalls = 0
        val service = AudioServiceDump(hashMapOf(), listOf(soundPool), listsSessionZero = true)
        val dump = { m: Method ->
            when (m) {
                Method.AudioPolicyService -> { policyCalls++; policyDump }
                Method.AudioService -> service
                Method.AudioFlingerService -> null
            }
        }

        val r = SessionDumpSelector.select(order, Method.AudioService, true, true, dump)
        assertEquals(1, policyCalls)
        assertTrue(r.sessions is AudioServiceDump)
        assertTrue(r.sessions!!.sessions.isEmpty())
        assertSame(policyDump, r.policy)

        // The root manager neither reads the policy nor falls back to it.
        policyCalls = 0
        val root = SessionDumpSelector.select(order, Method.AudioService, true, false, dump)
        assertEquals(0, policyCalls)
        assertSame(service, root.sessions)
    }

    @Test
    fun thePolicyIsReadOnceWhenTheLookupLeavesNothing() {
        // A player without a session that is not captured (no session 0 here): the lookup reads
        // the policy, finds nothing to add, and the fallback reuses that read.
        val ringtone = AudioSessionDumpEntry(10051, "pkg.ring", "USAGE_NOTIFICATION_RINGTONE", "CONTENT_TYPE_SONIFICATION")
        val policyDump = AudioPolicyServiceDump(hashMapOf(9 to entry), hashMapOf())
        var policyCalls = 0
        val dump = { m: Method ->
            when (m) {
                Method.AudioPolicyService -> { policyCalls++; policyDump }
                Method.AudioService -> AudioServiceDump(hashMapOf(), listOf(ringtone))
                Method.AudioFlingerService -> null
            }
        }

        val r = SessionDumpSelector.select(order, Method.AudioService, true, true, dump)
        assertEquals(1, policyCalls)
        assertSame(policyDump, r.sessions)
        assertSame(policyDump, r.policy)
    }

    @Test
    fun aFailedLookupReadIsNotRepeatedByTheFallback() {
        val ringtone = AudioSessionDumpEntry(10051, "pkg.ring", "USAGE_NOTIFICATION_RINGTONE", "CONTENT_TYPE_SONIFICATION")
        var policyCalls = 0
        val dump = { m: Method ->
            when (m) {
                Method.AudioPolicyService -> { policyCalls++; throw IllegalStateException("policy") }
                Method.AudioService -> AudioServiceDump(hashMapOf(), listOf(ringtone))
                Method.AudioFlingerService -> null
            }
        }
        val r = SessionDumpSelector.select(order, Method.AudioService, true, true, dump)
        assertEquals(1, policyCalls)
        assertNull(r.sessions)
        assertNull(r.policy)
    }

    @Test
    fun otherManagersDoNotReadThePolicyForTheLog() {
        val f = Fake(Out.FILLED, Out.FILLED, this)
        val r = run(Method.AudioService, true, false, f)
        assertEquals(0, f.policyCalls)
        assertNull(r.policy)
    }
}
