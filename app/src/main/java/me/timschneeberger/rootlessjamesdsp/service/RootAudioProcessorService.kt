package me.timschneeberger.rootlessjamesdsp.service

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.getSystemService
import androidx.lifecycle.Observer
import androidx.lifecycle.asLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspRemoteEngine
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.model.root.RemoteEffectSession
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistRepository
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp
import me.timschneeberger.rootlessjamesdsp.session.root.OnRootSessionChangeListener
import me.timschneeberger.rootlessjamesdsp.session.root.RootSessionDumpManager
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications
import me.timschneeberger.rootlessjamesdsp.utils.notifications.ServiceNotificationHelper
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import org.koin.android.ext.android.inject
import org.koin.core.component.KoinComponent
import timber.log.Timber

class RootAudioProcessorService : BaseAudioProcessorService(), KoinComponent,
    SharedPreferences.OnSharedPreferenceChangeListener, OnRootSessionChangeListener {

    // System services
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager

    private val audioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            checkEngines()
            // A player that keeps going through an audio server restart is
            // restored by Android without any playback change, so while any
            // player exists (Android lists paused ones too) the engines are
            // also checked on a timer.
            playersPresent = !configs.isNullOrEmpty()
            mainHandler.removeCallbacks(engineWatchdog)
            if (playersPresent && !isServiceDisposing)
                mainHandler.postDelayed(engineWatchdog, ENGINE_WATCHDOG_MS)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var playersPresent = false
    private val engineWatchdog = object : Runnable {
        override fun run() {
            if (isServiceDisposing || !playersPresent) return
            checkEngines()
            mainHandler.postDelayed(this, ENGINE_WATCHDOG_MS)
        }
    }

    /** Rate check, plus remaking an effect that lost its engine (see the engine). */
    private fun checkEngines() {
        app.rootSessionDatabase.sessionList.values.forEach { session ->
            (session as? RemoteEffectSession)?.effect?.reloadConvolverIfSampleRateChanged()
        }
    }

    // Termination flags
    private var isServiceDisposing = false

    // Enhanced processing
    private var sessionDumpManager: RootSessionDumpManager? = null

    // Preferences
    private val preferences: Preferences.App by inject()

    // Room databases
    private val applicationScope = CoroutineScope(SupervisorJob())
    private val blockedAppDatabase by lazy { AppBlocklistDatabase.getDatabase(this, applicationScope) }
    private val blockedAppRepository by lazy { AppBlocklistRepository(blockedAppDatabase.appBlocklistDao()) }
    private val blockedApps by lazy { blockedAppRepository.blocklist.asLiveData() }
    private val blockedAppObserver = Observer<List<BlockedApp>?> { apps ->
        if(!app.isEnhancedProcessing)
            return@Observer

        apps?.map { it.uid }?.let { uids ->
            // The same list, read either way round. In allowlist mode an empty
            // list means "not configured yet" rather than "process nothing",
            // so it falls through to the ordinary behaviour until at least one
            // app has been picked.
            val allowlist = preferences.get<Boolean>(R.string.key_blocklist_allowlist_mode) &&
                    uids.isNotEmpty()
            if (allowlist) {
                Timber.d("blockedAppObserver: Allowed UIDs only: ${uids.joinToString("; ")}")
                app.rootSessionDatabase.setExcludedUids(arrayOf())
                app.rootSessionDatabase.setAllowedUids(uids.toTypedArray())
            }
            else {
                Timber.d("blockedAppObserver: Excluded UIDs: ${uids.joinToString("; ")}")
                app.rootSessionDatabase.setAllowedUids(null)
                app.rootSessionDatabase.setExcludedUids(uids.toTypedArray())
            }
            sessionDumpManager?.pollOnce(false)
        }
    }


    // App object
    private val app
        get() = application as MainApplication

    override fun onCreate() {
        super.onCreate()

        // Register shared preferences listener
        preferences.registerOnSharedPreferenceChangeListener(this)
        app.rootSessionDatabase.registerOnSessionChangeListener(this)

        // Get reference to system services
        audioManager = getSystemService<AudioManager>()!!
        notificationManager = getSystemService<NotificationManager>()!!
        audioManager.registerAudioPlaybackCallback(
            audioPlaybackCallback,
            Handler(Looper.getMainLooper()),
        )

        // Setup database observer
        blockedApps.observeForever(blockedAppObserver)

        // Launch foreground service
        val notification = if (app.isLegacyMode)
            ServiceNotificationHelper.createServiceNotificationLegacy(this)
        else
            ServiceNotificationHelper.createServiceNotification(this, arrayOf())

        sdkAbove(Build.VERSION_CODES.Q) {
            startForeground(
                Notifications.ID_SERVICE_STATUS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        }.below {
            startForeground(
                Notifications.ID_SERVICE_STATUS,
                notification
            )
        }

        // Initialize shared preferences manually
        arrayOf(R.string.key_powered_on, R.string.key_audioformat_enhanced_processing).forEach {
            onSharedPreferenceChanged(preferences.preferences, getString(it))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Timber.d("onStartCommand")
        if (intent == null)
            return START_STICKY

        if(JamesDspRemoteEngine.isPluginInstalled() == JamesDspRemoteEngine.PluginState.Unavailable) {
            Timber.e("onStartCommand: Ignoring command because plugin is not installed")
            stopSelf()
            return START_NOT_STICKY
        }

        // Handle intent action
        when (intent.action) {
            null -> {
                Timber.wtf("onStartCommand: intent.action is null")
            }
            ACTION_START_ENHANCED_PROCESSING -> {
                if(!app.isEnhancedProcessing) {
                    Timber.e("onStartCommand: ACTION_START_ENHANCED_PROCESSING received, but isEnhancedProcessing is false")
                }
                sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                if(app.rootSessionDatabase.sessionList.isEmpty())
                    sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))

                if(!isServiceDisposing && !app.isEnhancedProcessing)
                    app.rootSessionDatabase.addSessionByIntent(intent)
            }
            AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                if(!app.isEnhancedProcessing) {
                    val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
                    MainScope().launch {
                        if (sessionId != 0)
                            delay(800)
                        app.rootSessionDatabase.removeSessionByIntent(intent)
                        if (app.rootSessionDatabase.sessionList.isEmpty()) {
                            stopSelf()
                        }
                    }
                }
            }
        }

        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceDisposing = true

        // Stop foreground service
        stopForeground(STOP_FOREGROUND_REMOVE)

        // Unregister database observer
        blockedApps.removeObserver(blockedAppObserver)
        audioManager.unregisterAudioPlaybackCallback(audioPlaybackCallback)
        mainHandler.removeCallbacks(engineWatchdog)

        // Its playback, media session and dump callbacks would otherwise outlive the service and
        // keep polling and attaching effects with nobody left to process them.
        sessionDumpManager?.destroy()
        sessionDumpManager = null

        // Notify app about service termination and unregister
        sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STOPPED))

        app.rootSessionDatabase.clearSessions()

        preferences.unregisterOnSharedPreferenceChangeListener(this)
        app.rootSessionDatabase.unregisterOnSessionChangeListener(this)

        notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            getString(R.string.key_audioformat_processing) -> { updateServiceNotification() }
            getString(R.string.key_blocklist_allowlist_mode) -> {
                // Re-run the app list through the observer so the change takes
                // effect now rather than the next time the list itself is edited.
                blockedAppObserver.onChanged(blockedApps.value)
            }
            getString(R.string.key_powered_on) -> {
                app.rootSessionDatabase.enabled = sharedPreferences?.getBoolean(key, true) ?: true
                updateServiceNotification()
            }
            getString(R.string.key_audioformat_enhanced_processing) -> {
                // If switched to enhanced processing while the service was already active...
                if(app.isEnhancedProcessing) {
                    setupEnhancedProcessing()
                }
                else {
                    sessionDumpManager?.destroy()
                    sessionDumpManager = null
                    app.rootSessionDatabase.setExcludedUids(arrayOf())
                    app.rootSessionDatabase.clearSessions()
                }
            }
        }
    }

    private fun setupEnhancedProcessing() {
        app.rootSessionDatabase.clearSessions()

        // Entering this twice must not leave the first manager registered.
        sessionDumpManager?.destroy()
        sessionDumpManager = RootSessionDumpManager(this)
        sessionDumpManager?.setOnSessionDump(app.rootSessionDatabase::update)
        sessionDumpManager?.setOnDumpMethodChanged(app.rootSessionDatabase::clearSessions)
        sessionDumpManager?.pollOnce(false)
    }

    override fun onSessionChanged(sessionList: HashMap<Int, IEffectSession>) {
        updateServiceNotification()
    }

    // A new app or system language: the status text is posted again in it.
    // Anything else leaves the text as it is and the post is skipped.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateServiceNotification()
    }

    private fun updateServiceNotification() {
        if(preferences.get<Boolean>(R.string.key_audioformat_processing))
            ServiceNotificationHelper.pushServiceNotificationLegacy(this)
        else
            ServiceNotificationHelper.pushServiceNotification(this, app.rootSessionDatabase.sessionList.values.toTypedArray())
    }

    companion object {
        const val ACTION_START_ENHANCED_PROCESSING = BuildConfig.APPLICATION_ID + ".root.service.START_ENHANCED"
        const val ACTION_STOP = BuildConfig.APPLICATION_ID + ".root.service.STOP"
        /** How often the engines are checked while players exist: one binder call each. */
        private const val ENGINE_WATCHDOG_MS = 10_000L

        fun startService(context: Context, intent: Intent) {
            Timber.d("startService: intent=$intent")

            // Prevent launch if plugin missing
            if(JamesDspRemoteEngine.isPluginInstalled() == JamesDspRemoteEngine.PluginState.Unavailable) {
                Timber.e("Service launch cancelled. Plugin not installed.")
                return
            }

            try {
                sdkAbove(Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                }.below {
                    context.startService(intent)
                }
            }
            catch (ex: Exception) {
                Timber.e("Failed to start service. Try to disable battery optimizations")
                Timber.e(ex)
            }
        }

        fun startServiceEnhanced(context: Context) {
            try {
                Intent(context, RootAudioProcessorService::class.java)
                    .apply { this.action = ACTION_START_ENHANCED_PROCESSING }
                    .run { startService(context, this) }
            }
            catch (ex: Exception) {
                Timber.e("Failed to start service. Try to disable battery optimizations")
                Timber.e(ex)
            }
        }

        fun stopService(context: Context) {
            try {
                Intent(context, RootAudioProcessorService::class.java)
                    .apply { this.action = ACTION_STOP }
                    .run { startService(context, this) }
            }
            catch(ex: Exception) {
                Timber.e(ex)
            }
        }

        fun updateLegacyMode(context: Context, enable: Boolean) {
            Timber.d("updateLegacyMode: enable=$enable")

            val action =
                if (enable) AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION
                else AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION
            Intent(context, RootAudioProcessorService::class.java)
                .apply { this.action = action }
                .apply { putExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0) }
                .run { startService(context, this) }
        }
    }
}
