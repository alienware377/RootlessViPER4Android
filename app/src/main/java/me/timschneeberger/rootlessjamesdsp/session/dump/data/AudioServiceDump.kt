package me.timschneeberger.rootlessjamesdsp.session.dump.data

import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry

/**
 * [sessions] holds the players that report a real audio session id. [sessionlessPlayers] holds
 * the ones that report none (-1 or 0), such as AAudio streams: the stream is registered without a
 * session, while the AudioTrack behind it has one that only the audio policy dump lists.
 */
data class AudioServiceDump(
    override val sessions: HashMap<Int /* sid */, AudioSessionDumpEntry>,
    val sessionlessPlayers: List<AudioSessionDumpEntry> = emptyList()
) : ISessionInfoDump
{
    override fun toString(): String {
        val sb = StringBuilder("\n--> Session stack\n")
        sessions.forEach { (key, value) ->
            sb.append("sid=$key\t-> $value\n")
        }
        if (sessionlessPlayers.isNotEmpty()) {
            sb.append("\n--> Players without a session id\n")
            sessionlessPlayers.forEach { sb.append("$it\n") }
        }
        return sb.toString()
    }
}
