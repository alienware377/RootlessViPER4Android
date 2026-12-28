package me.timschneeberger.rootlessjamesdsp.session.rootless

import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.model.rootless.MutedEffectSession
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.shared.BaseSessionDatabase
import me.timschneeberger.rootlessjamesdsp.utils.MutedAudioEffectFactory
import timber.log.Timber

class RootlessSessionDatabase(context: Context) : BaseSessionDatabase(context) {

    private val factory by lazy { MutedAudioEffectFactory() }
    // Goes through here so the bookkeeping can run without a device.
    internal var makeMuteEffect: (Int, String) -> AudioEffect? = { sid, pkg -> factory.make(sid, pkg) }
    private var sessionLossListener: OnSessionLossListener? = null
    private var appProblemListener: OnAppProblemListener? = null

    /**
     * Whether new sessions get the effect that mutes the app's own output.
     *
     * The screen capture method needs it: the capture is a copy, so the
     * original has to be silenced or it would be heard twice. The Shizuku
     * method must never have it. There the app's audio is moved into the
     * loopback route rather than copied, so the original is already off the
     * speaker, and a mute effect would follow the session into the route and
     * silence the very audio being captured. Sessions are still tracked in
     * that mode for the notification, the app list and idle detection.
     *
     * Changing it drops the current sessions, so their effects are released
     * now and the next poll creates them again the new way.
     */
    @Volatile
    var attachMuteEffects = true
        set(value) {
            if (field == value) return
            field = value
            clearSessions()
            warnedPlaceholders.clear()
            failedLookups.clear()
        }

    // Keys of the current dump that were found for a player without a session id.
    private var lookupSessions = emptySet<Int>()
    // Of those, the ones a mute effect could not be made for. They are not tried again while listed.
    private val failedLookups = mutableSetOf<Int>()
    // Placeholders already warned about, so the warning is not repeated on every poll.
    private val warnedPlaceholders = mutableSetOf<Int>()

    override val excludedPackages = arrayOf(
        context.packageName,

        // Non-music apps known to cause issues
        "com.google.android.googlequicksearchbox",
        "com.google.android.as",
        "com.kieronquinn.app.pixelambientmusic",
        "com.draftkings.sportsbook",
        "com.samsung.gpuwatchapp",
        "com.kalkiarts.hexabloompro"
    )

    /** Whether [packageName] is one of the apps that are never processed (see [excludedPackages]). */
    fun isIgnoredPackage(packageName: String) = excludedPackages.contains(packageName)

    override fun onDump(dump: ISessionInfoDump) {
        lookupSessions = (dump as? AudioServiceDump)?.resolvedSessions.orEmpty()
        failedLookups.retainAll(lookupSessions)
        warnedPlaceholders.retainAll(dump.sessions.keys)
    }

    override fun shouldAcceptSessionDump(id: Int, session: AudioSessionDumpEntry): Boolean {
        if (failedLookups.contains(id)) {
            Timber.v("Skipped session $id: no mute effect could be made for it ($session)")
            return false
        }
        if (!session.isUsageRecordable()) {
            Timber.d("Skipped session $id due to usage ($session)")
            return false
        }
        return true
    }

    override fun shouldAddSession(id: Int, uid: Int, packageName: String) = true

    /**
     * Only without mute effects. With them (the screen capture method) there is no session to
     * mute, so the player is not tracked: it does not keep the processor running or show in the
     * app list. The capture still takes in its audio while other apps keep it running, and since
     * the original is not muted, that audio is then heard twice.
     */
    override fun shouldAcceptSessionlessPlayer(key: Int, session: AudioSessionDumpEntry): Boolean {
        if (attachMuteEffects && warnedPlaceholders.add(key))
            Timber.w("No audio session found for ${session.packageName} (uid ${session.uid}); its output cannot be muted, so it is not processed")
        return !attachMuteEffects
    }

    override fun createSession(id: Int, uid: Int, packageName: String): MutedEffectSession? {
        if (!attachMuteEffects)
            return MutedEffectSession(uid, packageName, null)

        // -1 and 0 are the output stage and the output mix, not an app's session.
        if (id <= 0) {
            Timber.w("No mute effect for session $id ($packageName)")
            return null
        }

        val muteEffect = makeMuteEffect(id, packageName)
        if(muteEffect == null && lookupSessions.contains(id))
        {
            // Found for a player without a session id. AudioFlinger takes no such effect on an
            // MMAP stream, nor on a session that holds a FAST track (low latency AAudio, Oboe).
            // The app cannot be processed this way, so the session is left as it was before such
            // players were looked up: not tracked, and not tried again while it stays listed. It
            // is not reported as an app problem, since that stops processing for every app and
            // would ask to exclude an app whose normal streams are processed fine.
            Timber.w("No mute effect for session $id of $packageName (uid $uid), found for a player without a session id; it cannot be processed with screen capture")
            failedLookups.add(id)
            return null
        }
        if(muteEffect == null)
        {
            // Something weird happened, request user to solve issue
            appProblemListener?.onAppProblemDetected(uid)
            return null
        }
        return MutedEffectSession(uid, packageName, muteEffect)
    }

    override fun onSessionRemoved(item: IEffectSession) {
        (item as MutedEffectSession).run {
            try {
                audioMuteEffect?.enabled = false
                audioMuteEffect?.release()
            }
            catch (ex: Exception) {
                Timber.e("onSessionRemoved: effect already destroyed")
                Timber.d(ex)
            }
        }
    }

    init {
        factory.sessionLossListener = { sid, packageName ->
            sendFxCloseBroadcast(packageName, sid)
            sessionLossListener?.onSessionLost(sid)
        }
    }

    private fun sendFxCloseBroadcast(pkgName: String, sid: Int) {
        val intent = Intent("android.media.action.CLOSE_AUDIO_EFFECT_CONTROL_SESSION")
        intent.putExtra("android.media.extra.PACKAGE_NAME", pkgName)
        intent.putExtra("android.media.extra.AUDIO_SESSION", sid)
        intent.putExtra(EXTRA_IGNORE, 1)
        context.sendBroadcast(intent)

        Timber.d("Sent control session close request for $pkgName")
    }

    fun setOnSessionLossListener(newSessionLossListener: OnSessionLossListener) {
        sessionLossListener = newSessionLossListener
    }

    fun setOnAppProblemListener(newAppProblemListener: OnAppProblemListener) {
        appProblemListener = newAppProblemListener
    }

    interface OnSessionLossListener {
        fun onSessionLost(sid: Int)
    }

    interface OnAppProblemListener {
        fun onAppProblemDetected(uid: Int)
    }

    companion object {
        const val EXTRA_IGNORE = "rootlessjamesdsp.ignore"
    }
}

typealias OnRootlessSessionChangeListener = BaseSessionDatabase.OnSessionChangeListener