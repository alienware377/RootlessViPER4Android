package me.timschneeberger.rootlessjamesdsp.session.dump

import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import timber.log.Timber

/**
 * Finds the sessions behind players that the audio service lists without a session id.
 *
 * An AAudio stream (Chrome, for example) is registered with session id -1, but the AudioTrack
 * that plays it has a real session, listed with its uid and attributes in the audio policy dump.
 * A policy session stands in for the player when it has the same uid and the same usage. Sessions
 * with other usages (a voice call, for instance) are left alone: they are not captured, so muting
 * them would silence them. So are sessions that opted out of media projection capture: the
 * capture leaves them out, so muting them would silence the app.
 *
 * A player whose session cannot be found is kept under a placeholder key, one per uid, unless its
 * uid already has a session with a recordable usage in the list. A placeholder never reaches an
 * audio effect; it only lets the app tracking, the app list and idle detection see the player.
 */
internal object SessionlessPlayers {

    /** Placeholder key for a uid: below -1, so it never equals a real session id, 0 or -1. */
    fun keyFor(uid: Int): Int = -2 - uid

    fun isPlaceholder(key: Int): Boolean = key <= -2

    fun resolve(dump: AudioServiceDump, policy: ISessionInfoDump?): AudioServiceDump {
        if (dump.sessionlessPlayers.isEmpty())
            return dump

        val sessions = HashMap(dump.sessions)
        val resolved = mutableSetOf<Int>()
        val known = policy?.sessions.orEmpty()

        dump.sessionlessPlayers.forEach next@ { player ->
            if (!player.isUsageRecordable())
                return@next

            val found = known.filter { (sid, entry) ->
                sid > 0 && entry.uid == player.uid && entry.hasSameUsage(player) &&
                        !entry.isProjectionCaptureBlocked() && !sessions.containsKey(sid)
            }
            if (found.isNotEmpty()) {
                Timber.d("Player without a session id ($player) resolved to sessions ${found.keys}")
                sessions.putAll(found)
                resolved.addAll(found.keys)
            }
            else if (sessions.values.none { it.uid == player.uid && it.isUsageRecordable() }) {
                Timber.d("No session found for player without a session id ($player)")
                sessions[keyFor(player.uid)] = player
            }
        }

        return dump.copy(sessions = sessions, resolvedSessions = dump.resolvedSessions + resolved)
    }
}
