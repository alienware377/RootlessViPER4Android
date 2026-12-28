package me.timschneeberger.rootlessjamesdsp.session.dump

import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import timber.log.Timber

/**
 * Finds the sessions behind players that the audio service lists without a session id (-1).
 *
 * An AAudio stream (Chrome, for example) is registered with session id -1, but the AudioTrack
 * that plays it has a real session, listed with its uid and attributes in the audio policy dump.
 * A policy session stands in for the player when it has the same uid and the same usage. Sessions
 * with other usages (a voice call, for instance) are left alone: they are not captured, so muting
 * them would silence them. So are sessions that opted out of media projection capture: the
 * capture leaves them out, so muting them would silence the app.
 *
 * When the policy dump has no match (or is not read: only the rootless manager reads it), the
 * sessions the audio flinger lists for the player's pid stand in, unless the policy dump lists
 * them with a usage that is not captured or as opted out of capture.
 *
 * A player whose session cannot be found is kept under a placeholder key, one per uid, unless its
 * uid already has a session with a recordable usage in the list. A placeholder never reaches an
 * audio effect; it only lets the app tracking, the app list and idle detection see the player.
 * When that player has started, those sessions of its uid count as playing, even if their own
 * players are paused: the app is playing through the player that has no session.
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
        // Keys that stand in for a player that is not playing are not playing either
        val quiet = mutableSetOf<Int>()
        // Keys of a uid whose started player has no session of its own: that app is playing
        val woken = mutableSetOf<Int>()
        val known = policy?.sessions.orEmpty()

        dump.sessionlessPlayers.forEach next@ { player ->
            if (!player.isUsageRecordable())
                return@next
            val playerQuiet = player.uid in dump.quietSessionlessUids

            val found = known.filter { (sid, entry) ->
                sid > 0 && entry.uid == player.uid && entry.hasSameUsage(player) &&
                        !entry.isProjectionCaptureBlocked() && !sessions.containsKey(sid)
            }
            if (found.isNotEmpty()) {
                Timber.d("Player without a session id ($player) resolved to sessions ${found.keys}")
                sessions.putAll(found)
                resolved.addAll(found.keys)
                if (playerQuiet) quiet.addAll(found.keys)
                return@next
            }

            val byPid = dump.flingerSessions[player.uid].orEmpty().filter { sid ->
                sid > 0 && !sessions.containsKey(sid) &&
                        known[sid]?.let { it.isUsageRecordable() && !it.isProjectionCaptureBlocked() } ?: true
            }
            if (byPid.isNotEmpty()) {
                Timber.d("Player without a session id ($player) resolved to sessions $byPid by pid")
                byPid.forEach { sessions[it] = player }
                resolved.addAll(byPid)
                if (playerQuiet) quiet.addAll(byPid)
            }
            else {
                // Session 0 is the output mix, shared by every app: it does not count as the uid's.
                val ownKeys = sessions.filter { (sid, it) ->
                    sid != 0 && it.uid == player.uid && it.isUsageRecordable()
                }.keys
                if (ownKeys.isEmpty()) {
                    Timber.d("No session found for player without a session id ($player)")
                    sessions[keyFor(player.uid)] = player
                    if (playerQuiet) quiet.add(keyFor(player.uid))
                }
                else if (!playerQuiet)
                    woken.addAll(ownKeys)
            }
        }

        return dump.copy(
            sessions = sessions,
            resolvedSessions = dump.resolvedSessions + resolved,
            quietSessions = dump.quietSessions + quiet - woken
        )
    }
}
