package me.timschneeberger.rootlessjamesdsp.session.dump.data

import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry

interface ISessionInfoDump : IDump {
    val sessions: HashMap<Int /* sid */, AudioSessionDumpEntry>

    /**
     * Whether a player of [sid] is playing right now. A dump that does not
     * list the player state counts every session as playing.
     */
    fun isPlaying(sid: Int): Boolean = true
}