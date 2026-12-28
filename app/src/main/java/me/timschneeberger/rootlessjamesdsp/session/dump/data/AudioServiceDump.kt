package me.timschneeberger.rootlessjamesdsp.session.dump.data

import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry

/**
 * [sessions] holds the players that report an audio session id of 0 or more. Session 0 (the
 * output mix, as SoundPool players report) is kept as a key, as it always was: such a dump counts
 * as an answer, so an idle device does not fall back to another method, and a session 0 effect
 * opened through a broadcast is not dropped by the next poll. No dump session is ever added for
 * it.
 *
 * [sessionlessPlayers] holds the players that report -1, such as AAudio streams: the stream is
 * registered without a session, while the AudioTrack behind it has one. [flingerSessions] maps
 * the uid of such a player to the sessions the audio flinger lists for the player's pid.
 *
 * [resolvedSessions] are the keys of [sessions] that were found for a sessionless player rather
 * than listed by the audio service itself.
 *
 * [quietSessions] are the keys of [sessions] whose players are all idle, paused or stopped: an
 * app keeps its player around for a while after playback ends. A key of a uid whose started
 * sessionless player found no session of its own is not quiet (see SessionlessPlayers). [quietSessionlessUids] are the
 * uids whose sessionless players are all in that state.
 */
data class AudioServiceDump(
    override val sessions: HashMap<Int /* sid */, AudioSessionDumpEntry>,
    val sessionlessPlayers: List<AudioSessionDumpEntry> = emptyList(),
    val flingerSessions: Map<Int /* uid */, Set<Int> /* sid */> = emptyMap(),
    val resolvedSessions: Set<Int> = emptySet(),
    val quietSessions: Set<Int> = emptySet(),
    val quietSessionlessUids: Set<Int> = emptySet()
) : ISessionInfoDump
{
    override fun isPlaying(sid: Int): Boolean = sid !in quietSessions

    override fun toString(): String {
        val sb = StringBuilder("\n--> Session stack\n")
        sessions.forEach { (key, value) ->
            sb.append("sid=$key\t-> $value")
            if (resolvedSessions.contains(key))
                sb.append(" (found for a player without a session id)")
            if (quietSessions.contains(key))
                sb.append(" (not playing)")
            sb.append("\n")
        }
        if (sessionlessPlayers.isNotEmpty()) {
            sb.append("\n--> Players without a session id\n")
            sessionlessPlayers.forEach { sb.append("$it\n") }
        }
        return sb.toString()
    }
}
