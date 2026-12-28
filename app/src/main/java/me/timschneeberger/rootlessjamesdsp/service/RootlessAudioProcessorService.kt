package me.timschneeberger.rootlessjamesdsp.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import androidx.core.math.MathUtils.clamp
import androidx.lifecycle.Observer
import androidx.lifecycle.asLiveData
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.plus
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.capture.PcmPipeReader
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapture
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCaptureClient
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapturePolicy
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCaptureUserService
import me.timschneeberger.rootlessjamesdsp.flavor.CrashlyticsImpl
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspLocalEngine
import me.timschneeberger.rootlessjamesdsp.interop.ProcessorMessageHandler
import me.timschneeberger.rootlessjamesdsp.lowlatency.LatencyReport
import me.timschneeberger.rootlessjamesdsp.lowlatency.LowLatencyPlan
import me.timschneeberger.rootlessjamesdsp.lowlatency.PipelineIo
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.model.preference.AudioEncoding
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistRepository
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp
import me.timschneeberger.rootlessjamesdsp.recording.ProcessedRecording
import me.timschneeberger.rootlessjamesdsp.recording.RecordingState
import me.timschneeberger.rootlessjamesdsp.model.rootless.SessionRecordingPolicyEntry
import me.timschneeberger.rootlessjamesdsp.receiver.CaptureBlockedReceiver
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.rootless.CaptureBlockNotice
import me.timschneeberger.rootlessjamesdsp.session.rootless.OnRootlessSessionChangeListener
import me.timschneeberger.rootlessjamesdsp.session.rootless.RootlessSessionDatabase
import me.timschneeberger.rootlessjamesdsp.session.rootless.RootlessSessionManager
import me.timschneeberger.rootlessjamesdsp.session.rootless.SessionRecordingPolicyManager
import me.timschneeberger.rootlessjamesdsp.smoothvolume.RootlessOutputLag
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.ProcessedTrackUsage
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_PREFERENCES_UPDATED
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SAMPLE_RATE_UPDATED
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_HARD_REBOOT_CORE
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_RELOAD_LIVEPROG
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_SOFT_REBOOT_CORE
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getParcelableAs
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasRecordPermission
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications
import me.timschneeberger.rootlessjamesdsp.utils.notifications.ServiceNotificationHelper
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.io.IOException


@RequiresApi(Build.VERSION_CODES.Q)
class RootlessAudioProcessorService : BaseAudioProcessorService() {
    // System services
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager

    // Media projection token
    @Volatile
    private var mediaProjection: MediaProjection? = null
    private var mediaProjectionStartIntent: Intent? = null

    // Processing
    @Volatile
    private var recreateRecorderRequested = false
    private var pipeline: PipelineThread? = null
    // The old pipeline thread is still leaving and the next one starts when it has
    private var restartPending = false
    // A pipeline that was asked to end and has not exited yet, for onDestroy to wait for
    private var retiring: PipelineThread? = null
    private lateinit var engine: JamesDspLocalEngine
    private val isRunning: Boolean
        get() = pipeline != null || restartPending
    private val engineRateLock = Any()
    // Set in onDestroy, on the main thread, which must never wait for engineRateLock
    // (a rate being set can wait behind a long impulse response load). The engine
    // itself drops a rate announced after it closed.
    @Volatile private var engineClosed = false
    // The early rate thread of the Shizuku start, so the engine is not freed under it
    @Volatile private var engineRateThread: Thread? = null

    // Session management
    private lateinit var sessionManager: RootlessSessionManager
    private var sessionLossRetryCount = 0
    @Volatile
    private var notificationSessions: Array<IEffectSession> = emptyArray()

    // Apps that are playing but block audio capture, so screen capture cannot process them
    private val captureBlockNotice = CaptureBlockNotice()
    // All of them, left out of the "Active apps" line
    @Volatile
    private var notificationBlocked: List<CaptureBlockNotice.App> = emptyList()
    // Those not turned off with "Don't show again", named in the status text
    @Volatile
    private var notificationBlockedNamed: List<CaptureBlockNotice.App> = emptyList()

    // Idle detection
    @Volatile
    private var isProcessorIdle = false
    /** Counts the continuous digital silence seen by the capture thread. */
    private val silenceGate = SilenceGate()
    @Volatile
    private var suspendOnIdle = false
    // The processing thread sleeps here while idle and is poked when that may have changed
    private val idleGate = IdleGate()

    // Counts pipeline builds. A processing thread that outlives its restart
    // (stuck in a blocking read or write) must not feed the recording next
    // to the new one, so only the current build's thread may tap.
    @Volatile private var pipelineGeneration = 0

    // Saves the processed audio to a file while the user has a recording going
    private val recording by lazy {
        ProcessedRecording(this) {
            scheduleStatusNotification()
            // A sleeping idle wait has to see a recording start or end
            idleGate.poke()
        }
    }

    // The status notification follows the session list, which changes in bursts
    // (one callback per added or removed session, and again on each recorder
    // rebuild). Each post costs a package lookup per app, a binder call and a
    // redraw in SystemUI, and the system drops posts that come faster than
    // about five a second, possibly the last one. One post after the burst
    // shows the end state.
    private val statusNotificationPush = Runnable {
        if (!isServiceDisposing)
            ServiceNotificationHelper.pushServiceNotification(this, notificationSessions, notificationBlocked, notificationBlockedNamed)
    }

    // A new app or system language: the status text and the capture block
    // notices still showing are posted again in it. Anything else leaves the
    // text as it is and the post is skipped.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scheduleStatusNotification()
        repostCaptureBlockedNotices()
    }

    private fun repostCaptureBlockedNotices() {
        if (isServiceDisposing) return
        val locales = resources.configuration.locales.toLanguageTags()
        val showing = ServiceNotificationHelper.showingCaptureBlockedNotices(this)
        captureBlockNotice.toRepost(showing, locales).forEach { (pkg, notice) ->
            ServiceNotificationHelper.pushCaptureBlockedNotification(this, pkg, notice.hint, notice.muted)
            captureBlockNotice.posted(pkg, notice.copy(locales = locales))
        }
    }

    private fun scheduleStatusNotification() {
        mainHandler.removeCallbacks(statusNotificationPush)
        mainHandler.postDelayed(statusNotificationPush, STATUS_NOTIFICATION_DELAY_MS)
    }

    // Capture backend. A run uses exactly one of the two: screen capture
    // (MediaProjection) or Shizuku. Never both, that would be doubled audio.
    private var shizukuCapture = false
    // Read by the capture thread, dropped by the main thread
    @Volatile
    private var shizukuClient: ShizukuCaptureClient? = null
    /** Set once the Shizuku capture delivered its pipe; before that a failure counts as a failed start. */
    private var shizukuCaptureStarted = false
    /**
     * Whether an activity is waiting to hear how the start went. Both callers
     * of [startShizuku] wait; a start Android redelivers after this process
     * was killed has nobody waiting, so a failure there gets a notification.
     */
    private var shizukuStartHasWaiter = false
    /** The helper, the client and the capture thread can all report the same end. Act once. */
    private var shizukuEndHandled = false
    private var isForeground = false
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    // Exclude restricted apps flag
    @Volatile
    private var excludeRestrictedSessions = false

    // Whether the app list names what to process rather than what to skip
    @Volatile
    private var allowlistMode = false
    // Play the processed audio as "unknown" like older versions did. Off by
    // default; see ProcessedTrackUsage for why media is the better choice.
    @Volatile
    private var legacyUnknownTrackType = false

    // Termination flags. The processing thread has its own stop flag as well
    // (see PipelineThread); this one means no pipeline may be started again.
    @Volatile
    private var isProcessorDisposing = false
    @Volatile
    private var isServiceDisposing = false

    // Shared preferences
    private val preferences: Preferences.App by inject()
    private val preferencesVar: Preferences.Var by inject()

    // Room databases
    private val applicationScope = CoroutineScope(SupervisorJob())
    private val blockedAppDatabase by lazy { AppBlocklistDatabase.getDatabase(this, applicationScope) }
    private val blockedAppRepository by lazy { AppBlocklistRepository(blockedAppDatabase.appBlocklistDao()) }
    private val blockedApps by lazy { blockedAppRepository.blocklist.asLiveData() }
    // The list the current recorder was built with. The database delivers its
    // first value shortly after the service started, which is usually the
    // list the recorder already has.
    private val blockListTracker = BlockListTracker()
    private val blockedAppObserver = Observer<List<BlockedApp>?> {
        val rebuild = isRunning && blockListTracker.needsRebuild(it?.map { app -> app.uid }.orEmpty())
        Timber.d("blockedAppObserver: Database changed; rebuild=$rebuild")
        if(rebuild)
            requestRecreate()
    }

    // The list read straight from the database at start, for a recorder that is
    // built before the LiveData above has its first value
    private lateinit var storedBlockList: StoredBlockList

    /**
     * The app list for a recorder that is about to be built; remembered as what that recorder has.
     *
     * Before the LiveData has a value this waits a little for the stored list,
     * once per service start. The wait is outside the tracker's lock, so a
     * value arriving meanwhile is not held up by it. If the read takes longer
     * than that, the recorder is built without a list and rebuilt when the
     * value arrives.
     */
    private fun blockedUids(): List<Int> {
        if (blockedApps.value == null)
            storedBlockList.await(BLOCKLIST_WAIT_MS)
        return blockListTracker.take {
            StoredBlockList.pick(blockedApps.value?.map { it.uid }, storedBlockList.now())
        }
    }

    override fun onCreate() {
        super.onCreate()

        // Get reference to system services
        audioManager = getSystemService<AudioManager>()!!
        mediaProjectionManager = getSystemService<MediaProjectionManager>()!!
        notificationManager = getSystemService<NotificationManager>()!!

        // Setup session manager
        sessionManager = RootlessSessionManager(this)
        // No session is taken in until the first recorder sets which apps it
        // captures (applySessionFilter). Before that the session list has no
        // app list to go by, so it would take in every app, mute it and name
        // it in the notification, even apps the allowlist leaves out. The
        // Shizuku method can take seconds to connect, which makes that window
        // long enough to see.
        sessionManager.sessionDatabase.setAllowedUids(arrayOf())
        sessionManager.sessionDatabase.setOnSessionLossListener(onSessionLossListener)
        sessionManager.sessionDatabase.setOnAppProblemListener(onAppProblemListener)
        sessionManager.sessionDatabase.registerOnSessionChangeListener(onSessionChangeListener)
        sessionManager.sessionPolicyDatabase.registerOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
        sessionManager.onPollHandled = ::checkCaptureBlocks

        // Setup core engine
        // The settings are sent once the sample rate is known, when the processing
        // thread sets it: every effect is designed for a rate, so a push before that
        // is designed for no rate at all (the impulse response loads as zero frames)
        // and is thrown away and done again by the rate change.
        engine = JamesDspLocalEngine(this, ProcessorMessageHandler())

        // Setup general-purpose broadcast receiver
        val filter = IntentFilter()
        filter.addAction(ACTION_PREFERENCES_UPDATED)
        filter.addAction(Constants.ACTION_ASSETS_INSTALLED)
        filter.addAction(ACTION_SAMPLE_RATE_UPDATED)
        filter.addAction(ACTION_SERVICE_RELOAD_LIVEPROG)
        filter.addAction(ACTION_SERVICE_HARD_REBOOT_CORE)
        filter.addAction(ACTION_SERVICE_SOFT_REBOOT_CORE)
        filter.addAction(Constants.ACTION_BINAURAL_SET_READY)
        registerLocalReceiver(broadcastReceiver, filter)

        // Setup shared preferences
        preferences.registerOnSharedPreferenceChangeListener(preferencesListener)
        loadFromPreferences(getString(R.string.key_powersave_suspend))
        loadFromPreferences(getString(R.string.key_session_exclude_restricted))
        loadFromPreferences(getString(R.string.key_blocklist_allowlist_mode))
        loadFromPreferences(getString(R.string.key_output_legacy_unknown_type))

        // Setup database observer. The one-off read starts now so it is
        // usually done by the time the first recorder is built.
        storedBlockList = StoredBlockList(applicationScope + Dispatchers.IO) {
            blockedAppRepository.blocklist.first().map { it.uid }
        }
        blockedApps.observeForever(blockedAppObserver)

        recording.attach()

        notificationManager.cancel(Notifications.ID_SERVICE_STARTUP)

        // No need to recreate in this stage
        recreateRecorderRequested = false

        // The foreground call is made in onStartCommand: its type depends on
        // the capture method, which only the start intent says.
    }

    /**
     * Android wants a foreground call for every startForegroundService,
     * stop requests included. Screen capture runs as a media projection
     * service; Shizuku capture has no projection, so it runs as media
     * playback, which is what it is. If Android refuses the preferred type
     * the other one is tried, so a start never crashes over the type.
     */
    private fun enterForeground(shizuku: Boolean) {
        if (isForeground) return
        val notification = ServiceNotificationHelper.createServiceNotification(this, arrayOf())
        val playback = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        val projection = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        val first = if (shizuku) playback else projection
        val second = if (shizuku) projection else playback
        try {
            startForeground(Notifications.ID_SERVICE_STATUS, notification, first)
        }
        catch (ex: Exception) {
            Timber.w(ex, "Foreground type $first refused, trying $second")
            try {
                startForeground(Notifications.ID_SERVICE_STATUS, notification, second)
            }
            catch (ex2: Exception) {
                Timber.e(ex2, "Could not enter the foreground")
            }
        }
        isForeground = true
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {

        Timber.d("onStartCommand")

        val wantsShizuku = intent.action == ACTION_START &&
                intent.getBooleanExtra(EXTRA_SHIZUKU_CAPTURE, false)
        if (wantsShizuku && !isRunning && shizukuClient == null)
            shizukuCaptureActive = true
        enterForeground(wantsShizuku || shizukuCapture)

        // Handle intent action
        when (intent.action) {
            null -> {
                Timber.wtf("onStartCommand: intent.action is null")
            }
            ACTION_START -> {
                Timber.d("Starting service")
            }
            ACTION_STOP -> {
                Timber.d("Stopping service")
                stopSelf()
                return START_NOT_STICKY
            }
            RecordingState.ACTION_NOTIFICATION_STOP -> {
                recording.stop()
                if (!isRunning && shizukuClient == null)
                    stopSelf()
                return START_NOT_STICKY
            }
        }

        // Already running, or a Shizuku capture still connecting
        if (isRunning || shizukuClient != null) {
            return START_NOT_STICKY
        }

        // Cancel outdated notifications
        notificationManager.cancel(Notifications.ID_SERVICE_SESSION_LOSS)
        notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)
        notificationManager.cancel(Notifications.ID_SHIZUKU_CAPTURE_LOST)

        // A new start: each app that blocks capture may be reported once again,
        // and the notices of the last run may no longer be true (this run may
        // use the Shizuku method, which reaches those apps)
        captureBlockNotice.reset()
        notificationBlocked = emptyList()
        notificationBlockedNamed = emptyList()
        ServiceNotificationHelper.cancelCaptureBlockedNotifications(this)

        if (wantsShizuku) {
            shizukuStartHasWaiter = (flags and START_FLAG_REDELIVERY) == 0
            startShizukuCapture()
            return START_REDELIVER_INTENT
        }

        shizukuCapture = false
        shizukuCaptureActive = false
        sessionManager.sessionDatabase.attachMuteEffects = true

        // Setup media projection
        mediaProjectionStartIntent = intent.extras?.getParcelableAs(EXTRA_MEDIA_PROJECTION_DATA)

        mediaProjection = try {
            mediaProjectionManager.getMediaProjection(
                Activity.RESULT_OK,
                mediaProjectionStartIntent!!
            )
        }
        catch (ex: Exception) {
            Timber.e("Failed to acquire media projection")
            sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
            Timber.e(ex)
            null
        }

        mediaProjection?.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        if (mediaProjection != null) {
            startRecording()
            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
        } else {
            Timber.w("Failed to capture audio")
            stopSelf()
        }

        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        isServiceDisposing = true
        mainHandler.removeCallbacks(statusNotificationPush)
        shizukuCaptureActive = false

        // Shizuku capture: drop the route FIRST, for the same reason as the
        // projection below. Until it is gone every app plays into it and is
        // silent. This also ends the pipe, which wakes the capture thread.
        releaseShizukuClient()

        // Release the projection FIRST. If anything below fails, the capture
        // must still be handed back or every app on the device stays silent
        // until this process is killed.
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        }
        catch (ex: Exception) { Timber.e(ex, "Failed to release media projection") }
        finally { mediaProjection = null }

        // Stop recording and release engine
        var leaving = emptyList<PipelineThread>()
        try { leaving = stopRecording() }
        catch (ex: Exception) { Timber.e(ex, "Failed to stop recording") }
        try { recording.close() }
        catch (ex: Exception) { Timber.e(ex, "Failed to close the processed audio file") }
        engineClosed = true
        try { closeEngineAfter(leaving) }
        catch (ex: Throwable) { Timber.e(ex, "Failed to close engine") }

        // Stop foreground service
        try { stopForeground(STOP_FOREGROUND_REMOVE) }
        catch (ex: Exception) { Timber.e(ex) }

        // Notify app about service termination
        sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STOPPED))

        // Unregister database observer
        blockedApps.removeObserver(blockedAppObserver)

        // Unregister receivers and release resources
        unregisterLocalReceiver(broadcastReceiver)

        sessionManager.sessionPolicyDatabase.unregisterOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
        sessionManager.sessionDatabase.unregisterOnSessionChangeListener(onSessionChangeListener)
        sessionManager.destroy()

        preferences.unregisterOnSharedPreferenceChangeListener(preferencesListener)
        notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
        // Nothing is processed any more, so what they say is out of date
        ServiceNotificationHelper.cancelCaptureBlockedNotifications(this)

        stopSelf()
        super.onDestroy()
    }

    // Preferences listener
    private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener {
            _, key ->
        loadFromPreferences(key)
    }

    // Projection termination callback
    private val projectionCallback = object: MediaProjection.Callback() {
        override fun onStop() {
            if(isServiceDisposing) {
                // Planned shutdown
                return
            }

            Timber.w("Capture permission revoked. Stopping service.")

            sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))

            // Always shut down, only the toast is conditional: a capture that
            // cannot deliver would leave every muted app silent, since rootless
            // mode mutes the source and replays it processed.
            if(!preferencesVar.get<Boolean>(R.string.key_is_activity_active))
                this@RootlessAudioProcessorService.toast(getString(R.string.capture_permission_revoked_toast))

            notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
            stopSelf()
        }
    }

    // General purpose broadcast receiver
    private val broadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                // Every card, not only the convolver. Most of the fork effects
                // work their delays, filters and time constants out from the
                // rate when their settings arrive and have no rate refresh of
                // their own, and the sync only resends cards whose settings
                // changed, so they went on running at the old rate. Clearing
                // the cache makes every card count as changed, as the soft
                // reboot does. This is also the first push of all the settings
                // after a start, which waits for the rate of the first stream.
                ACTION_SAMPLE_RATE_UPDATED -> { engine.clearCache(); engine.syncWithPreferences() }
                ACTION_PREFERENCES_UPDATED -> engine.syncWithPreferences()
                // Bundled files finished copying; settings that named them
                // may have been applied while they were missing.
                Constants.ACTION_ASSETS_INSTALLED -> engine.syncWithPreferences(Constants.LIBRARY_NAMESPACES)
                // A head set finished preparing in the background.
                Constants.ACTION_BINAURAL_SET_READY -> engine.syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
                ACTION_SERVICE_RELOAD_LIVEPROG -> engine.reloadLiveprog(intent.getStringExtra(Constants.EXTRA_LIVEPROG_FILE))
                ACTION_SERVICE_HARD_REBOOT_CORE -> restartRecording()
                ACTION_SERVICE_SOFT_REBOOT_CORE -> requestAudioRecordRecreation()
            }
        }
    }

    // Session loss listener
    private val onSessionLossListener = object: RootlessSessionDatabase.OnSessionLossListener {
        override fun onSessionLost(sid: Int) {
            // Push notification if enabled
            if(!preferences.get<Boolean>(R.string.key_session_loss_ignore)) {
                // Check if retry count exceeded
                if(sessionLossRetryCount < SESSION_LOSS_MAX_RETRIES) {
                    // Retry
                    sessionLossRetryCount++
                    Timber.d("Session lost. Retry count: $sessionLossRetryCount/$SESSION_LOSS_MAX_RETRIES")
                    sessionManager.pollOnce(false)
                    restartRecording()
                    return
                }
                else {
                    sessionLossRetryCount = 0
                    Timber.d("Giving up on saving session. User interaction required.")
                }

                // Request users attention
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
                ServiceNotificationHelper.pushSessionLossNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent)
                this@RootlessAudioProcessorService.toast(getString(R.string.session_control_loss_toast), false)
                Timber.w("Terminating service due to session loss")
                stopSelf()
            }
        }
    }

    // Session change listener
    private val onSessionChangeListener = object : OnRootlessSessionChangeListener {
        override fun onSessionChanged(sessionList: HashMap<Int, IEffectSession>) {
            isProcessorIdle = sessionList.size == 0
            idleGate.poke()
            Timber.d("onSessionChanged: isProcessorIdle=$isProcessorIdle")

            notificationSessions = sessionList.values.toTypedArray()
            scheduleStatusNotification()
        }
    }

    // App problem listener
    private val onAppProblemListener = object : RootlessSessionDatabase.OnAppProblemListener {
        override fun onAppProblemDetected(uid: Int) {
            // Push notification if enabled
            if(!preferences.get<Boolean>(R.string.key_session_app_problem_ignore)) {
                // Request users attention
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)

                // Determine if we should redirect instantly, or push a non-intrusive notification
                if(preferencesVar.get<Boolean>(R.string.key_is_activity_active) ||
                    preferencesVar.get<Boolean>(R.string.key_is_app_compat_activity_active)) {
                    startActivity(
                        ServiceNotificationHelper.createAppTroubleshootIntent(
                            this@RootlessAudioProcessorService,
                            mediaProjectionStartIntent,
                            uid,
                            directLaunch = true
                        )
                    )
                    notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)
                }
                else
                    ServiceNotificationHelper.pushAppIssueNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent, uid)

                this@RootlessAudioProcessorService.toast(getString(R.string.session_app_compat_toast), false)
                Timber.w("Terminating service due to app incompatibility; redirect user to troubleshooting options")
                stopSelf()
            }
        }
    }

    // Session policy change listener
    private val onSessionPolicyChangeListener = object : SessionRecordingPolicyManager.OnSessionRecordingPolicyChangeListener {
        override fun onSessionRecordingPolicyChanged(sessionList: HashMap<String, SessionRecordingPolicyEntry>, isMinorUpdate: Boolean) {
            if(shizukuCapture) {
                // Apps that block screen capture are captured fine this way
                return
            }
            if(!this@RootlessAudioProcessorService.excludeRestrictedSessions) {
                Timber.d("onRestrictedSessionChanged: blocked; excludeRestrictedSessions disabled")
                return
            }

            if(!isMinorUpdate) {
                Timber.d("onRestrictedSessionChanged: major update detected; requesting soft-reboot")
                requestAudioRecordRecreation()
            }
            else {
                Timber.d("onRestrictedSessionChanged: minor update detected")
            }
        }
    }

    /**
     * After each poll, on the main thread: names the playing apps that block
     * audio capture in the status notification and gives each a notice of its
     * own once per start. Only screen capture is affected; the Shizuku method
     * reaches those apps. Uses what the poll already read, nothing more.
     */
    private fun checkCaptureBlocks(dump: ISessionInfoDump?) {
        if (isServiceDisposing) return
        dump ?: return

        val result = captureBlockNotice.update(
            screenCapture = !shizukuCapture && mediaProjection != null,
            sessions = CaptureBlockNotice.playingSessions(dump),
            policies = sessionManager.sessionPolicyDatabase.entries(),
            skipped = ::isLeftOut,
            dismissed = { CaptureBlockedReceiver.dismissed(this, preferences) },
        )

        if (result.fresh.isNotEmpty()) {
            val hint = CaptureBlockNotice.shizukuHint(
                isRootless(),
                Build.VERSION.SDK_INT,
                settingOn = preferences.get<Boolean>(R.string.key_capture_shizuku)
            )
            val locales = resources.configuration.locales.toLanguageTags()
            result.fresh.forEach {
                // Not excluded and taken in: the app gives silence and stays muted
                val muted = CaptureBlockNotice.isMuted(excludeRestrictedSessions, it, notificationSessions.asIterable())
                Timber.i("${it.packageName} is playing but blocks audio capture; it cannot be processed with screen capture (muted=$muted)")
                ServiceNotificationHelper.pushCaptureBlockedNotification(this, it.packageName, hint, muted)
                captureBlockNotice.posted(it.packageName, CaptureBlockNotice.Posted(hint, muted, locales))
            }
        }

        showBlocked(result.blocked, result.playing)
    }

    private fun showBlocked(all: List<CaptureBlockNotice.App>, named: List<CaptureBlockNotice.App>) {
        if (all != notificationBlocked || named != notificationBlockedNamed) {
            notificationBlocked = all
            notificationBlockedNamed = named
            scheduleStatusNotification()
        }
    }

    /** Whether the app list keeps [uid] out of processing, or it is one of the apps never processed. */
    private fun isLeftOut(uid: Int, packageName: String): Boolean {
        val listed = blockedApps.value?.map { it.uid }
            ?: (if (::storedBlockList.isInitialized) storedBlockList.now() else null)
            ?: emptyList()
        return CaptureBlockNotice.isLeftOut(
            allowlistMode,
            listed,
            sessionManager.sessionDatabase::isIgnoredPackage,
            uid,
            packageName
        )
    }

    private fun loadFromPreferences(key: String?){
        when (key) {
            getString(R.string.key_powersave_suspend) -> {
                suspendOnIdle = preferences.get<Boolean>(R.string.key_powersave_suspend)
                idleGate.poke()
                Timber.d("Suspend on idle set to $suspendOnIdle")
            }
            getString(R.string.key_session_exclude_restricted) -> {
                excludeRestrictedSessions = preferences.get<Boolean>(R.string.key_session_exclude_restricted)
                Timber.d("Exclude restricted set to $excludeRestrictedSessions")

                // Shizuku capture reaches those apps anyway, nothing to rebuild
                if (!shizukuCapture)
                    requestAudioRecordRecreation()
            }
            getString(R.string.key_capture_blocked_dismissed) -> {
                // A notice turned off for good: the status text stops naming
                // the app right away, not only at the next poll, which may be
                // a long time off without continuous polling. A cleared list
                // asks for a poll, which names the apps again. They stay out
                // of the "Active apps" line either way.
                val turnedOff = CaptureBlockedReceiver.dismissed(this, preferences)
                showBlocked(notificationBlocked, notificationBlockedNamed.filter { it.packageName !in turnedOff })
                if (turnedOff.isEmpty() && !isServiceDisposing)
                    sessionManager.pollOnce(false)
            }
            getString(R.string.key_blocklist_allowlist_mode) -> {
                allowlistMode = preferences.get<Boolean>(R.string.key_blocklist_allowlist_mode)
                Timber.d("App list allowlist mode set to $allowlistMode")

                // Android bakes the matching rules into the AudioRecord when it
                // is built, so flipping this changes nothing until it is rebuilt.
                requestAudioRecordRecreation()
            }
            getString(R.string.key_output_legacy_unknown_type) -> {
                val legacy = preferences.get<Boolean>(R.string.key_output_legacy_unknown_type)
                if (legacy == legacyUnknownTrackType)
                    return
                legacyUnknownTrackType = legacy
                Timber.d("Legacy unknown output type set to $legacyUnknownTrackType")

                // The usage is fixed when the output track is built, and the
                // in-place rebuild only replaces the recorder, so the whole
                // pipeline has to restart for the change to be heard.
                if (isRunning)
                    restartRecording()
            }
        }
    }

    // Request recreation of the AudioRecord object to update AudioPlaybackRecordingConfiguration
    fun requestAudioRecordRecreation() {
        if(isProcessorDisposing || isServiceDisposing) {
            Timber.e("recreateAudioRecorder: service or processor already disposing")
            return
        }

        requestRecreate()
    }

    private fun requestRecreate() {
        recreateRecorderRequested = true
        idleGate.poke()
    }

    /**
     * Where the capture thread gets its audio from. Screen capture reads an
     * AudioRecord in this process; Shizuku capture reads the pipe from the
     * helper. The processing loop around it is the same for both.
     */
    private interface CaptureSource {
        /**
         * The Shizuku helper takes the route down when the pipe stays full
         * (that is how it notices a frozen app), and the route carries all the
         * audio of the matched apps, so that source is never paused.
         */
        val keepsReadingWhileIdle: Boolean
        /** Fills [buffer]; returns how many samples hold audio, or a negative error from AudioRecord. */
        fun read(buffer: FloatArray, pipe: PipelineIo): Int
        fun read(buffer: ShortArray, pipe: PipelineIo): Int
        fun pause()
        fun resume(pipe: PipelineIo)
        fun release()
    }

    private class PlaybackCaptureSource(private val recorder: AudioRecord) : CaptureSource {
        override val keepsReadingWhileIdle = false
        override fun read(buffer: FloatArray, pipe: PipelineIo) = pipe.read(recorder, buffer)
        override fun read(buffer: ShortArray, pipe: PipelineIo) = pipe.read(recorder, buffer)
        override fun pause() {
            if(recorder.state == AudioRecord.STATE_INITIALIZED &&
                recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                recorder.stop()
        }
        override fun resume(pipe: PipelineIo) {
            if(recorder.recordingState == AudioRecord.RECORDSTATE_STOPPED)
                pipe.startCapture(recorder)
        }
        override fun release() {
            if(recorder.state != AudioRecord.STATE_UNINITIALIZED)
                recorder.stop()
            recorder.release()
        }
    }

    private class ShizukuPipeSource(pipe: ParcelFileDescriptor, minBacklogFrames: Int, private val chunkFrames: Int) : CaptureSource {
        private val reader = PcmPipeReader(
            ParcelFileDescriptor.AutoCloseInputStream(pipe),
            minBacklogFrames = minBacklogFrames,
            chunkFrames = chunkFrames
        )
        override val keepsReadingWhileIdle = true
        private var loggedSkips = 0
        private var lastLogMs = 0L

        // The reader skips ahead on its own when too much is waiting (it sees the
        // pipe's fill level exactly), so the pipe never gets the timing-based
        // resync that screen capture does. Low latency is only told about a skip.
        override fun read(buffer: FloatArray, pipe: PipelineIo): Int {
            val before = reader.skippedFrames
            val n = reader.read(buffer)
            pipe.readFromPipe(this, buffer.size / 2, reader.skippedFrames - before, reader.backlogFrames, chunkFrames)
            logSkips()
            return n
        }
        override fun read(buffer: ShortArray, pipe: PipelineIo): Int {
            val before = reader.skippedFrames
            val n = reader.read(buffer)
            pipe.readFromPipe(this, buffer.size / 2, reader.skippedFrames - before, reader.backlogFrames, chunkFrames)
            logSkips()
            return n
        }
        override fun pause() {}
        override fun resume(pipe: PipelineIo) {}
        override fun release() = reader.close()

        /** At most one line every 10 s, however often the reader had to catch up. */
        private fun logSkips() {
            val count = reader.skipCount
            if (count == loggedSkips) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastLogMs < SKIP_LOG_INTERVAL_MS) return
            lastLogMs = now
            Timber.w("Shizuku capture fell behind: caught up ${count - loggedSkips} time(s), " +
                    "${reader.skippedFrames} frames dropped in total")
            loggedSkips = count
        }
    }

    // Start recording thread
    @SuppressLint("BinaryOperationInTimber")
    private fun startRecording() {
        // Sanity check. Shizuku capture records in the helper, as the shell
        // user, so it does not need this app's own record permission.
        if (!shizukuCapture && !hasRecordPermission()) {
            Timber.e("Record audio permission missing. Can't record")
            stopSelf()
            return
        }

        // Load preferences
        val encoding = AudioEncoding.fromInt(
            preferences.get<String>(R.string.key_audioformat_encoding).toIntOrNull() ?: 1
        )
        val configuredBufferSize = preferences.get<Float>(R.string.key_audioformat_buffersize).toInt()
        val encodingFormat = when (encoding) {
            AudioEncoding.PcmShort -> AudioFormat.ENCODING_PCM_16BIT
            else -> AudioFormat.ENCODING_PCM_FLOAT
        }
        val sampleRate = processingSampleRate()

        // Low latency swaps the one big block for small reads and a small output queue.
        val plan = if (preferences.get<Boolean>(R.string.key_audioformat_low_latency))
            LowLatencyPlan.create(
                determineBufferSize(),
                PipelineIo.captureMinFrames(sampleRate, encodingFormat),
                configuredBufferSize / 2
            )
        else null
        val bufferSize = if (plan != null) plan.blockFrames * 2 else configuredBufferSize
        val bytesPerSample = if (encoding == AudioEncoding.PcmFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
        val bufferSizeBytes = bufferSize * bytesPerSample
        val captureBytes = if (plan != null) plan.captureFrames * 2 * bytesPerSample else bufferSizeBytes
        val trackBytes = if (plan != null) plan.trackCapacityFrames * 2 * bytesPerSample else bufferSizeBytes
        // How much old audio the Shizuku pipe reader leaves alone before it skips ahead. With low
        // latency that is the size the screen capture buffer has, so both sources keep about the
        // same amount of old audio; otherwise the reader's usual allowance for submix bursts.
        val pipeBacklogFrames = plan?.captureFrames ?: (sampleRate * SHIZUKU_MIN_BACKLOG_MS / 1000)

        Timber.i("Sample rate: $sampleRate; Encoding: ${encoding.name}; " +
                "Buffer size: $bufferSize; Buffer size (bytes): $bufferSizeBytes ; " +
                "HAL buffer size (bytes): ${determineBufferSize()}; " +
                "Capture: ${if (shizukuCapture) "Shizuku" else "screen capture"}; Low latency plan: $plan")
        recording.onPipelineStarting(sampleRate)
        pipelineGeneration += 1
        val generation = pipelineGeneration

        // Create recorder and track. The Shizuku source is opened on the
        // capture thread instead: it is a binder call into the helper and
        // has no business on the main thread.
        var initialSource: CaptureSource? = null
        val track: AudioTrack
        try {
            if (!shizukuCapture)
                initialSource = PlaybackCaptureSource(
                    buildCaptureWithFallback(encodingFormat, sampleRate, captureBytes, configuredBufferSize * bytesPerSample)
                )
            track = buildAudioTrack(encodingFormat, sampleRate, trackBytes, plan != null)
        }
        catch(ex: Exception) {
            Timber.e("Failed to create initial audio record/track")
            Timber.e(ex)
            try { initialSource?.release() } catch (_: Exception) {}
            if (shizukuCapture)
                onShizukuCaptureEnded(ex.message ?: ex.javaClass.simpleName)
            else
                stopSelf()
            return
        }

        // TODO Move all audio-related code to C++
        val parts = PipelineParts(track)
        parts.source = initialSource
        pipeline = PipelineThread("RootlessPipeline", { wakePipeline(parts, generation) }) { stop ->
            var source = initialSource
            try {
                // The thread reads, runs the whole effect chain and writes, and a late
                // block is a dropout, so it should not queue behind the UI, the sync
                // workers or the garbage collector. Low latency asks for the top audio
                // priority itself (PipelineIo). The normal pipeline has a whole buffer
                // of slack, so it takes the ordinary audio priority, which is plenty to
                // stay ahead of those and leaves the UI thread room on a busy device.
                if (plan == null) {
                    try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    catch (ex: Exception) { Timber.w(ex, "Could not raise the audio thread priority") }
                }
                // Setting the rate takes the engine's lock, and on a 44.1 kHz device it
                // reloads the built-in crossfeed data, so it is not done on the main
                // thread. Its broadcast also sends every setting to the engine, which
                // designs each effect once, for this rate.
                ensureEngineRate(sampleRate)
                // How long the output takes to be heard, for smooth volume.
                val outputLag = RootlessOutputLag.Probe(sampleRate, bufferSize / 2)
                // What the recording gets is exactly what goes to the track, so it is
                // handed over from inside the output step, after any trimming.
                val tap = object : PipelineIo.OutputTap {
                    override fun tap(buffer: FloatArray, offset: Int, length: Int) {
                        if (generation == pipelineGeneration) recording.tap(buffer, offset, length)
                    }
                    override fun tap(buffer: ShortArray, offset: Int, length: Int) {
                        if (generation == pipelineGeneration) recording.tap(buffer, offset, length)
                    }
                }
                val pipe = PipelineIo(sampleRate, plan, outputLag, tap)
                pipe.onThreadStart()
                pipe.trackBuilt(track)

                if (source == null) {
                    source = try {
                        openShizukuSource(encodingFormat, sampleRate, bufferSize, pipeBacklogFrames)
                    }
                    catch (ex: Exception) {
                        Timber.e(ex, "Shizuku capture could not start")
                        val reason = ex.message ?: ex.javaClass.simpleName
                        mainHandler.post { onShizukuCaptureEnded(reason) }
                        return@PipelineThread
                    }
                    parts.source = source
                    mainHandler.post {
                        if (!isServiceDisposing && shizukuCapture) {
                            shizukuCaptureStarted = true
                            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
                        }
                    }
                }

                // Rebuilding the processing pipeline must not overwrite the current
                // session-aware notification with a false "idle" state.
                scheduleStatusNotification()

                val floatBuffer = FloatArray(bufferSize)
                val floatOutBuffer = FloatArray(bufferSize)
                val shortBuffer = ShortArray(bufferSize)
                val shortOutBuffer = ShortArray(bufferSize)
                // Silence gate: session-based idle never fires while an app
                // sits paused holding its audio session, so after 20s of silent
                // input (longer than the longest reverb tail) the DSP chain
                // and output track are skipped; capture keeps running so the
                // first non-silent buffer resumes instantly and loses nothing.
                var bufferGated = false
                val bufferSecs = (bufferSize / 2.0) / sampleRate.toDouble()
                // Whether the last processed block came out silent, and how long
                // the loop has been waiting for that since the last session left.
                // Idle suspension waits for the effect tails to fade first.
                var engineQuiet = true
                var idleDrainSecs = 0.0
                val readGuard = CaptureReadGuard()

                // What to do with a read result that is not a full buffer. True when
                // there is audio to process; false when this pass has none and the
                // loop starts over (after the pause the guard asks for).
                fun hasAudio(read: Int, wanted: Int): Boolean {
                    // A read that failed because the stop woke it is not a failure
                    if (stop.requested) return false
                    when (readGuard.onRead(read, wanted)) {
                        CaptureReadGuard.Verdict.Process -> return true
                        CaptureReadGuard.Verdict.Wait -> {}
                        CaptureReadGuard.Verdict.Rebuild -> requestRecreate()
                        CaptureReadGuard.Verdict.GiveUp ->
                            throw IllegalStateException("The capture stopped delivering audio (read result $read)")
                    }
                    Timber.w("Capture read returned $read, pausing ${readGuard.pauseMs} ms")
                    Thread.sleep(readGuard.pauseMs)
                    return false
                }
                while (!stop.requested && !isProcessorDisposing) {
                    if(recreateRecorderRequested) {
                        recreateRecorderRequested = false
                        Timber.d("Recreating recorder without stopping thread...")

                        // Suspend track, release recorder
                        track.stop()
                        if (shizukuCapture) {
                            // Ask the helper to stop BEFORE closing our end of
                            // the pipe. Closed the other way round, its pump
                            // sees the reader gone while the capture is still
                            // current and reports it as lost, which stops
                            // processing on every app list change. A stop we
                            // asked for is never reported. The gap until the
                            // new route is up stays short.
                            val old = source!!
                            source = null
                            shizukuClient?.stopCapture()
                            try { old.release() } catch (_: Exception) {}
                            val fresh = openShizukuSource(encodingFormat, sampleRate, bufferSize, pipeBacklogFrames)
                            if (stop.requested || isProcessorDisposing || generation != pipelineGeneration) {
                                // A restart or stop arrived while the new route was
                                // being made, after its own stopCapture() had run.
                                // Closing our end alone would leave the route up and
                                // make the helper report it as lost. (A newer
                                // pipeline, if there is one, owns the helper now.)
                                if (generation == pipelineGeneration) shizukuClient?.stopCapture()
                                try { fresh.release() } catch (_: Exception) {}
                                return@PipelineThread
                            }
                            source = fresh
                        }
                        else {
                            source!!.release()
                            source = null

                            if (mediaProjection == null) {
                                Timber.e("Media projection handle is null, stopping service")
                                stopSelf()
                                return@PipelineThread
                            }

                            // Recreate recorder with new AudioPlaybackRecordingConfiguration
                            source = PlaybackCaptureSource(buildCaptureWithFallback(encodingFormat, sampleRate, captureBytes, configuredBufferSize * bytesPerSample))
                        }
                        Timber.d("Recorder recreated")
                    }
                    val src = source!!
                    parts.source = src

                    // Suspend core while idle. Not with the Shizuku capture: there
                    // every matched app is already routed here and nothing else
                    // plays it, so "no known session" (a player the session list
                    // has not caught up with, or one it ignores) would swallow
                    // real audio. The silence gate below saves the work instead.
                    val idleSkip = isProcessorIdle && SilenceGate.maySkipSilence(suspendOnIdle, RecordingState.isActive) && !src.keepsReadingWhileIdle
                    if (!idleSkip) idleDrainSecs = 0.0
                    // Not before the effect tails have faded: a reverb or echo cut off
                    // here stays frozen inside the effects and plays over the start of
                    // whatever comes next. Until then the loop runs on, processing the
                    // silence the capture still delivers.
                    if (idleSkip && SilenceGate.maySuspendIdle(engineQuiet, idleDrainSecs))
                    {
                        idleDrainSecs = 0.0
                        if(track.state == AudioTrack.STATE_INITIALIZED &&
                            track.playState != AudioTrack.PLAYSTATE_STOPPED)
                            track.stop()

                        src.pause()
                        // Asleep until a session appears, a rebuild is asked for or the
                        // thread is told to stop (an interrupt ends the wait too)
                        try {
                            idleGate.awaitWhile {
                                isProcessorIdle && SilenceGate.maySkipSilence(suspendOnIdle, RecordingState.isActive) &&
                                        !recreateRecorderRequested &&
                                        !stop.requested && !isProcessorDisposing
                            }
                        }
                        catch(e: InterruptedException) {
                            break
                        }
                        continue
                    }

                    // Resume recorder if suspended
                    src.resume(pipe)
                    // Resume track if suspended
                    // Not while the silence gate holds it stopped: that would start
                    // it again with nothing to play
                    if(SilenceGate.mayStartTrack(bufferGated, track.playState == AudioTrack.PLAYSTATE_PLAYING)) {
                        pipe.playTrack(track)
                    }

                    // Choose encoding and process data
                    if(encoding == AudioEncoding.PcmShort) {
                        if (!hasAudio(src.read(shortBuffer, pipe), shortBuffer.size)) continue
                        // A short read only fills part of the buffer; the rest must not
                        // replay what the block before left there
                        shortBuffer.fill(0, readGuard.validSamples, shortBuffer.size)
                        var silent = SilenceGate.maySkipSilence(suspendOnIdle, RecordingState.isActive)
                        if (silent) {
                            for (v in shortBuffer) if (v.toInt() != 0) { silent = false; break }
                        }
                        if (silenceGate.update(silent, bufferSecs)) {
                            if (!bufferGated) { bufferGated = true; track.stop() }
                            // 20 s of processed silence: any tail has long faded
                            engineQuiet = true
                        } else {
                            if (bufferGated) { bufferGated = false; pipe.playTrack(track) }
                            engine.processInt16(shortBuffer, shortOutBuffer)
                            engineQuiet = SilenceGate.isQuiet(shortOutBuffer)
                            if (idleSkip) idleDrainSecs += bufferSecs
                            pipe.write(track, shortOutBuffer)
                        }
                    }
                    else {
                        if (!hasAudio(src.read(floatBuffer, pipe), floatBuffer.size)) continue
                        floatBuffer.fill(0f, readGuard.validSamples, floatBuffer.size)
                        var silent = SilenceGate.maySkipSilence(suspendOnIdle, RecordingState.isActive)
                        if (silent) {
                            for (v in floatBuffer) if (v > 1e-7f || v < -1e-7f) { silent = false; break }
                        }
                        if (silenceGate.update(silent, bufferSecs)) {
                            if (!bufferGated) { bufferGated = true; track.stop() }
                            // 20 s of processed silence: any tail has long faded
                            engineQuiet = true
                        } else {
                            if (bufferGated) { bufferGated = false; pipe.playTrack(track) }
                            engine.processFloat(floatBuffer, floatOutBuffer)
                            engineQuiet = SilenceGate.isQuiet(floatOutBuffer)
                            if (idleSkip) idleDrainSecs += bufferSecs
                            pipe.write(track, floatOutBuffer)
                        }
                    }
                }
            } catch (e: IOException) {
                Timber.w(e)
                // A closed pipe while nobody asked us to stop means the helper
                // or Shizuku went away. Screen capture ignores a closed source.
                if (shizukuCapture && !stop.requested && !isProcessorDisposing && !isServiceDisposing)
                    mainHandler.post { onShizukuCaptureEnded(getString(R.string.capture_shizuku_reason_pipe_closed)) }
            } catch (e: Exception) {
                if (stop.requested) {
                    // A blocked call that the stop woke can fail on its way out
                    Timber.d(e, "Pipeline thread ended by the stop")
                }
                else {
                    Timber.e("Exception in recorderThread raised")
                    Timber.e(e)
                    if (shizukuCapture) {
                        val reason = e.message ?: e.javaClass.simpleName
                        mainHandler.post { onShizukuCaptureEnded(reason) }
                    }
                    else
                        stopSelf()
                }
            } finally {
                // Clean up recorder and track. The route this thread owns goes
                // first, unless a newer pipeline has already taken the helper:
                // stopping then would drop its route instead.
                if (shizukuCapture && generation == pipelineGeneration)
                    shizukuClient?.stopCapture()
                try { source?.release() } catch (e: Exception) { Timber.w(e) }
                if(track.state != AudioTrack.STATE_UNINITIALIZED) {
                    track.stop()
                }
                track.release()
                LatencyReport.clear()
            }
        }
        pipeline!!.start()
    }

    /** What a pipeline thread is blocked in, so that the stop can wake it. */
    private class PipelineParts(val track: AudioTrack) {
        @Volatile
        var source: CaptureSource? = null
        /** Wake-ups so far; only touched by the thread that watches the pipeline. */
        var wakes = 0
    }

    /**
     * Makes whatever the pipeline thread is blocked in return: the Shizuku pipe
     * (closed from the helper's side), the recorder, the track. Called again
     * every few hundred milliseconds until the thread has gone, so a thread
     * that went back into a call between two checks is woken again. Each step
     * fails quietly: one of them not being blocked is the normal case.
     *
     * If that has not been enough for a couple of seconds, the recorder and
     * the track are released from here; a call blocked in one returns when it
     * is released, and the thread frees them again on its way out harmlessly.
     */
    private fun wakePipeline(parts: PipelineParts, generation: Int) {
        if (++parts.wakes > FORCE_RELEASE_AFTER_WAKES) {
            try { parts.source?.release() } catch (_: Exception) {}
            try { parts.track.release() } catch (_: Exception) {}
        }
        if (shizukuCapture && generation == pipelineGeneration) {
            try { shizukuClient?.stopCapture() } catch (_: Exception) {}
        }
        try { parts.source?.pause() } catch (_: Exception) {}
        try {
            val track = parts.track
            if (track.state == AudioTrack.STATE_INITIALIZED && track.playState != AudioTrack.PLAYSTATE_STOPPED)
                track.stop()
        } catch (_: Exception) {}
    }

    /**
     * Ends processing for good (the service is going away) and returns the
     * threads that may still be inside the engine. Does not wait for them.
     */
    private fun stopRecording(): List<PipelineThread> {
        isProcessorDisposing = true
        idleGate.poke()
        val leaving = listOfNotNull(pipeline, retiring)
        pipeline = null
        retiring = null
        restartPending = false
        leaving.forEach { it.stop() }
        return leaving
    }

    /**
     * Closes the engine now (its state is published as closed right away, so a
     * service that starts next is not overwritten later) and has it freed once
     * no pipeline thread is inside it. A thread still in a long native call (an
     * impulse response load holds the engine's lock) would otherwise run into
     * freed memory. Normally the threads are gone within a few milliseconds.
     */
    private fun closeEngineAfter(leaving: List<PipelineThread>) {
        engine.close {
            if (leaving.any { !it.hasExited })
                Timber.w("A pipeline thread is still running, the engine is freed when it has left")
            leaving.forEach { while (!it.awaitExit(1000)) { /* keep waiting */ } }
            // The early rate thread is inside the engine too while it sets the rate
            engineRateThread?.let { t ->
                while (t.isAlive) {
                    try { t.join(1000) } catch (_: InterruptedException) { /* keep waiting */ }
                }
            }
        }
    }

    // Hard restart recording thread
    fun restartRecording() {
        if(isProcessorDisposing || isServiceDisposing) {
            Timber.e("restartRecording: service or processor already disposing")
            return
        }

        val old = pipeline
        if (old == null) {
            // The Shizuku helper is still connecting, or the previous restart
            // has not got to its start yet. Either way no pipeline exists now,
            // and the start that is pending reads the preferences when it
            // runs, so it picks up whatever this restart was for.
            Timber.d("restartRecording: no capture thread yet, the pending start will use the new settings")
            return
        }

        // The next pipeline starts only after this one has really left. The old
        // thread can sit in a blocking read or write for a good while (or wait
        // for the engine behind a long impulse response load), and two threads
        // in one engine corrupt the audio and its state. Waiting here, on the
        // main thread, would freeze the app instead, so the start is posted
        // from the thread that watches the old one.
        pipeline = null
        retiring = old
        restartPending = true
        old.stop {
            mainHandler.post {
                if (retiring === old) retiring = null
                restartPending = false
                if (isProcessorDisposing || isServiceDisposing) return@post
                recreateRecorderRequested = false
                startRecording()
            }
        }
    }

    /**
     * Starts the Shizuku capture: bring up the helper, then the capture
     * thread, which asks the helper for the audio. Every way this can fail
     * ends in [onShizukuCaptureEnded].
     */
    private fun startShizukuCapture() {
        shizukuCapture = true
        shizukuCaptureActive = true
        shizukuCaptureStarted = false
        shizukuEndHandled = false
        // The audio is moved into the route, not copied: no mute effects
        sessionManager.sessionDatabase.attachMuteEffects = false

        if (Build.VERSION.SDK_INT < ShizukuCapturePolicy.MIN_SDK) {
            onShizukuCaptureEnded(ShizukuCapture.describe(this, ShizukuCapturePolicy.State.AndroidTooOld))
            return
        }

        val client = ShizukuCaptureClient(this) { reason ->
            mainHandler.post { onShizukuCaptureEnded(reason) }
        }
        shizukuClient = client

        // The settings are sent when the engine gets its rate. Starting that now
        // lets it run while Shizuku and the helper are being brought up (a second
        // or more), so the engine is configured when the first block arrives.
        // Off the main thread: it takes the engine's lock.
        val rate = processingSampleRate()
        engineRateThread = Thread({
            if (!isServiceDisposing) {
                try { ensureEngineRate(rate) }
                catch (ex: Exception) { Timber.w(ex, "Could not set the engine's sample rate early") }
            }
        }, "RootlessEngineRate").also { it.start() }

        // After a restart of this process (redelivered start) Shizuku may not
        // have handed over its binder yet
        ShizukuCapture.awaitBinder(SHIZUKU_BINDER_WAIT_MS) {
            if (isServiceDisposing || shizukuClient !== client) return@awaitBinder
            client.connect(SHIZUKU_CONNECT_TIMEOUT_MS) { error ->
                if (isServiceDisposing || shizukuClient !== client) return@connect
                if (error != null)
                    onShizukuCaptureEnded(error.message ?: error.javaClass.simpleName)
                else
                    startRecording()
            }
        }
    }

    /**
     * Tells the session list which apps to leave out or to take, and has it
     * looked at again. The list is touched on the main thread only (the polling
     * and the callbacks that rebuild the notification run there), so a rebuild
     * on the capture thread hands this over instead of doing it itself.
     */
    private fun applySessionFilter(allowed: Array<Int>?, excluded: Array<Int>) {
        val apply = Runnable {
            if (isServiceDisposing) return@Runnable
            sessionManager.sessionDatabase.setAllowedUids(allowed)
            sessionManager.sessionDatabase.setExcludedUids(excluded)
            sessionManager.pollOnce(false)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run() else mainHandler.post(apply)
    }

    /** Runs on the capture thread. Throws with a readable message on failure. */
    @RequiresApi(ShizukuCapturePolicy.MIN_SDK)
    private fun openShizukuSource(encodingFormat: Int, sampleRate: Int, bufferSize: Int, backlogFrames: Int): CaptureSource {
        val client = shizukuClient ?: throw IllegalStateException("Shizuku capture is not connected")
        val listed = blockedUids()
        val uids = ShizukuCapturePolicy.mixUids(allowlistMode, listed, Process.myUid())

        // Same bookkeeping as the screen capture path, for the notification
        // and idle detection. Apps that block screen capture are not left
        // out here: this method reaches them.
        if (uids.match.isNotEmpty())
            applySessionFilter(uids.match.toTypedArray(), arrayOf())
        else
            applySessionFilter(null, uids.exclude.toTypedArray())
        Timber.d("openShizukuSource: $uids")

        // About half a processing block per pipe write keeps the pipe busy
        // without waking the helper too often
        val readFrames = (bufferSize / 4).coerceIn(256, 4096)
        val request = ShizukuCaptureUserService.Request(
            sampleRate = sampleRate,
            encoding = encodingFormat,
            readFrames = readFrames,
            stallTimeoutMs = SHIZUKU_STALL_TIMEOUT_MS,
            usages = ShizukuCaptureUserService.Request.DEFAULT_USAGES,
        )
        // Bursts of up to a submix period (about 1024 frames) are normal; only
        // a backlog of well over that is a delay worth skipping
        return ShizukuPipeSource(client.start(request, uids), backlogFrames, readFrames)
    }

    /** Drops the route and removes the helper. Safe to call more than once. */
    private fun releaseShizukuClient() {
        val client = shizukuClient ?: return
        shizukuClient = null
        try { client.release() }
        catch (ex: Exception) { Timber.e(ex, "Failed to release the Shizuku capture") }
    }

    /**
     * The Shizuku capture failed to start or ended without being asked to.
     * Main thread only. The route is dropped first so audio goes back to
     * the speaker, then the service stops.
     *
     * Whoever started us (the launcher activity, the main screen) hears about
     * it through [Constants.ACTION_SHIZUKU_CAPTURE_FAILED] and switches to
     * screen capture if that is allowed. If nobody is listening, or it was
     * already running, a notification offers to turn processing back on.
     */
    private fun onShizukuCaptureEnded(reason: String) {
        if (isServiceDisposing || !shizukuCapture || shizukuEndHandled) return
        shizukuEndHandled = true
        val duringStartup = !shizukuCaptureStarted
        Timber.w("Shizuku capture ended (during startup: $duringStartup): $reason")

        isProcessorDisposing = true
        idleGate.poke()
        releaseShizukuClient()

        try {
            val heard = LocalBroadcastManager.getInstance(this).sendBroadcast(
                Intent(Constants.ACTION_SHIZUKU_CAPTURE_FAILED)
                    .putExtra(Constants.EXTRA_SHIZUKU_FAILURE_REASON, reason)
                    .putExtra(Constants.EXTRA_SHIZUKU_FAILURE_DURING_STARTUP, duringStartup)
            )
            val action = ShizukuCapturePolicy.lossAction(duringStartup, ShizukuCapture.fallbackAllowed())
            if (action == ShizukuCapturePolicy.LossAction.StopAndNotify || !heard || !shizukuStartHasWaiter)
                ServiceNotificationHelper.pushShizukuCaptureLostNotification(this, reason)
        }
        finally {
            // Last, so the failure reaches the screens before the stopped
            // broadcast that onDestroy sends
            stopSelf()
        }
    }

    private fun buildAudioTrack(encoding: Int, sampleRate: Int, bufferSizeBytes: Int, lowLatency: Boolean): AudioTrack {
        // Media, not unknown, so Android Auto and other features that forward
        // media audio elsewhere pick this track up too. See ProcessedTrackUsage.
        // No preferred device is set on purpose: naming a device would stop
        // those features from taking the track.
        val usage = ProcessedTrackUsage.usage(legacyUnknownTrackType)
        Timber.d("Output track usage: $usage")
        val attributesBuilder = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
            .setFlags(0)

        // Still keeps screen recorders, and our own capture, away from the
        // processed audio, whatever usage the track has.
        sdkAbove(Build.VERSION_CODES.Q) {
            attributesBuilder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        }

        if (ProcessedTrackUsage.optOutOfSpatializer(Build.VERSION.SDK_INT, usage)) {
            sdkAbove(Build.VERSION_CODES.S_V2) {
                attributesBuilder.setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
            }
        }

        val format = AudioFormat.Builder()
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .build()

        val frameSizeInBytes: Int = if (encoding == AudioFormat.ENCODING_PCM_16BIT) {
            2 /* channels */ * 2 /* bytes */
        } else {
            2 /* channels */ * 4 /* bytes */
        }

        val bufferSize = if (((bufferSizeBytes % frameSizeInBytes) != 0 || bufferSizeBytes < 1)) {
            Timber.e("Invalid audio buffer size $bufferSizeBytes")
            128 * (bufferSizeBytes / 128)
        }
        else bufferSizeBytes

        Timber.d("Using buffer size $bufferSize")

        return AudioTrack.Builder()
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setAudioAttributes(attributesBuilder.build())
            .setBufferSizeInBytes(bufferSize)
            .apply { if (lowLatency) setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) }
            .build()
    }

    // The small low latency capture buffer is a request; fall back to the old size if Android refuses it.
    private fun buildCaptureWithFallback(encoding: Int, sampleRate: Int, bytes: Int, fallbackBytes: Int): AudioRecord {
        try {
            return buildAudioRecord(encoding, sampleRate, bytes)
        }
        catch (ex: Exception) {
            if (bytes == fallbackBytes) throw ex
            Timber.w(ex, "Capture buffer of $bytes bytes refused, using $fallbackBytes")
        }
        return buildAudioRecord(encoding, sampleRate, fallbackBytes)
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioRecord {
        if (!hasRecordPermission()) {
            Timber.e("buildAudioRecord: RECORD_AUDIO not granted")
            throw RuntimeException("RECORD_AUDIO not granted")
        }

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val configBuilder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

        // Read the app list the other way round when asked to: capture only the
        // apps on it rather than everything except them. Android will not let
        // us do both at once, so this is one branch or the other, never a mix.
        //
        // An empty list in this mode is treated as "not configured yet" rather
        // than "capture nothing": someone who has just turned the mode on and
        // picked no apps would otherwise get silence and reasonably conclude
        // the app was broken.
        // Android refuses a configuration that both matches and excludes uids,
        // so in this mode there is no exclusion list to put anything on and
        // everything that has to be kept out has to be filtered out of the
        // allowlist itself instead.
        //
        // That matters most for apps that forbid being recorded. Capturing one
        // does not fail, it returns silence, and because this effect re-routes
        // the audio the user hears nothing at all rather than hearing it
        // unprocessed. The ordinary path excludes those automatically, so this
        // one filters them out of the allowlist.
        //
        // Our own uid goes the same way: there is no exclusion to hide behind
        // here, and capturing ourselves is a loop.
        val restricted = if (excludeRestrictedSessions)
            sessionManager.sessionPolicyDatabase.getRestrictedUids().toSet()
        else emptySet()
        val requested = if (allowlistMode) blockedUids() else emptyList()
        val allowed = requested.filter { it != Process.myUid() && !restricted.contains(it) }
        if (allowlistMode && requested.size != allowed.size)
            Timber.w("buildAudioRecord: ${requested.size - allowed.size} allowlisted app(s) " +
                    "cannot be captured and were skipped; processing them would silence them")
        if (allowed.isNotEmpty()) {
            allowed.forEach { configBuilder.addMatchingUid(it) }
            applySessionFilter(allowed.toTypedArray(), arrayOf())
            Timber.d("buildAudioRecord: Allowed UIDs only: ${allowed.joinToString("; ")}")
        }
        else {
            val excluded = (if(excludeRestrictedSessions)
                sessionManager.sessionPolicyDatabase.getRestrictedUids().toList()
            else {
                sessionManager.pollOnce(false)
                emptyList()
            }).toMutableList()

            if (!allowlistMode)
                excluded += blockedUids()
            excluded += Process.myUid()

            excluded.forEach { configBuilder.excludeUid(it) }
            applySessionFilter(null, excluded.toTypedArray())

            Timber.d("buildAudioRecord: Excluded UIDs: ${excluded.joinToString("; ")}")
        }

        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSizeBytes)
            .setAudioPlaybackCaptureConfig(configBuilder.build())
            .build()
    }

    /** The rate the pipeline runs at: the device's output rate, within what the engine supports. */
    private fun processingSampleRate() = clamp(determineSamplingRate(), 44100, 48000)

    /**
     * Gives the engine its sample rate if it does not have it yet. Setting it
     * sends every setting to the engine, so it is done once: the Shizuku path
     * starts it early on a background thread and the pipeline thread, which
     * calls this too, then finds it done (or waits for it to finish).
     */
    private fun ensureEngineRate(rate: Int) {
        synchronized(engineRateLock) {
            if (engineClosed) return
            if (engine.sampleRate.toInt() == rate) return
            Timber.d("Sampling rate changed to ${rate}Hz")
            engine.sampleRate = rate.toFloat()
        }
    }

    // Determine HAL sampling rate
    private fun determineSamplingRate(): Int {
        val sampleRateStr: String? = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        val srate = sampleRateStr?.let { str -> Integer.parseInt(str).takeUnless { it == 0 } } ?: 48000
        Timber.i("Real HAL sampling rate is $srate")
        return srate
    }

    // Determine HAL buffer size
    private fun determineBufferSize(): Int {
        val framesPerBuffer: String? = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
        return framesPerBuffer?.let { str -> Integer.parseInt(str).takeUnless { it == 0 } } ?: 256
    }

    companion object {
        const val SESSION_LOSS_MAX_RETRIES = 1

        const val ACTION_START = BuildConfig.APPLICATION_ID + ".rootless.service.START"
        const val ACTION_STOP = BuildConfig.APPLICATION_ID + ".rootless.service.STOP"
        const val EXTRA_MEDIA_PROJECTION_DATA = "mediaProjectionData"
        const val EXTRA_APP_UID = "uid"
        const val EXTRA_APP_COMPAT_INTERNAL_CALL = "appCompatInternalCall"
        /** Start with the Shizuku capture method instead of screen capture. */
        const val EXTRA_SHIZUKU_CAPTURE = "shizukuCapture"

        private const val SHIZUKU_BINDER_WAIT_MS = 2000L
        /**
         * Longest wait for the stored app list before the first recorder is built.
         * The screen capture one is built on the main thread. The read is a tiny
         * table and normally done well before this.
         */
        private const val BLOCKLIST_WAIT_MS = 500L
        private const val SHIZUKU_CONNECT_TIMEOUT_MS = 8000L
        /** How long the app may leave the pipe full before the helper drops the route. */
        private const val SHIZUKU_STALL_TIMEOUT_MS = 1500L
        private const val SKIP_LOG_INTERVAL_MS = 10_000L
        /** Quiet time after the last session change before the status notification is rebuilt. */
        private const val STATUS_NOTIFICATION_DELAY_MS = 200L
        /** Wake-ups (a quarter of a second apart) before the recorder and track are released from outside. */
        private const val FORCE_RELEASE_AFTER_WAKES = 8
        /** Backlog the pipe reader leaves alone, in milliseconds of audio. */
        private const val SHIZUKU_MIN_BACKLOG_MS = 120

        /** True while this service runs (or is starting) a Shizuku capture. For the notification. */
        @Volatile
        var shizukuCaptureActive = false
            private set

        fun start(context: Context, data: Intent?) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStartIntent(context, data))
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }

        /** Start with Shizuku capture. Only after ShizukuCapture said Ready. */
        fun startShizuku(context: Context) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStartIntent(context, null).apply {
                    putExtra(EXTRA_SHIZUKU_CAPTURE, true)
                })
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }

        fun stop(context: Context) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStopIntent(context))
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }
    }
}
