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
 */
data class AudioServiceDump(
    override val sessions: HashMap<Int /* sid */, AudioSessionDumpEntry>,
    val sessionlessPlayers: List<AudioSessionDumpEntry> = emptyList(),
    val flingerSessions: Map<Int /* uid */, Set<Int> /* sid */> = emptyMap(),
    val resolvedSessions: Set<Int> = emptySet()
) : ISessionInfoDump
{
    override fun toString(): String {
        val sb = StringBuilder("\n--> Session stack\n")
        sessions.forEach { (key, value) ->
            sb.append("sid=$key\t-> $value")
            if (resolvedSessions.contains(key))
                sb.append(" (found for a player without a session id)")
            sb.append("\n")
        }
        if (sessionlessPlayers.isNotEmpty()) {
            sb.append("\n--> Players without a session id\n")
            sessionlessPlayers.forEach { sb.append("$it\n") }
        }
        return sb.toString()
    }
}
