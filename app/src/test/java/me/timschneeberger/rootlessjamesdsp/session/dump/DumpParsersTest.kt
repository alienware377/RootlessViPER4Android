package me.timschneeberger.rootlessjamesdsp.session.dump

import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioPolicyServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.provider.AudioPolicyServiceDumpProvider
import me.timschneeberger.rootlessjamesdsp.session.dump.provider.AudioServiceDumpProvider
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.AudioFlingerServiceDumpUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * The parsers read through a large dump once per pattern and keep their patterns. The dumps
 * below are made up in the shape each Android version prints; the tests compare the result with
 * a copy of the code as it was before, line for line.
 */
class DumpParsersTest {

    private val packageOf: (Int) -> String? = { uid -> if (uid % 7 == 0) null else "pkg.u$uid" }

    // ---- fixtures ----

    private fun filler(lines: Int) = buildString {
        for (i in 0 until lines) append("  stream volume table entry $i: index=${i % 15} muted=false min=0 max=15\n")
    }

    private val policy29 = filler(300) + """
        Audio sessions:
          Session Id: 321 UID: 10123 PID: 4411 Attributes:
            { Content type: MUSIC Usage: MEDIA Source: DEFAULT }
          Session Id: 322 UID: 10124 PID: 4412 Attributes:
            { Content type: SONIFICATION Usage: NOTIFICATION Source: DEFAULT }
          Session Id: 0 UID: 1000 PID: 99 Attributes:
            { Content type: SPEECH Usage: GAME Source: DEFAULT }
        Mixes:
          allowPlaybackCapture=true, flags=0x1 packageName=com.spotify.music
          allowPlaybackCapture=false, flags=0x0 packageName=shared:com.example.protected
          allowPlaybackCapture=TRUE , x=1 packageName=com.other
    """.trimIndent() + "\n" + filler(300)

    private val policy33 = filler(200) + """
        Playback sessions:
          Session ID: 55; uid 10199; pid 77;
            Attributes: { Content type: MUSIC Usage: GAME }
          Session ID: 56; uid 14; pid 78;
            Attributes: { Content type: MOVIE Usage: MEDIA }
        allowPlaybackCapture=false, a=b packageName=com.restricted
    """.trimIndent() + "\n"

    private val policyNone = filler(100) + "allowPlaybackCapture=true, a=b packageName=com.idle\n"

    private val audio31 = filler(400) + """
        AudioPlaybackConfiguration piid:12 deviceId:2 type:android.media.AudioTrack u/pid:10234/4321 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x0 tags= bundle=null sessionId:123 mutedState:0
        AudioPlaybackConfiguration piid:13 deviceId:2 type:android.media.AudioTrack u/pid:10235/4322 state:started attr:AudioAttributes: usage=USAGE_GAME content=CONTENT_TYPE_SONIFICATION flags=0x0 tags= bundle=null sessionId:124 mutedState:0
        AudioPlaybackConfiguration piid:14 deviceId:2 type:android.media.AudioTrack u/pid:14/4323 state:idle attr:AudioAttributes: usage=USAGE_NOTIFICATION content=CONTENT_TYPE_SPEECH flags=0x0 tags= bundle=null sessionId:125 mutedState:0
    """.trimIndent() + "\n" + filler(400)

    private val audio30 = filler(200) + """
        AudioPlaybackConfiguration piid:12 deviceId:2 type:android.media.AudioTrack u/pid:10234/4321 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x0
        AudioPlaybackConfiguration piid:13 deviceId:2 type:android.media.AudioTrack u/pid:10235/4999 state:started attr:AudioAttributes: usage=USAGE_GAME content=CONTENT_TYPE_MUSIC flags=0x0
    """.trimIndent() + "\n"

    private val audio29 = filler(200) + """
        ID:12 u/pid:10234/4321 type:android.media.AudioTrack state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x0
        ID:13 u/pid:10235/4322 type:android.media.AudioTrack state:started attr:AudioAttributes: usage=USAGE_UNKNOWN content=CONTENT_TYPE_UNKNOWN flags=0x0
    """.trimIndent() + "\n"

    private val audioNone = filler(100)

    // An AAudio stream as Chrome registers it on Android 14: no session id of its own.
    private val aaudioLine = "AudioPlaybackConfiguration piid:3711 deviceId:2 type:AAudio u/pid:10228/10125 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_UNKNOWN source=DEFAULT flags=0x0 tags= bundle=null sessionId:-1 mutedState:none"
    private val soundPoolLine = "AudioPlaybackConfiguration piid:15 deviceId:0 type:android.media.SoundPool u/pid:10050/2001 state:idle attr:AudioAttributes: usage=USAGE_ASSISTANCE_SONIFICATION content=CONTENT_TYPE_SONIFICATION source=DEFAULT flags=0x0 tags= bundle=null sessionId:0 mutedState:none"
    private val audio31Aaudio = filler(100) + aaudioLine + "\n" + filler(10)
    private val audio31AaudioMixed = audio31 + aaudioLine + "\n" + filler(10)

    private val flinger30 = filler(50) + """
        Global session refs:
          session   cnt     pid    uid  name
             1234     1    4321  10234  com.a
             1235     2    4322  10235  com.b
        Something after:
    """.trimIndent() + "\n" + filler(20)

    private val flinger29 = """
        Global session refs:
          session  pid count
             1234 4321     1
             1235 4999     2
        end
    """.trimIndent() + "\n"

    private val flingerBadHead = "Global session refs:\n  something else entirely\n 1 2 3\n"
    private val flingerNone = filler(30)

    private val policyDumps = listOf(policy29, policy33, policyNone, "", policy29 + policy33)
    private val audioDumps = listOf(audio31, audio30, audio29, audioNone, "", audio31 + audio30)
    private val flingerDumps = listOf(flinger30, flinger29, flingerBadHead, flingerNone, "", flinger30 + flinger29)

    // ---- the code as it was ----

    private fun legacyPolicy(dump: String): AudioPolicyServiceDump {
        val sessionRegex = """Session Id:\s*(\d+)\s+UID:\s*(\d+)[\S\s]*?Attributes:[\S\s]*?Content type:\s*(\w+)\s*Usage:\s*(\w+)""".toRegex()
        val sessionRegex33 = """Session ID:\s*(\d+);\s*uid \s*(\d+);[\S\s]*?Attributes:[\S\s]*?Content type:\s*(\w+)\s*Usage:\s*(\w+)""".toRegex()
        val captureAllowedRegex = """allowPlaybackCapture=(\S+)(?:\s*,).+packageName=(\S+)""".toRegex()
        val sessions = hashMapOf<Int, AudioSessionDumpEntry>()
        var matches = sessionRegex.findAll(dump)
        if (matches.count() <= 0) matches = sessionRegex33.findAll(dump)
        matches.forEach next@{
            val sid = it.groups[1]?.value?.toInt()
            val uid = it.groups[2]?.value?.toInt()
            val content = it.groups[3]?.value ?: "CONTENT_TYPE_UNKNOWN"
            val usage = it.groups[4]?.value
            if (sid == null || uid == null || usage == null) return@next
            val pkg = packageOf(uid) ?: uid.toString()
            sessions[sid] = AudioSessionDumpEntry(uid, pkg, usage, content)
        }
        val captureAllowLog = hashMapOf<String, Boolean>()
        captureAllowedRegex.findAll(dump).forEach regexLoop@{ it2 ->
            val pkgName = it2.groups[2]?.value?.replace("shared:", "") ?: return@regexLoop
            val allowed = it2.groups[1]?.value?.trim()?.lowercase(Locale.ROOT) == "true"
            captureAllowLog[pkgName] = allowed
        }
        return AudioPolicyServiceDump(sessions, captureAllowLog)
    }

    private fun legacyAudio(dump: String, flinger: List<AudioFlingerServiceDumpUtils.Dataset>?): AudioServiceDump {
        val regex29 = """ID:\d+.*u\/pid:(\d+)\/(\d+).*usage=(\w+).*content=(\w+)""".toRegex()
        val regex30 = """AudioPlaybackConfiguration.*u\/pid:(\d+)\/(\d+).*usage=(\w+).*content=(\w+)""".toRegex()
        val regex31 = """AudioPlaybackConfiguration.*u\/pid:(\d+)\/(\d+).*usage=(\w+).*content=(\w+).*sessionId:(\d+)""".toRegex()
        val lookup = mutableMapOf<Int, Int>()
        flinger?.forEach { lookup[it.pid] = it.sid }
        val sessions = hashMapOf<Int, AudioSessionDumpEntry>()
        var matches = regex31.findAll(dump)
        if (matches.count() <= 0) matches = regex30.findAll(dump)
        if (matches.count() <= 0) matches = regex29.findAll(dump)
        matches.forEach next@{
            val uid = it.groups[1]?.value?.toInt()
            val pid = it.groups[2]?.value?.toInt()
            val usage = it.groups[3]?.value
            val content = it.groups[4]?.value ?: "CONTENT_TYPE_UNKNOWN"
            if (pid == null || uid == null || usage == null) return@next
            var sid = try { it.groups[5]?.value?.toInt() } catch (ex: Exception) { null }
            if (sid == null && lookup.contains(pid)) sid = lookup[pid]
            if (sid == null) return@next
            val pkg = packageOf(uid) ?: uid.toString()
            sessions[sid] = AudioSessionDumpEntry(uid, pkg, usage, content)
        }
        return AudioServiceDump(sessions)
    }

    private fun legacyFlinger(dump: String): List<String>? {
        val tableHeadRegex = """session\s+pid\s+count""".toRegex()
        val tableBodyRegex = """(\d+)\s+(\d+)\s+(\d+)""".toRegex()
        val tableHeadRegex30 = """session\s+cnt\s+pid\s+uid\s+name""".toRegex()
        val tableBodyRegex30 = """(\d+)\s+(\d+)\s+(\d+)\s+(\d+)""".toRegex()
        val out = mutableListOf<String>()
        var version = 29
        var headerLine = Int.MIN_VALUE
        var lastLineIsTable = false
        dump.lines().forEachIndexed { index, s ->
            if (s.contains("Global session refs")) headerLine = index
            if (headerLine + 1 == index) {
                version = when {
                    tableHeadRegex30.containsMatchIn(s) -> 30
                    tableHeadRegex.containsMatchIn(s) -> 29
                    else -> return null
                }
                lastLineIsTable = true
            } else if (lastLineIsTable) {
                when (version) {
                    29 -> {
                        val m = tableBodyRegex.find(s)
                        if (m != null) out += "sid=${m.groups[1]!!.value.toInt()}; pid=${m.groups[2]!!.value.toInt()}; uid=null"
                        else lastLineIsTable = false
                    }
                    30 -> {
                        val m = tableBodyRegex30.find(s)
                        if (m != null) out += "sid=${m.groups[1]!!.value.toInt()}; pid=${m.groups[3]!!.value.toInt()}; uid=${m.groups[4]!!.value.toInt()}"
                        else lastLineIsTable = false
                    }
                }
            }
        }
        return out
    }

    // ---- tests ----

    @Test
    fun policyParserMatchesTheOldOne() {
        val provider = AudioPolicyServiceDumpProvider()
        for ((i, d) in policyDumps.withIndex()) {
            val expected = legacyPolicy(d)
            val actual = provider.parse(d, packageOf)
            assertEquals("fixture $i sessions", expected.sessions, actual.sessions)
            assertEquals("fixture $i capture log", expected.capturePermissionLog, actual.capturePermissionLog)
        }
        // And the fixtures do contain something to find.
        assertEquals(3, provider.parse(policy29, packageOf).sessions.size)
        assertEquals(setOf(55, 56), provider.parse(policy33, packageOf).sessions.keys)
        assertEquals(false, provider.parse(policy29, packageOf).capturePermissionLog["com.example.protected"])
    }

    @Test
    fun audioServiceParserMatchesTheOldOne() {
        val provider = AudioServiceDumpProvider()
        for ((i, d) in audioDumps.withIndex()) for ((j, f) in flingerDumps.withIndex()) {
            val refs = AudioFlingerServiceDumpUtils.process(f)
            val expected = legacyAudio(d, refs)
            val actual = provider.parse(d, packageOf) { refs }
            assertEquals("audio $i flinger $j", expected.sessions, actual.sessions)
        }
        assertEquals(setOf(123, 124, 125), provider.parse(audio31, packageOf) { null }.sessions.keys)
        // API 30 has no session id; the flinger table supplies it by pid.
        val refs = AudioFlingerServiceDumpUtils.process(flinger29)
        assertEquals(setOf(1234, 1235), provider.parse(audio30, packageOf) { refs }.sessions.keys)
    }

    @Test
    fun aPlayerWithoutASessionIdIsKeptApart() {
        val provider = AudioServiceDumpProvider()
        val chrome = AudioSessionDumpEntry(10228, "pkg.u10228", "USAGE_MEDIA", "CONTENT_TYPE_UNKNOWN")

        val alone = provider.parse(audio31Aaudio, packageOf) { null }
        assertTrue(alone.sessions.isEmpty())
        assertEquals(listOf(chrome), alone.sessionlessPlayers)

        // Next to players with real ids, those come out exactly as before, and the stream is no
        // longer skipped.
        for ((j, f) in flingerDumps.withIndex()) {
            val refs = AudioFlingerServiceDumpUtils.process(f)
            val mixed = provider.parse(audio31AaudioMixed, packageOf) { refs }
            assertEquals("flinger $j", legacyAudio(audio31AaudioMixed, refs).sessions, mixed.sessions)
            assertEquals(setOf(123, 124, 125), mixed.sessions.keys)
            assertEquals(listOf(chrome), mixed.sessionlessPlayers)
        }

        // Session 0 stays a key as before, and is not a player without a session id.
        val pool = provider.parse(audio31 + soundPoolLine + "\n", packageOf) { null }
        assertEquals(setOf(0, 123, 124, 125), pool.sessions.keys)
        assertTrue(pool.sessionlessPlayers.isEmpty())

        // Players with real ids leave the list empty.
        assertTrue(provider.parse(audio31, packageOf) { null }.sessionlessPlayers.isEmpty())
    }

    // Android 14 style clients: two players, a recording client of the same uid, a call that
    // records and plays on one session, and a stream that opted out of capture.
    private val policy34 = filler(50) + """
        Outputs dump:
          Port ID: 75; Session ID: 4321; uid 10228; State: Active
            - Attributes: { Content type: AUDIO_CONTENT_TYPE_UNKNOWN Usage: AUDIO_USAGE_MEDIA Source: AUDIO_SOURCE_DEFAULT Flags: 0x0 Tags:  }
          Port ID: 76; Session ID: 4500; uid 10300; State: Active
            - Attributes: { Content type: AUDIO_CONTENT_TYPE_SPEECH Usage: AUDIO_USAGE_VOICE_COMMUNICATION Source: AUDIO_SOURCE_DEFAULT Flags: 0x0 Tags:  }
          Port ID: 77; Session ID: 4600; uid 10400; State: Active
            - Attributes: { Content type: AUDIO_CONTENT_TYPE_MUSIC Usage: AUDIO_USAGE_GAME Source:  Flags: 0x1400 Tags:  }
        Inputs dump:
          Port ID: 80; Session ID: 4400; uid 10228; State: Active
            - Attributes: { Content type: AUDIO_CONTENT_TYPE_UNKNOWN Usage: AUDIO_USAGE_UNKNOWN Source: AUDIO_SOURCE_MIC Flags: 0x0 Tags:  }
          Port ID: 81; Session ID: 4500; uid 10300; State: Active
            - Attributes: { Content type: AUDIO_CONTENT_TYPE_UNKNOWN Usage: AUDIO_USAGE_UNKNOWN Source: AUDIO_SOURCE_VOICE_COMMUNICATION Flags: 0x0 Tags:  }
    """.trimIndent() + "\n"

    @Test
    fun recordingClientsAreNotSessions() {
        val parsed = AudioPolicyServiceDumpProvider().parse(policy34, packageOf)
        assertEquals(setOf(4321, 4500, 4600), parsed.sessions.keys)
        // The call keeps its playback entry; the recording client on the same id does not replace it.
        assertEquals("AUDIO_USAGE_VOICE_COMMUNICATION", parsed.sessions[4500]!!.usage)
        assertEquals(0, parsed.sessions[4321]!!.flags)
        assertEquals(0x1400, parsed.sessions[4600]!!.flags)
        assertTrue(parsed.sessions[4600]!!.isProjectionCaptureBlocked())
        assertFalse(parsed.sessions[4321]!!.isProjectionCaptureBlocked())

        assertTrue(AudioPolicyServiceDumpProvider.isCaptureSource("AUDIO_SOURCE_MIC"))
        assertTrue(AudioPolicyServiceDumpProvider.isCaptureSource("CAMCORDER"))
        assertFalse(AudioPolicyServiceDumpProvider.isCaptureSource("AUDIO_SOURCE_DEFAULT"))
        assertFalse(AudioPolicyServiceDumpProvider.isCaptureSource("AUDIO_SOURCE_INVALID"))
        assertFalse(AudioPolicyServiceDumpProvider.isCaptureSource(""))
        assertFalse(AudioPolicyServiceDumpProvider.isCaptureSource(null))
    }

    // A SoundPool on session 0 with the default attributes (media), as most apps create it.
    private val mediaSoundPoolLine = soundPoolLine
        .replace("USAGE_ASSISTANCE_SONIFICATION", "USAGE_MEDIA")
        .replace("CONTENT_TYPE_SONIFICATION", "CONTENT_TYPE_UNKNOWN")

    @Test
    fun aSessionZeroPlayerIsAKeyAsBefore() {
        val provider = AudioServiceDumpProvider()
        for (line in listOf(soundPoolLine, mediaSoundPoolLine)) {
            val d = filler(10) + line + "\n"
            val parsed = provider.parse(d, packageOf) { null }
            assertEquals(legacyAudio(d, null).sessions, parsed.sessions)
            assertEquals(setOf(0), parsed.sessions.keys)
            assertTrue(parsed.sessionlessPlayers.isEmpty())
        }
        assertFalse(provider.parse(audio31Aaudio, packageOf) { null }.sessions.containsKey(0))
    }

    // The flinger table of Android 11 and later, with the AudioTrack behind the AAudio stream.
    private val flingerAaudio = filler(10) + """
        Global session refs:
          session   cnt     pid    uid  name
             1234     1    4321  10234  com.a
             8857     1   10125  10228  com.android.chrome
        Something after:
    """.trimIndent() + "\n"

    @Test
    fun theFlingerSuppliesTheSessionOfAStreamByPid() {
        val provider = AudioServiceDumpProvider()
        val refs = AudioFlingerServiceDumpUtils.process(flingerAaudio)

        // Only -1 players: before, this dump fell back to the API 30 pattern and the flinger
        // table, and found the session by pid. It is found the same way again.
        val alone = provider.parse(audio31Aaudio, packageOf) { refs }
        assertTrue(alone.sessions.isEmpty())
        assertEquals(mapOf(10228 to setOf(8857)), alone.flingerSessions)
        val resolved = SessionlessPlayers.resolve(alone, null)
        assertEquals(legacyAudio(audio31Aaudio, refs).sessions, resolved.sessions)
        assertEquals(setOf(8857), resolved.resolvedSessions)

        // Next to players with real ids the stream used to be dropped; now it is found as well.
        val mixed = provider.parse(audio31AaudioMixed, packageOf) { refs }
        assertEquals(setOf(123, 124, 125), mixed.sessions.keys)
        assertEquals(setOf(123, 124, 125, 8857), SessionlessPlayers.resolve(mixed, null).sessions.keys)

        // A pid the flinger does not list, or a table that cannot be read, leaves nothing.
        val other = AudioFlingerServiceDumpUtils.process(flinger30)
        assertTrue(provider.parse(audio31Aaudio, packageOf) { other }.flingerSessions.isEmpty())
        assertTrue(provider.parse(audio31Aaudio, packageOf) { null }.flingerSessions.isEmpty())
    }

    @Test
    fun flingerIsOnlyReadWhenALineHasNoSessionId() {
        val provider = AudioServiceDumpProvider()
        val refs = AudioFlingerServiceDumpUtils.process(flinger29)
        var reads = 0
        val read = { reads++; refs }

        provider.parse(audio31, packageOf, read)       // Android 12 and later: ids are in the dump
        provider.parse(audio31 + soundPoolLine + "\n", packageOf, read) // session 0 is an id too
        provider.parse(audioNone, packageOf, read)     // nothing playing
        provider.parse("", packageOf, read)
        assertEquals(0, reads)

        provider.parse(audio30, packageOf, read)       // Android 11: ids come from the flinger
        assertEquals(1, reads)
        provider.parse(audio29, packageOf, read)
        assertEquals(2, reads)

        // A mixed dump asks once, however many lines need it.
        provider.parse(audio30 + audio30, packageOf, read)
        assertEquals(3, reads)

        // A stream that reports -1 may have its session listed by pid, so it asks as well.
        provider.parse(audio31AaudioMixed + aaudioLine + "\n", packageOf, read)
        assertEquals(4, reads)
    }

    @Test
    fun flingerTableParserMatchesTheOldOne() {
        for ((i, d) in flingerDumps.withIndex()) {
            val expected = legacyFlinger(d)
            val actual = AudioFlingerServiceDumpUtils.process(d)?.map { it.toString() }
            assertEquals("flinger $i", expected, actual)
        }
        assertEquals(2, AudioFlingerServiceDumpUtils.process(flinger30)!!.size)
        assertEquals(2, AudioFlingerServiceDumpUtils.process(flinger29)!!.size)
        assertEquals(null, AudioFlingerServiceDumpUtils.process(flingerBadHead))
    }

    @Test
    fun parsingALargeDumpIsNotSlowerThanBefore() {
        // Not an assertion on speed (timing varies); the numbers print for the record.
        val big = (0 until 40).joinToString("") { audio31 }
        val provider = AudioServiceDumpProvider()
        repeat(5) { provider.parse(big, packageOf) { null }; legacyAudio(big, null) }
        val t0 = System.nanoTime()
        repeat(20) { legacyAudio(big, null) }
        val t1 = System.nanoTime()
        repeat(20) { provider.parse(big, packageOf) { null } }
        val t2 = System.nanoTime()
        println("audio dump ${big.length / 1024} KB: before ${(t1 - t0) / 20_000} us, after ${(t2 - t1) / 20_000} us per parse")
        assertTrue(provider.parse(big, packageOf) { null }.sessions.isNotEmpty())
    }

    @Test
    fun playersThatAreNotPlayingAreMarked() {
        val provider = AudioServiceDumpProvider()
        // 125 is idle, the others have started
        val parsed = provider.parse(audio31, packageOf) { null }
        assertEquals(setOf(125), parsed.quietSessions)
        assertTrue(parsed.isPlaying(123))
        assertFalse(parsed.isPlaying(125))

        // A session counts as playing while any of its players plays
        val paused = "AudioPlaybackConfiguration piid:20 deviceId:2 type:android.media.MediaPlayer u/pid:10234/4321 state:paused attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x0 tags= bundle=null sessionId:123 mutedState:0\n"
        assertTrue(provider.parse(audio31 + paused, packageOf) { null }.isPlaying(123))
        val alone = provider.parse(paused, packageOf) { null }
        assertEquals(setOf(123), alone.quietSessions)

        // The muted state is not the player state
        val started = paused.replace("state:paused", "state:started").replace("mutedState:0", "mutedState:paused")
        assertTrue(provider.parse(started, packageOf) { null }.quietSessions.isEmpty())

        // Older layouts carry the state as well
        val idle29 = audio29.replace("u/pid:10235/4322 type:android.media.AudioTrack state:started", "u/pid:10235/4322 type:android.media.AudioTrack state:idle")
        assertEquals(setOf(1001), provider.parse(idle29, packageOf) { refsFor(4321, 4322) }.quietSessions)

        // A sessionless player that is not playing marks its uid
        val stoppedStream = aaudioLine.replace("state:started", "state:stopped")
        assertEquals(setOf(10228), provider.parse(stoppedStream + "\n", packageOf) { null }.quietSessionlessUids)
        assertTrue(provider.parse(audio31Aaudio, packageOf) { null }.quietSessionlessUids.isEmpty())
    }

    private fun refsFor(vararg pids: Int) =
        pids.mapIndexed { i, pid -> AudioFlingerServiceDumpUtils.Dataset(1000 + i, pid, null) }
}
