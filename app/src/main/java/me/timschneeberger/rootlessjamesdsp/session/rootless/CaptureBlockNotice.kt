package me.timschneeberger.rootlessjamesdsp.session.rootless

import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapturePolicy
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.model.rootless.SessionRecordingPolicyEntry
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump

/**
 * Decides when to point out that a playing app blocks audio capture.
 *
 * An app that sets allowPlaybackCapture=false gives screen capture nothing
 * but silence, so it is never processed, and without a hint the status
 * notification only says that processing is idle. The Shizuku method moves
 * the audio instead of copying it and reaches such apps, so nothing is said
 * there.
 *
 * Everything comes from what a poll has already read: the session dump says
 * who is playing (see [playingSessions]), the capture allowlist log says who
 * blocks capture. Each
 * app is reported once per processing start (see [reset]); an app whose
 * notice was turned off for good is not reported at all.
 *
 * Free of Android types so it can be tested on the JVM.
 */
class CaptureBlockNotice {

    data class App(val uid: Int, val packageName: String)

    data class Result(
        /** Blocking apps that are playing now, for the status notification. */
        val playing: List<App>,
        /** Of those, the ones not reported since the last [reset]. They count as reported now. */
        val fresh: List<App>,
    )

    private val reported = mutableSetOf<String>()

    /** A new processing start: every app may be reported once again. */
    fun reset() {
        reported.clear()
    }

    /**
     * @param screenCapture whether processing runs with screen capture right now
     * @param sessions the playing sessions of the dump, see [playingSessions]
     * @param policies the capture allowlist log, by package
     * @param skipped whether the app list leaves an app out of processing (by uid and package)
     * @param dismissed the packages whose notice was turned off for good; only read when needed
     */
    fun update(
        screenCapture: Boolean,
        sessions: Collection<AudioSessionDumpEntry>,
        policies: Collection<SessionRecordingPolicyEntry>,
        skipped: (Int, String) -> Boolean,
        dismissed: () -> Set<String>,
    ): Result {
        if (!screenCapture) return NONE
        val restricted = policies.filter { it.isRestricted }
        if (restricted.isEmpty()) return NONE

        val found = linkedMapOf<String, App>()
        for (session in sessions) {
            if (!session.isUsageRecordable()) continue
            val policy = restricted.firstOrNull { matches(it, session) } ?: continue
            if (found.containsKey(policy.packageName)) continue
            if (skipped(session.uid, policy.packageName)) continue
            found[policy.packageName] = App(session.uid, policy.packageName)
        }
        if (found.isEmpty()) return NONE

        val turnedOff = dismissed()
        val playing = found.values
            .filter { it.packageName !in turnedOff }
            .sortedBy { it.packageName }
        val fresh = playing.filter { reported.add(it.packageName) }
        return Result(playing, fresh)
    }

    /** What the notice says about Capture with Shizuku. */
    enum class ShizukuHint {
        /** Not available: the rooted app, or Android 12 and older. */
        None,
        /** The setting is off: turning it on lets the app be processed. */
        TurnOn,
        /** The setting is on, but this run fell back to screen capture. */
        StartShizuku,
    }

    companion object {
        private val NONE = Result(emptyList(), emptyList())

        /**
         * The log names packages and the session dump names uids. The policy
         * entry has the uid when the package could be looked up; a session
         * whose uid has no package shows the uid as its package name.
         */
        private fun matches(policy: SessionRecordingPolicyEntry, session: AudioSessionDumpEntry) =
            (policy.uid > 0 && policy.uid == session.uid) || policy.packageName == session.packageName

        /**
         * The sessions of [dump] whose players are playing. An app keeps a
         * paused or stopped player around for a while, and that is no reason
         * for a notice. A dump that has no player state counts all of them.
         */
        fun playingSessions(dump: ISessionInfoDump): List<AudioSessionDumpEntry> =
            dump.sessions.filterKeys(dump::isPlaying).values.toList()

        fun shizukuHint(isRootless: Boolean, sdkInt: Int, settingOn: Boolean): ShizukuHint = when {
            !isRootless || sdkInt < ShizukuCapturePolicy.MIN_SDK -> ShizukuHint.None
            settingOn -> ShizukuHint.StartShizuku
            else -> ShizukuHint.TurnOn
        }

        /**
         * The sentences of the notice, as string resources, in order. The
         * first one names the app. [muted] is for apps that are captured
         * anyway because "Exclude unsupported apps" is off: they stay muted,
         * so nothing of them is heard at all.
         */
        fun messageParts(hint: ShizukuHint, muted: Boolean): List<Int> = buildList {
            add(if (muted) R.string.capture_blocked_text_muted else R.string.capture_blocked_text)
            when (hint) {
                ShizukuHint.None -> {}
                ShizukuHint.TurnOn -> add(R.string.capture_blocked_hint_shizuku_off)
                ShizukuHint.StartShizuku -> add(R.string.capture_blocked_hint_shizuku_start)
            }
            if (muted)
                add(R.string.capture_blocked_hint_exclude)
        }

        /** Whether the notice should open the settings, where each of its hints can be acted on. */
        fun opensSettings(hint: ShizukuHint, muted: Boolean): Boolean =
            hint == ShizukuHint.TurnOn || muted

        /**
         * Whether a session belongs to one of the [blocked] apps. Those are
         * left out of the "Active apps" line: nothing of them is processed.
         */
        fun isBlockedSession(uid: Int, packageName: String, blocked: Collection<App>): Boolean =
            blocked.any { it.uid == uid || it.packageName == packageName }
    }
}
