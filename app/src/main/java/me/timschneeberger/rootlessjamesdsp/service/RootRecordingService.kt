package me.timschneeberger.rootlessjamesdsp.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspLocalEngine
import me.timschneeberger.rootlessjamesdsp.recording.ProcessedRecording
import me.timschneeberger.rootlessjamesdsp.recording.RecordingOutcome
import me.timschneeberger.rootlessjamesdsp.recording.RecordingState
import me.timschneeberger.rootlessjamesdsp.recording.RootCaptureFilter
import me.timschneeberger.rootlessjamesdsp.recording.RootCaptureRate
import me.timschneeberger.rootlessjamesdsp.recording.SilentCaptureWatch
import me.timschneeberger.rootlessjamesdsp.recording.StopReason
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getParcelableAs
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasRecordPermission
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Saves the processed sound to a file in the rooted app.
 *
 * With root the effect runs inside the audio server, after the mix, so a
 * screen recorder or a capture of the phone's own sound gets the sound without
 * it. This service makes the file another way: it captures what the apps play
 * before any effect touches it (the same screen capture permission the
 * rootless app uses), runs it through a copy of the engine that has the same
 * settings as the one in the audio server, and writes the result with the
 * recorder the rootless app uses. Nothing is played from here; the audio
 * server's effect still makes the sound you hear.
 *
 * The service exists only while a file is being written. Nothing of it is
 * created at any other time.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class RootRecordingService : Service() {
    private val preferences: Preferences.App by inject()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var audioManager: AudioManager
    private lateinit var projectionManager: MediaProjectionManager

    @Volatile private var projection: MediaProjection? = null
    @Volatile private var engine: JamesDspLocalEngine? = null
    @Volatile private var record: AudioRecord? = null
    @Volatile private var capture: Thread? = null
    private var recording: ProcessedRecording? = null

    @Volatile private var stopRequested = false
    /** The system ended the screen capture, so the file says that rather than a plain stop. */
    @Volatile private var captureEnded = false
    private val ended = AtomicBoolean(false)

    private val powerListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == getString(R.string.key_powered_on)) engine?.enabled = poweredOn()
    }

    // The same triggers the audio server's engine listens to, so the copy keeps the same settings
    private val settingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val e = engine ?: return
            when (intent.action) {
                Constants.ACTION_PREFERENCES_UPDATED -> e.syncWithPreferences()
                Constants.ACTION_ASSETS_INSTALLED -> e.syncWithPreferences(Constants.LIBRARY_NAMESPACES)
                Constants.ACTION_BINAURAL_SET_READY -> e.syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
                Constants.ACTION_SERVICE_RELOAD_LIVEPROG -> e.reloadLiveprog(intent.getStringExtra(Constants.EXTRA_LIVEPROG_FILE))
                Constants.ACTION_SERVICE_HARD_REBOOT_CORE, Constants.ACTION_SERVICE_SOFT_REBOOT_CORE -> {
                    e.clearCache()
                    e.syncWithPreferences()
                }
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Revoked from the system's own indicator, or the system took it back,
            // for example because another app started recording the screen
            Timber.i("Capture permission ended while recording")
            captureEnded = true
            // The file is finished and kept now; the stop at the end of the capture then has nothing to do
            recording?.stop(StopReason.CAPTURE_ENDED)
            endSession()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        audioManager = getSystemService()!!
        projectionManager = getSystemService()!!
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android wants the foreground call for every startForegroundService
        enterForeground()
        when (intent?.action) {
            ACTION_START -> startSession(intent)
            RecordingState.ACTION_NOTIFICATION_STOP -> {
                // Before the file has begun there is nothing to stop but the capture itself
                if (RecordingState.isActive) recording?.stop() else endSession()
            }
            else -> stopSelf()
        }
        // A killed capture cannot be picked up again: the permission was for one go
        return START_NOT_STICKY
    }

    private fun enterForeground() {
        val notification = buildNotification()
        try {
            startForeground(
                Notifications.ID_ROOT_RECORDING,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        }
        catch (ex: Exception) {
            Timber.e(ex, "Could not enter the foreground")
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, RootRecordingService::class.java).setAction(RecordingState.ACTION_NOTIFICATION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, Notifications.CHANNEL_SERVICE_STATUS)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentTitle(getString(R.string.notification_recording_title))
            .setContentText(getString(R.string.notification_recording_root_text))
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(R.drawable.ic_close_24dp, getString(R.string.action_stop_recording), stop)
            .build()
    }

    private fun startSession(intent: Intent) {
        if (capture != null || ended.get()) return

        if (!hasRecordPermission() || !poweredOn()) {
            toast(getString(R.string.record_needs_processing))
            endSession()
            return
        }

        val token = intent.extras?.getParcelableAs<Intent>(EXTRA_PROJECTION_DATA)
        try {
            projection = projectionManager.getMediaProjection(Activity.RESULT_OK, token ?: throw IllegalStateException("no token"))
                .also { it.registerCallback(projectionCallback, main) }
        }
        catch (ex: Exception) {
            Timber.e(ex, "Could not use the capture permission")
            toast(getString(R.string.record_failed_start))
            endSession()
            return
        }

        val file = ProcessedRecording(this, onChanged = ::onRecordingChanged, onStartFailed = ::endSession)
        recording = file
        file.attach()
        preferences.registerOnSharedPreferenceChangeListener(powerListener)
        registerLocalReceiver(settingsReceiver, IntentFilter().apply {
            addAction(Constants.ACTION_PREFERENCES_UPDATED)
            addAction(Constants.ACTION_ASSETS_INSTALLED)
            addAction(Constants.ACTION_BINAURAL_SET_READY)
            addAction(Constants.ACTION_SERVICE_RELOAD_LIVEPROG)
            addAction(Constants.ACTION_SERVICE_HARD_REBOOT_CORE)
            addAction(Constants.ACTION_SERVICE_SOFT_REBOOT_CORE)
        })

        capture = Thread({ captureLoop(file) }, "root-recording-capture").also { it.start() }
    }

    private fun poweredOn() = preferences.get<Boolean>(R.string.key_powered_on)

    /** The file ended on its own (stopped from the app, full, or the disk failed): nothing more to capture. */
    private fun onRecordingChanged() {
        if (!RecordingState.isActive) endSession()
    }

    /** Asks the capture to finish and the service to go. Safe from any thread, any number of times. */
    private fun endSession() {
        stopRequested = true
        // Wakes a read that is waiting for sound
        try { record?.stop() } catch (_: Exception) {}
        if (capture == null) leave()
    }

    private fun leave() {
        if (ended.compareAndSet(false, true))
            // A moment for the recorder to start finishing its file before the service closes it
            main.postDelayed({ stopSelf() }, LEAVE_DELAY_MS)
    }

    // The capture thread

    private fun captureLoop(file: ProcessedRecording) {
        val rate = RootCaptureRate.pick(audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull())
        var mine: JamesDspLocalEngine? = null
        var source: AudioRecord? = null
        var fileOpen = false
        var capturing = false
        var startFailed = false
        var lost = false
        try {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            catch (ex: Exception) { Timber.w(ex, "Could not raise the capture thread priority") }

            val filter = captureFilter()
            // No callbacks: the engine in the audio server already reports a bad file
            // to the screens, and a second report would show it twice.
            mine = JamesDspLocalEngine(this, null, feedsFileOnly = true)
            engine = mine
            mine.enabled = poweredOn()
            mine.sampleRate = rate.toFloat()
            mine.clearCache()
            mine.syncWithPreferences()
            awaitSettings(mine)

            var float = true
            source = try { buildRecord(rate, true, filter) }
            catch (ex: Exception) {
                Timber.w(ex, "Float capture refused, using 16 bit")
                float = false
                buildRecord(rate, false, filter)
            }
            record = source
            if (stopRequested) return
            // The file is made first and the capture begins when it is ready, so the
            // first moments of sound are not lost to the time the file takes to open.
            file.onPipelineStarting(rate)
            file.start()
            if (!awaitFile()) return
            fileOpen = true
            source.startRecording()
            capturing = true

            lost = !runCapture(file, mine, source, float, rate)
        }
        catch (ex: Exception) {
            if (stopRequested) Timber.d(ex, "Capture ended by the stop")
            else if (capturing) {
                // A rebuild that failed mid recording: the file has sound, so it is kept and says why it ended
                Timber.e(ex, "Capture failed while recording")
                lost = true
            }
            else {
                Timber.e(ex, "Capture failed")
                // An open file says so itself when it is stopped, in one message
                if (fileOpen) startFailed = true
                else main.post { toast(getString(R.string.record_failed_start)) }
            }
        }
        finally {
            // The newest recorder, which is not the first one after a rebuild
            val last = record ?: source
            record = null
            try { last?.stop() } catch (_: Exception) {}
            try { last?.release() } catch (_: Exception) {}
            engine = null
            try { mine?.close() } catch (ex: Throwable) { Timber.w(ex, "Could not close the engine") }
            // The file is closed with the recording; the capture is over either way.
            // The reason is read on the main thread, where the end of the
            // projection is reported, since that can come a moment late.
            val brokeDown = lost
            val noStart = startFailed
            main.post {
                file.stop(RecordingOutcome.captureStop(captureEnded, brokeDown, noStart))
                leave()
            }
        }
    }

    /** True once the file is open and taking sound; false if it did not open or the stop came first. */
    private fun awaitFile(): Boolean {
        val until = System.nanoTime() + FILE_WAIT_MS * 1_000_000L
        while (!RecordingState.isActive) {
            if (stopRequested || System.nanoTime() > until) {
                endSession()
                return false
            }
            Thread.sleep(10)
        }
        return true
    }

    /** The first sync sends every setting; the file should not begin before they are in. */
    private fun awaitSettings(e: JamesDspLocalEngine) {
        val until = System.nanoTime() + SETTINGS_WAIT_MS * 1_000_000L
        while (!e.syncIdle && !stopRequested && System.nanoTime() < until) Thread.sleep(10)
    }

    /** False when the capture stopped delivering sound, true when it ended because a stop was asked for. */
    private fun runCapture(
        file: ProcessedRecording, mine: JamesDspLocalEngine, source: AudioRecord,
        float: Boolean, rate: Int,
    ): Boolean {
        val block = BLOCK_FRAMES * 2
        val inFloat = if (float) FloatArray(block) else FloatArray(0)
        val outFloat = if (float) FloatArray(block) else FloatArray(0)
        val inShort = if (float) ShortArray(0) else ShortArray(block)
        val outShort = if (float) ShortArray(0) else ShortArray(block)
        val guard = CaptureReadGuard()
        val watch = SilentCaptureWatch()
        var current = source

        while (!stopRequested) {
            val read = if (float) current.read(inFloat, 0, block, AudioRecord.READ_BLOCKING)
                       else current.read(inShort, 0, block, AudioRecord.READ_BLOCKING)
            if (stopRequested) break
            when (guard.onRead(read, block)) {
                CaptureReadGuard.Verdict.Process -> {
                    // Whole stereo frames only: a short read can end mid frame
                    val valid = guard.validSamples and 1.inv()
                    if (valid <= 0) continue
                    val silent: Boolean
                    if (float) {
                        silent = SilentCaptureWatch.isSilent(inFloat, valid)
                        mine.processFloat(inFloat, outFloat, 0, valid)
                        file.tap(outFloat, 0, valid)
                    }
                    else {
                        silent = SilentCaptureWatch.isSilent(inShort, valid)
                        mine.processInt16(inShort, outShort, 0, valid)
                        file.tap(outShort, 0, valid)
                    }
                    val blockMs = valid / 2 * 1000L / rate
                    if (watch.onBlock(silent, blockMs, ::somethingPlaying))
                        main.post { toast(getString(R.string.record_root_silent_hint)) }
                }
                CaptureReadGuard.Verdict.Wait -> Thread.sleep(guard.pauseMs)
                CaptureReadGuard.Verdict.Rebuild -> {
                    Thread.sleep(guard.pauseMs)
                    try { current.release() } catch (_: Exception) {}
                    if (stopRequested) break
                    current = buildRecord(rate, float, captureFilter())
                    record = current
                    current.startRecording()
                }
                CaptureReadGuard.Verdict.GiveUp -> {
                    // The stop of the file says so, in one message with the save
                    Timber.e("The capture stopped delivering sound")
                    return false
                }
            }
        }
        return true
    }

    /** Whether any app is playing sound the capture could take, to tell a silent app from a paused one. */
    private fun somethingPlaying(): Boolean = try {
        audioManager.activePlaybackConfigurations.any {
            when (it.audioAttributes.usage) {
                AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN -> true
                else -> false
            }
        }
    }
    catch (ex: Exception) { false }

    /** The apps the audio server's effect works on, read the way its service reads them. */
    private fun captureFilter(): RootCaptureFilter.Filter {
        val app = application as MainApplication
        val enhanced = app.isEnhancedProcessing
        val listed = if (!enhanced) emptyList() else try {
            runBlocking { app.blockedAppRepository.blocklist.first() }.map { it.uid }
        }
        catch (ex: Exception) {
            Timber.w(ex, "Could not read the app list")
            emptyList()
        }
        return RootCaptureFilter.create(
            enhanced, preferences.get<Boolean>(R.string.key_blocklist_allowlist_mode), listed, Process.myUid()
        )
    }

    @SuppressLint("MissingPermission")
    private fun buildRecord(rate: Int, float: Boolean, filter: RootCaptureFilter.Filter): AudioRecord {
        val encoding = if (float) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT
        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val config = AudioPlaybackCaptureConfiguration.Builder(projection ?: throw IllegalStateException("no projection"))
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        filter.allowed.forEach { config.addMatchingUid(it) }
        filter.excluded.forEach { config.excludeUid(it) }
        Timber.d("Recording from ${if (filter.allowed.isNotEmpty()) "only " + filter.allowed else "everything but " + filter.excluded}")

        val bytesPerSample = if (float) Float.SIZE_BYTES else Short.SIZE_BYTES
        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, encoding)
        val bytes = maxOf(minimum, BLOCK_FRAMES * 2 * bytesPerSample * BUFFER_BLOCKS)
        val built = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(bytes)
            .setAudioPlaybackCaptureConfig(config.build())
            .build()
        if (built.state != AudioRecord.STATE_INITIALIZED) {
            built.release()
            throw IllegalStateException("The capture did not initialise")
        }
        return built
    }

    override fun onDestroy() {
        running = false
        stopRequested = true
        try { record?.stop() } catch (_: Exception) {}
        // The capture is done in a blink; if the read is stuck, let it go
        capture?.let {
            try { it.join(JOIN_MS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            if (it.isAlive) try { record?.release() } catch (_: Exception) {}
        }
        try {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        }
        catch (ex: Exception) { Timber.w(ex, "Could not release the capture permission") }
        projection = null
        try { preferences.unregisterOnSharedPreferenceChangeListener(powerListener) } catch (_: Exception) {}
        try { unregisterLocalReceiver(settingsReceiver) } catch (_: IllegalArgumentException) {}
        try { recording?.close() } catch (ex: Exception) { Timber.e(ex, "Failed to close the processed audio file") }
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = BuildConfig.APPLICATION_ID + ".root.recording.START"
        const val EXTRA_PROJECTION_DATA = "projectionData"

        /** True from the moment the service exists until it is gone, so a second request can wait. */
        @Volatile
        var running = false
            private set

        /** About 43 ms at 48 kHz per read. */
        private const val BLOCK_FRAMES = 2048
        private const val BUFFER_BLOCKS = 4
        private const val SETTINGS_WAIT_MS = 8_000L
        private const val FILE_WAIT_MS = 5_000L
        private const val LEAVE_DELAY_MS = 300L
        private const val JOIN_MS = 1_500L

        fun start(context: Context, projectionData: Intent) {
            context.startForegroundService(
                Intent(context, RootRecordingService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_PROJECTION_DATA, projectionData)
            )
        }
    }
}
