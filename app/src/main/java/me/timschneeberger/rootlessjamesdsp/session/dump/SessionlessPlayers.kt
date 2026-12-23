package me.timschneeberger.rootlessjamesdsp.session.dump

import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import timber.log.Timber

/**
 * Finds the sessions behind players that the audio service lists without a session id.
 *
 * An AAudio stream (Chrome, for example) is registered with session id -1, but the AudioTrack
 * that plays it has a real session, listed with its uid and usage in the audio policy dump. Every
 * policy session of the player's uid with a recordable usage stands in for it. Sessions with other
 * usages (a voice call, for instance) are left alone: they are not captured, so muting them would
 * silence them.
 *
 * A player whose session cannot be found is kept under a placeholder key, one per uid, unless its
 * uid already has a session in the list. A placeholder never reaches an audio effect; it only lets
 * the app tracking, the app list and idle detection see the player.
 */
internal object SessionlessPlayers {

    /** Placeholder key for a uid: below -1, so it never equals a real session id, 0 or -1. */
    fun keyFor(uid: Int): Int = -2 - uid

    fun isPlaceholder(key: Int): Boolean = key <= -2

    fun resolve(dump: AudioServiceDump, policy: ISessionInfoDump?): AudioServiceDump {
        if (dump.sessionlessPlayers.isEmpty())
            return dump

        val sessions = HashMap(dump.sessions)
        val known = policy?.sessions.orEmpty()

        dump.sessionlessPlayers.forEach next@ { player ->
            if (!player.isUsageRecordable())
                return@next

            val found = known.filter { (sid, entry) ->
                sid > 0 && entry.uid == player.uid && entry.isUsageRecordable() && !sessions.containsKey(sid)
            }
            if (found.isNotEmpty()) {
                Timber.d("Player without a session id ($player) resolved to sessions ${found.keys}")
                sessions.putAll(found)
            }
            else if (sessions.values.none { it.uid == player.uid }) {
                Timber.d("No session found for player without a session id ($player)")
                sessions[keyFor(player.uid)] = player
            }
        }

        return AudioServiceDump(sessions, dump.sessionlessPlayers)
    }
}
