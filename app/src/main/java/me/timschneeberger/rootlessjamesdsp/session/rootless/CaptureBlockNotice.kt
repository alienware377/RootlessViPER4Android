package me.timschneeberger.rootlessjamesdsp.session.rootless

import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapturePolicy
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.model.rootless.SessionRecordingPolicyEntry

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
 * who is playing, the capture allowlist log says who blocks capture. Each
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
     * @param sessions what the session dump lists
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

        val muted = dismissed()
        val playing = found.values
            .filter { it.packageName !in muted }
            .sortedBy { it.packageName }
        val fresh = playing.filter { reported.add(it.packageName) }
        return Result(playing, fresh)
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

        /** Whether the notice may point to Capture with Shizuku: rootless builds on Android 13 or newer. */
        fun suggestsShizuku(isRootless: Boolean, sdkInt: Int): Boolean =
            isRootless && sdkInt >= ShizukuCapturePolicy.MIN_SDK
    }
}
