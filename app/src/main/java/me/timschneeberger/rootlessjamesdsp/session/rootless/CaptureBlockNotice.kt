package me.timschneeberger.rootlessjamesdsp.session.rootless

import android.content.Intent
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapturePolicy
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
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
 * Uses no Android types apart from intent flag constants, so it can be tested on the JVM.
 */
class CaptureBlockNotice {

    data class App(val uid: Int, val packageName: String)

    data class Result(
        /**
         * Every blocking app that is playing now, turned off for good or not.
         * None of them is processed, so they are left out of the "Active apps" line.
         */
        val blocked: List<App>,
        /** Of those, the ones not turned off for good: the status notification names them. */
        val playing: List<App>,
        /** Of those, the ones not reported since the last [reset]. They count as reported now. */
        val fresh: List<App>,
    )

    /** What a posted notice said, so it can be posted again in a new language. */
    data class Posted(val hint: ShizukuHint, val muted: Boolean, val locales: String)

    private val reported = mutableSetOf<String>()
    private val posted = mutableMapOf<String, Posted>()

    /** A new processing start: every app may be reported once again. */
    fun reset() {
        reported.clear()
        posted.clear()
    }

    /** Remembers what the notice of [packageName] said. */
    fun posted(packageName: String, notice: Posted) {
        posted[packageName] = notice
    }

    /**
     * The notices to post again because the language changed: those still
     * showing ([showing], by package) that were written in other [locales].
     */
    fun toRepost(showing: Collection<String>, locales: String): Map<String, Posted> =
        posted.filter { (pkg, notice) -> pkg in showing && notice.locales != locales }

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
        val blocked = found.values.sortedBy { it.packageName }
        val playing = blocked.filter { it.packageName !in turnedOff }
        val fresh = playing.filter { reported.add(it.packageName) }
        return Result(blocked, playing, fresh)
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
        private val NONE = Result(emptyList(), emptyList(), emptyList())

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
         * The flags of the activity the notice opens. The settings open on top
         * of the app's task, so Back goes on to the app and an open screen of
         * it is kept; the main screen starts fresh, as from the status
         * notification.
         */
        fun openFlags(opensSettings: Boolean): Int =
            if (opensSettings)
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            else
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_CLEAR_TASK

        /**
         * Whether [app] stays muted: with "Exclude unsupported apps" off it is
         * captured anyway, but only a session that was taken in ([taken], the
         * tracked sessions) has a mute effect. A player without a session of
         * its own (an AAudio stream whose sessions all opted out of capture)
         * is never taken in, so it is heard, just not processed.
         */
        fun isMuted(excludeRestricted: Boolean, app: App, taken: Iterable<IEffectSession>): Boolean =
            !excludeRestricted && taken.any { it.uid == app.uid }

        /**
         * Whether the app list keeps an app out of processing, or it is one of
         * the apps that are never processed ([ignored]). [listed] are the uids
         * of the app list; in allowlist mode an empty list captures every app.
         */
        fun isLeftOut(
            allowlistMode: Boolean,
            listed: Collection<Int>,
            ignored: (String) -> Boolean,
            uid: Int,
            packageName: String,
        ): Boolean {
            if (ignored(packageName)) return true
            return if (allowlistMode) listed.isNotEmpty() && uid !in listed else uid in listed
        }

        /**
         * Whether a session belongs to one of the [blocked] apps. Those are
         * left out of the "Active apps" line: nothing of them is processed.
         */
        fun isBlockedSession(uid: Int, packageName: String, blocked: Collection<App>): Boolean =
            blocked.any { it.uid == uid || it.packageName == packageName }
    }
}
