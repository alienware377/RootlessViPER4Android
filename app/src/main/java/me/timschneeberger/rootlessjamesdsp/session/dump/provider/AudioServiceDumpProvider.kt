package me.timschneeberger.rootlessjamesdsp.session.dump.provider

import android.content.Context
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.AudioFlingerServiceDumpUtils
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.DumpUtils
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getPackageNameFromUid
import timber.log.Timber

class AudioServiceDumpProvider : ISessionDumpProvider {

    override fun dump(context: Context): ISessionInfoDump? {
        val dump = DumpUtils.dumpAll(context, TARGET_SERVICE)
        dump ?: return null

        return process(context, dump)
    }

    private fun process(context: Context, dump: String): ISessionInfoDump =
        parse(dump, { context.getPackageNameFromUid(it) }, { AudioFlingerServiceDumpUtils.dump(context) })

    /**
     * [packageOf] maps a uid to its package name, null when it has none. [flingerRefs] reads the
     * session and pid table of the audio flinger.
     */
    internal fun parse(
        dump: String,
        packageOf: (Int) -> String?,
        flingerRefs: () -> List<AudioFlingerServiceDumpUtils.Dataset>?
    ): AudioServiceDump {
        // Only the older Android versions leave the session id out of this dump, and AAudio
        // streams report -1. The flinger dump that fills the gap by pid is a second system call,
        // so it is read when a line needs it.
        val sidPidLookupMap by lazy {
            val map = mutableMapOf<Int /* pid */, Int /* sid */>()
            flingerRefs()?.forEach {
                if(map.contains(it.pid))
                {
                    Timber.w("SID/PID map: Duplicated PID (pid=${it.pid}; sid=${it.sid})")
                }
                else
                {
                    Timber.d("SID/PID map: AudioFlinger: pid=${it.pid}; sid=${it.sid}")
                }

                map[it.pid] = it.sid
            }
            map
        }

        val sessions = hashMapOf<Int, AudioSessionDumpEntry>()
        val sessionless = mutableListOf<AudioSessionDumpEntry>()
        val flingerSessions = mutableMapOf<Int /* uid */, MutableSet<Int> /* sid */>()
        // A session or sessionless uid is quiet when none of its players has started
        val seenSessions = mutableSetOf<Int>()
        val startedSessions = mutableSetOf<Int>()
        val seenSessionlessUids = mutableSetOf<Int>()
        val startedSessionlessUids = mutableSetOf<Int>()

        // Each pattern is read through once; the older ones only when the newer finds nothing.
        var matches = PLAYBACK_CONF_REGEX_31.findAll(dump).toList()
        // Fallbacks
        if (matches.isEmpty())
            matches = PLAYBACK_CONF_REGEX_30.findAll(dump).toList()
        if (matches.isEmpty())
            matches = PLAYBACK_CONF_REGEX_29.findAll(dump).toList()

        // Note: API 29 & 30 lack a session id
        matches.forEach next@ {
            try {
                var uid: Int? = null
                var pid: Int? = null
                var usage: String? = null
                var content = "CONTENT_TYPE_UNKNOWN"
                try{
                    uid = it.groups[1]?.value?.toInt()
                    pid = it.groups[2]?.value?.toInt()
                    usage = it.groups[3]?.value
                    content = it.groups[4]?.value ?: "CONTENT_TYPE_UNKNOWN"
                }
                catch(ex: IndexOutOfBoundsException)
                {
                    Timber.e(ex)
                }

                if(pid == null || uid == null || usage == null)
                {
                    Timber.e("Failed to parse match for p/uid: $pid/$uid (usage=$usage)")
                    return@next
                }

                var sid = try {
                    it.groups[5]?.value?.toInt()
                }
                catch(ex: Exception) {
                    null
                }
                if(sid == null && sidPidLookupMap.contains(pid))
                {
                    // Fallback to SID/PID table from AudioFlinger
                    sid = sidPidLookupMap[pid]
                    Timber.d("Falling back to SID lookup via AudioFlinger (p/uid=$pid/$uid; usage=$usage; content=$content) => sid=$sid")
                }

                if(sid == null)
                {
                    Timber.e("Failed to determine session id for p/uid: $pid/$uid (usage=$usage; content=$content)")
                    return@next
                }

                val pkg = packageOf(uid) ?: uid.toString()
                val entry = AudioSessionDumpEntry(uid, pkg, usage, content)
                val started = isStarted(it.value)
                // -1: no session, as AAudio streams report. The flinger may list the session of
                // the AudioTrack behind the stream under the same pid.
                if(sid < 0)
                {
                    Timber.d("Player without a session id: p/uid=$pid/$uid; sid=$sid; usage=$usage; content=$content")
                    sessionless.add(entry)
                    seenSessionlessUids.add(uid)
                    if (started) startedSessionlessUids.add(uid)
                    sidPidLookupMap[pid]?.takeIf { it > 0 }?.let { flingerSid ->
                        Timber.d("SID lookup via AudioFlinger for p/uid=$pid/$uid => sid=$flingerSid")
                        flingerSessions.getOrPut(uid) { mutableSetOf() }.add(flingerSid)
                    }
                    return@next
                }
                sessions[sid] = entry
                seenSessions.add(sid)
                if (started) startedSessions.add(sid)
            } catch (ex: NumberFormatException) {
                Timber.e("Failed to parse match")
                Timber.e(ex)
            }
        }

        Timber.d("Dump processed")
        return AudioServiceDump(
            sessions,
            sessionless,
            flingerSessions,
            quietSessions = seenSessions - startedSessions,
            quietSessionlessUids = seenSessionlessUids - startedSessionlessUids
        )
    }

    override fun dumpString(context: Context): String {
        val dump = DumpUtils.dumpAll(context, TARGET_SERVICE)
        val sb = StringBuilder("=====> $TARGET_SERVICE raw dump\n")
        sb.append(dump)
        sb.append("\n\n")
        sb.append("=====> $TARGET_SERVICE processed dump\n")
        sb.append(process(context, dump ?: ""))
        sb.append("\n\n")
        sb.append(AudioFlingerServiceDumpUtils.dumpString(context))

        return sb.toString()
    }

    /** Whether the player on [line] is playing. A line without a state counts as playing. */
    private fun isStarted(line: String): Boolean {
        val state = PLAYER_STATE_REGEX.find(line)?.groupValues?.get(1) ?: return true
        return state.equals("started", ignoreCase = true)
    }

    companion object {
        const val TARGET_SERVICE = "audio"

        // The player state, such as started, paused, idle or stopped
        private val PLAYER_STATE_REGEX = """\bstate:(\w+)""".toRegex()

        // API 29 (No session id)
        private val PLAYBACK_CONF_REGEX_29 = """ID:\d+.*u\/pid:(\d+)\/(\d+).*usage=(\w+).*content=(\w+)""".toRegex()
        // API 30 (No session id)
        private val PLAYBACK_CONF_REGEX_30 = """AudioPlaybackConfiguration.*u\/pid:(\d+)\/(\d+).*usage=(\w+).*content=(\w+)""".toRegex()
        // API 31+
        private val PLAYBACK_CONF_REGEX_31 = """AudioPlaybackConfiguration.*u\/pid:(\d+)\/(\d+).*usage=(\w+).*content=(\w+).*sessionId:(-?\d+)""".toRegex()
    }
}
