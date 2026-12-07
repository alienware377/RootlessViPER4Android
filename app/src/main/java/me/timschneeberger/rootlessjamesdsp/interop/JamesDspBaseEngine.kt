package me.timschneeberger.rootlessjamesdsp.interop

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.hrtf.BinauralSets
import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBandList
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.smoothvolume.SmoothVolumeController
import me.timschneeberger.rootlessjamesdsp.utils.BiquadUtils
import me.timschneeberger.rootlessjamesdsp.utils.ConvolverSampleRateFiles
import me.timschneeberger.rootlessjamesdsp.utils.ChainOrder
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.GraphicEqCurve
import me.timschneeberger.rootlessjamesdsp.utils.MediaVolume
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import me.timschneeberger.rootlessjamesdsp.utils.V4aMode
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.FileReader

abstract class JamesDspBaseEngine(
    val context: Context,
    val callbacks: JamesDspWrapper.JamesDspCallbacks? = null,
    /** False for an engine that only feeds a file and must not take part in smooth volume. */
    followSmoothVolume: Boolean = true,
) : AutoCloseable {
    abstract var enabled: Boolean
    open var sampleRate: Float = 0.0f
        set(value) {
            field = value
            publishSampleRate(value)
        }

    // Guards only the announcement of the rate, never the work of setting it
    private val rateReports = RateReportGate { reportSampleRate(it) }

    private fun publishSampleRate(value: Float) = rateReports.publish(value)

    private val syncScope = CoroutineScope(Dispatchers.IO)
    private val syncMutex = Mutex()
    protected val cache = PreferenceCache(context) { keyName(it) }

    /** The preference key behind a string resource. Open so tests need no resources. */
    protected open fun keyName(@androidx.annotation.StringRes res: Int): String = context.getString(res)

    /**
     * Every write on an effect screen asks for a sync, a slider drag many
     * times a second. Requests are merged: one sync runs at a time, and one
     * more follows if anything arrived meanwhile, reading the latest values.
     */
    private val syncCoalescer = SyncCoalescer(syncScope, SyncCoalescer.DEFAULT_MIN_INTERVAL_MS) { forced ->
        syncWithPreferencesAsync(forced)
    }

    /**
     * The Binaural upmix can switch itself off on the phone's speaker and on
     * HDMI, so a change of output has to reach it. Registered on the main
     * thread, where the observer delivers its callbacks.
     */
    private val routingCallback = object : RoutingObserver.RoutingChangedCallback {
        override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
            // Nothing to do unless the card is on and set to follow the output.
            val p = context.getSharedPreferences(Constants.PREF_BINAURAL, Context.MODE_PRIVATE)
            if (p.getBoolean(context.getString(R.string.key_binaural_enable), false) &&
                p.getBoolean(context.getString(R.string.key_binaural_speaker_off), true))
                syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
        }
    }
    private val routingObserver: RoutingObserver? =
        try { org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<RoutingObserver>() } catch (_: Exception) { null }

    /**
     * Smooth volume is not a setting but a level that moves with every press
     * of a volume key, so it does not go through the preference sync, which
     * reads every card. The controller says when it moved and the latest level
     * is sent on the sync thread. Pushes can overtake each other on the way
     * there; each sends whatever is latest, so the last one is always right.
     */
    private val smoothVolume: SmoothVolumeController? = if (!followSmoothVolume) null else
        try { org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<SmoothVolumeController>() } catch (_: Exception) { null }
    private val smoothVolumeListener = SmoothVolumeController.Listener {
        syncScope.launch { syncMutex.withLock { sendSmoothVolume(false) } }
    }
    /** What the engine was last sent, so an unchanged level is not sent again. */
    private var smoothVolumeSent: Pair<Boolean, Float>? = null

    init {
        routingObserver?.let { obs ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                obs.registerOnRoutingChangeListener(routingCallback)
            }
        }
    }

    /**
     * Follows the media volume for the loudness correction while its card is
     * on and set to follow it. Started and stopped on the main thread, where
     * its broadcasts arrive; each change goes to the engine in the
     * background, in turn with the settings.
     */
    private var volumeTracker: MediaVolume.Tracker? = null
    // Set when the engine closes. Checked on the main thread, where the
    // tracker starts, so a sync still running then cannot start it again
    // after it has been stopped for good.
    @Volatile
    private var volumeTrackerClosed = false

    private fun followMediaVolume(follow: Boolean) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (follow && !volumeTrackerClosed) {
                val tracker = volumeTracker ?: MediaVolume.Tracker(context) { db ->
                    syncScope.launch { syncMutex.withLock { setLoudnessVolume(db.toFloat()) } }
                }.also { volumeTracker = it }
                tracker.start()
            } else {
                volumeTracker?.stop()
            }
        }
    }

    /** Stops following the media volume for good. Every engine's close() must call this. */
    protected fun stopFollowingMediaVolume() {
        volumeTrackerClosed = true
        followMediaVolume(false)
    }

    /**
     * Counts this engine as processing for smooth volume. Each engine calls it
     * at the end of its own init, so one whose effect cannot be made, which
     * throws before then and is never closed, never keeps the media volume
     * held with nothing there to apply the gain.
     */
    protected fun attachSmoothVolume() {
        smoothVolume?.attach(smoothVolumeListener)
    }

    /** For an engine that has stopped processing for good but is not closed yet. */
    protected fun detachSmoothVolume() {
        smoothVolume?.detach(smoothVolumeListener)
    }

    override fun close() {
        Timber.d("Closing engine")
        detachSmoothVolume()
        routingObserver?.let { obs ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                obs.unregisterOnRoutingChangeListener(routingCallback)
            }
        }
        stopFollowingMediaVolume()
        rateReports.close()
        syncScope.cancel()
    }

    /**
     * Stops any further sync and blocks until one already running has left
     * native code. Cancelling the scope alone does not stop a JNI call that is
     * already in progress, and every sync holds the mutex for its whole run.
     */
    protected fun cancelAndAwaitSyncs() {
        syncScope.cancel()
        runBlocking { syncMutex.withLock { } }
    }

    /** For tests: syncs started so far, and whether none is running or waiting. */
    internal val syncRuns: Int get() = syncCoalescer.runs
    internal val syncIdle: Boolean get() = syncCoalescer.idle

    open fun syncWithPreferences(forceUpdateNamespaces: Array<String>? = null) {
        syncCoalescer.request(forceUpdateNamespaces?.asList())
    }

    /**
     * Makes the next sync send every card again (a new sample rate, a rebuilt
     * engine). The cache itself is only touched by the sync thread, at the
     * start of a run: emptying it from here while a run was half way through
     * its reads left the keys already read forgotten and the rest remembered,
     * so only some cards were sent again.
     */
    fun clearCache() {
        cacheClearRequested = true
    }

    /**
     * A Liveprog script was edited. Sends the slots that run [file] again, or
     * all four when it is not known which one it was. Which slots run the
     * file is worked out at the start of the sync, on the sync thread, since
     * it reads preferences.
     */
    fun reloadLiveprog(file: String?) {
        synchronized(liveprogReloads) { liveprogReloads.add(file) }
        syncCoalescer.request()
    }

    /** Files named by [reloadLiveprog] and not yet looked at; null stands for "all slots". */
    private val liveprogReloads = LinkedHashSet<String?>()

    // Not inline in the sync: a synchronized block in that one function makes
    // the Kotlin compiler's suspension check run out of stack.
    private fun liveprogReloadsToRun(): LiveprogReload.Plan {
        val files = synchronized(liveprogReloads) { liveprogReloads.toList().also { liveprogReloads.clear() } }
        val plans = files.map { LiveprogReload.plan(context, it) { res -> keyName(res) } }
        return LiveprogReload.Plan(plans.flatMap { it.namespaces }, plans.flatMapTo(HashSet()) { it.compileDisabled })
    }

    @Volatile
    private var cacheClearRequested = false

    /**
     * Runs first in every sync, off the calling thread and with the sync mutex
     * held, so it may touch the cache and the engine. Returning false skips
     * the sync.
     */
    protected open fun beforeSync(): Boolean = true

    /** Runs [block] on the sync thread, outside the mutex. */
    protected fun runOnSyncThread(block: () -> Unit) {
        syncScope.launch { block() }
    }

    protected open fun reportSampleRate(value: Float) {
        context.sendLocalBroadcast(Intent(Constants.ACTION_REPORT_SAMPLE_RATE).apply {
            putExtra(Constants.EXTRA_SAMPLE_RATE, value)
        })
    }

    private val carriedForced = LinkedHashSet<String>()

    private suspend fun syncWithPreferencesAsync(forced: Set<String> = emptySet()) {
        syncMutex.withLock {
            // A skipped run (nothing to send to) keeps the cards it was asked
            // to send for the next one. Only touched with the mutex held.
            if (!beforeSync()) {
                carriedForced += forced
                return@withLock
            }
            val forceUpdateNamespaces = LinkedHashSet(carriedForced)
            carriedForced.clear()
            forceUpdateNamespaces += forced
            // A switched-off first slot is compiled only for a reload of its own
            // script (the editor, the parameter screen). Being sent again for
            // another reason, such as installed assets or a preset, is not one.
            val liveprogReload = liveprogReloadsToRun()
            forceUpdateNamespaces += liveprogReload.namespaces
            val compileDisabledLiveprog = Constants.PREF_LIVEPROG in liveprogReload.compileDisabled
            Timber.d("Synchronizing with preferences... (forced: %s)", forceUpdateNamespaces.joinToString(";"))

            if (cacheClearRequested) {
                cacheClearRequested = false
                cache.clear()
            }

            cache.select(Constants.PREF_OUTPUT)
            val outputPostGain = cache.get(R.string.key_output_postgain, 0f)
            val limiterThreshold = cache.get(R.string.key_limiter_threshold, -0.1f)
            val limiterRelease = cache.get(R.string.key_limiter_release, 60f)
            // V4A mode uses the faithful port of the original SoftwareLimiter
            val limiterMode = if (V4aMode.isOn(context)) 3
                else cache.get(R.string.key_limiter_mode, "0").toInt()

            cache.select(Constants.PREF_COMPANDER)
            val compEnabled = cache.get(R.string.key_compander_enable, false)
            val compTimeConst = cache.get(R.string.key_compander_timeconstant, 0.22f)
            val compGranularity = cache.get(R.string.key_compander_granularity, 2f).toInt()
            val compTfTransforms = cache.get(R.string.key_compander_tftransforms, "0").toInt()
            val compResponse = cache.get(R.string.key_compander_response, "95.0;200.0;400.0;800.0;1600.0;3400.0;7500.0;0.4;0.4;0.4;0.4;0.4;0.4;0.4")

            cache.select(Constants.PREF_BASS)
            val bassEnabled = cache.get(R.string.key_bass_enable, false)
            val bassMaxGain = cache.get(R.string.key_bass_max_gain, 5f)

            cache.select(Constants.PREF_BASSEX)
            val bassExEnabled = cache.get(R.string.key_bassex_enable, false)
            val bassExCutoff = cache.get(R.string.key_bassex_cutoff, 100f)
            val bassExIntensity = cache.get(R.string.key_bassex_intensity, 40f)
            val bassExMix = cache.get(R.string.key_bassex_mix, 50f)

            val bassExBand2 = cache.get(R.string.key_bassex_band2_enable, false)
            val bassExCutoff2 = cache.get(R.string.key_bassex_cutoff2, 60f)
            val bassExIntensity2 = cache.get(R.string.key_bassex_intensity2, 40f)
            val bassExMix2 = cache.get(R.string.key_bassex_mix2, 40f)

            cache.select(Constants.PREF_VDYNBASS)
            val vdbEnabled = cache.get(R.string.key_vdynbass_enable, false)
            val vdbMode = cache.get(R.string.key_vdynbass_mode, "10").toInt()
            val vdbGain = cache.get(R.string.key_vdynbass_gain, 33f)
            val vdbX1 = cache.get(R.string.key_vdynbass_x1, 1000f)
            val vdbX2 = cache.get(R.string.key_vdynbass_x2, 6200f)
            val vdbY1 = cache.get(R.string.key_vdynbass_y1, 50f)
            val vdbY2 = cache.get(R.string.key_vdynbass_y2, 90f)
            val vdbSgx = cache.get(R.string.key_vdynbass_sgx, 30f)
            val vdbSgy = cache.get(R.string.key_vdynbass_sgy, 10f)

            cache.select(Constants.PREF_DIFFSURROUND)
            val dsEnabled = cache.get(R.string.key_diffsurround_enable, false)
            val dsDelayL = cache.get(R.string.key_diffsurround_delay_l, 0f)
            val dsDelayR = cache.get(R.string.key_diffsurround_delay_r, 10f)

            cache.select(Constants.PREF_CLARITY)
            val clEnabled = cache.get(R.string.key_clarity_enable, false)
            val clMode = cache.get(R.string.key_clarity_mode, "0").toInt()
            val clGain = cache.get(R.string.key_clarity_gain, 6f)

            cache.select(Constants.PREF_FIELDSURROUND)
            val fsEnabled = cache.get(R.string.key_fieldsurround_enable, false)
            val fsStrength = cache.get(R.string.key_fieldsurround_strength, 30f)
            val fsMid = cache.get(R.string.key_fieldsurround_mid, 50f)

            cache.select(Constants.PREF_AGC)
            val agcEnabled = cache.get(R.string.key_agc_enable, false)
            val agcTarget = cache.get(R.string.key_agc_target, 30f)
            val agcMaxBoost = cache.get(R.string.key_agc_maxboost, 12f)

            cache.select(Constants.PREF_HPSURROUND)
            val hpsEnabled = cache.get(R.string.key_hpsurround_enable, false)
            val hpsStrength = cache.get(R.string.key_hpsurround_strength, 60f)
            val hpsRoom = cache.get(R.string.key_hpsurround_room, 30f)

            cache.select(Constants.PREF_FETCOMP)
            val fetEnabled = cache.get(R.string.key_fetcomp_enable, false)
            val fetThr = cache.get(R.string.key_fetcomp_threshold, -18f)
            val fetRatio = cache.get(R.string.key_fetcomp_ratio, 4f)
            val fetAtt = cache.get(R.string.key_fetcomp_attack, 5f)
            val fetRel = cache.get(R.string.key_fetcomp_release, 120f)
            val fetMakeup = cache.get(R.string.key_fetcomp_makeup, 0f)

            cache.select(Constants.PREF_CURE)
            val cureEnabled = cache.get(R.string.key_cure_enable, false)
            val cureLevel = cache.get(R.string.key_cure_level, "0").toInt()

            cache.select(Constants.PREF_VIPERBASS)
            val vbEnabled = cache.get(R.string.key_viperbass_enable, false)
            val vbMode = cache.get(R.string.key_viperbass_mode, "0").toInt()
            val vbFreq = cache.get(R.string.key_viperbass_freq, 76f)
            val vbGain = cache.get(R.string.key_viperbass_gain, 6f)

            cache.select(Constants.PREF_VREVERB)
            val vrEnabled = cache.get(R.string.key_vreverb_enable, false)
            // V4A mode pins the classic model at read time; the stored choice
            // is preserved and comes back when the mode is switched off.
            val vrModel = if (V4aMode.isOn(context)) 0
                else cache.get(R.string.key_vreverb_model, "0").toInt()
            val vrRoom = cache.get(R.string.key_vreverb_room, 50f)
            val vrDamp = cache.get(R.string.key_vreverb_damp, 50f)
            val vrWidth = cache.get(R.string.key_vreverb_width, 100f)
            val vrPredelay = cache.get(R.string.key_vreverb_predelay, 20f)
            val vrDecay = cache.get(R.string.key_vreverb_decay, 45f)
            val vrDiffusion = cache.get(R.string.key_vreverb_diffusion, 70f)
            val vrMod = cache.get(R.string.key_vreverb_mod, 30f)
            val vrBass = cache.get(R.string.key_vreverb_bass, 50f)
            val vrEr = cache.get(R.string.key_vreverb_er, 50f)
            val vrWet = cache.get(R.string.key_vreverb_wet, 65f)
            val vrDry = cache.get(R.string.key_vreverb_dry, 100f)

            cache.select(Constants.PREF_SPEAKEROPT)
            val soEnabled = cache.get(R.string.key_speakeropt_enable, false)
            val soStrength = cache.get(R.string.key_speakeropt_strength, 60f)

            applyChainOrder()

            cache.select(Constants.PREF_MAXIMIZER)
            val maxrEnabled = cache.get(R.string.key_maxr_enable, false)
            val maxrMode = cache.get(R.string.key_maxr_mode, "0").toInt()
            val maxrGain = cache.get(R.string.key_maxr_gain, 6f)
            val maxrCeiling = cache.get(R.string.key_maxr_ceiling, -0.3f)
            val maxrRelease = cache.get(R.string.key_maxr_release, 200f)
            val maxrCharacter = cache.get(R.string.key_maxr_character, 0f)
            val maxrTransient = cache.get(R.string.key_maxr_transient, 0f)
            val maxrTruePeak = cache.get(R.string.key_maxr_true_peak, true)
            val maxrStereoLink = cache.get(R.string.key_maxr_stereo_link, 100f)
            val maxrOversample = cache.get(R.string.key_maxr_oversample, "1").toInt()
            val maxrClipShape = cache.get(R.string.key_maxr_clip_shape, "0").toInt()

            cache.select(Constants.PREF_BALANCE)
            val balEnabled = cache.get(R.string.key_balance_enable, false)
            val balBalance = cache.get(R.string.key_balance_balance, 0f)
            val balSwap = cache.get(R.string.key_balance_swap, false)
            val balMono = cache.get(R.string.key_balance_mono, 0f)

            cache.select(Constants.PREF_LUFS)
            val lufsEnabled = cache.get(R.string.key_lufs_enable, false)
            val lufsTarget = cache.get(R.string.key_lufs_target, -14f)
            val lufsMaxBoost = cache.get(R.string.key_lufs_max_boost, 6f)
            val lufsMaxCut = cache.get(R.string.key_lufs_max_cut, 12f)
            val lufsSpeed = cache.get(R.string.key_lufs_speed, "1").toInt()
            val lufsPeakGuard = cache.get(R.string.key_lufs_peak_guard, true)

            cache.select(Constants.PREF_LOUDNESS)
            val ldEnabled = cache.get(R.string.key_loudness_enable, false)
            val ldMode = cache.get(R.string.key_loudness_mode, "0").toInt()
            val ldFollow = cache.get(R.string.key_loudness_follow_volume, true)
            val ldVolume = cache.get(R.string.key_loudness_volume, 0f)
            val ldRefLevel = cache.get(R.string.key_loudness_reference_level, 0f)
            val ldRefOffset = cache.get(R.string.key_loudness_reference_offset, 0f)
            val ldStrength = cache.get(R.string.key_loudness_strength, 100f)
            val ldBassHz = cache.get(R.string.key_loudness_bass_freq, 75f)
            val ldBassSlope = cache.get(R.string.key_loudness_bass_slope, 0.52f)
            val ldBassAmount = cache.get(R.string.key_loudness_bass_amount, 55f)
            val ldTrebleHz = cache.get(R.string.key_loudness_treble_freq, 10000f)
            val ldTrebleSlope = cache.get(R.string.key_loudness_treble_slope, 0.9f)
            val ldTrebleAmount = cache.get(R.string.key_loudness_treble_amount, 22.5f)
            val ldPhon = cache.get(R.string.key_loudness_phon, 80f)
            val ldSubsonic = cache.get(R.string.key_loudness_subsonic, false)
            val ldSubsonicHz = cache.get(R.string.key_loudness_subsonic_freq, 20f)
            val ldSubsonicOrder = cache.get(R.string.key_loudness_subsonic_order, 4f).toInt()
            val ldSubsonicQ = cache.get(R.string.key_loudness_subsonic_q, 0.707f)

            // Only so a change of the card's switch is noticed here; whether
            // the engine runs it, and at what level, is the controller's call.
            cache.select(Constants.PREF_SMOOTH_VOLUME)
            cache.get(R.string.key_smooth_volume_enable, false)

            cache.select(Constants.PREF_SHAPER)
            val shEnabled = cache.get(R.string.key_shaper_enable, false)
            val shAmount = cache.get(R.string.key_shaper_amount, 6f)
            val shSensitivity = cache.get(R.string.key_shaper_sensitivity, 60f)
            val shLow = cache.get(R.string.key_shaper_low, 2000f)
            val shHigh = cache.get(R.string.key_shaper_high, 10000f)
            val shSpeed = cache.get(R.string.key_shaper_speed, 50f)
            val shFocus = cache.get(R.string.key_shaper_focus, "1").toInt()
            val shTones = cache.get(R.string.key_shaper_tones, false)
            val shListen = cache.get(R.string.key_shaper_listen, false)
            val shMs = cache.get(R.string.key_shaper_ms_mode, "0").toInt()

            cache.select(Constants.PREF_BINAURAL)
            val binEnabled = cache.get(R.string.key_binaural_enable, false)
            val binAmount = cache.get(R.string.key_binaural_amount, 100f)
            val binWidth = cache.get(R.string.key_binaural_width, 40f)
            val binSurround = cache.get(R.string.key_binaural_surround, 60f)
            val binHeight = cache.get(R.string.key_binaural_height, 40f)
            val binRoom = cache.get(R.string.key_binaural_room, 25f)
            val binSource = cache.get(R.string.key_binaural_source, BinauralSets.SOURCE_BUILTIN)
            val binFile = cache.get(R.string.key_binaural_file, "")
            val binEvenOut = cache.get(R.string.key_binaural_even_out, true)
            val binSpeakerOff = cache.get(R.string.key_binaural_speaker_off, true)

            cache.select(Constants.PREF_VOICEISOLATION)
            val viEnabled = cache.get(R.string.key_voice_isolation_enable, false)
            val viReduction = cache.get(R.string.key_voice_isolation_reduction, 65f)
            val viVoiceReduction = cache.get(R.string.key_voice_isolation_voice_reduction, 0f)
            val viBoost = cache.get(R.string.key_voice_isolation_boost, 1.5f)
            val viAuto = cache.get(R.string.key_voice_isolation_auto, false)

            cache.select(Constants.PREF_VINYL)
            val vnEnabled = cache.get(R.string.key_vinyl_enable, false)
            val vnSurface = cache.get(R.string.key_vinyl_surface, 30f)
            val vnCrackle = cache.get(R.string.key_vinyl_crackle, 35f)
            val vnCrackleSize = cache.get(R.string.key_vinyl_crackle_size, 30f)
            val vnPops = cache.get(R.string.key_vinyl_pops, 12f)
            val vnClicks = cache.get(R.string.key_vinyl_clicks, 10f)
            val vnSizzle = cache.get(R.string.key_vinyl_sizzle, 0f)
            val vnHiss = cache.get(R.string.key_vinyl_hiss, 15f)
            val vnPrickle = cache.get(R.string.key_vinyl_prickle, 8f)
            val vnRumble = cache.get(R.string.key_vinyl_rumble, 20f)
            val vnWear = cache.get(R.string.key_vinyl_wear, 2f)
            val vnFollow = cache.get(R.string.key_vinyl_follow, 60f)
            val vnMix = cache.get(R.string.key_vinyl_mix, 100f)

            cache.select(Constants.PREF_TAPE)
            val tpEnabled = cache.get(R.string.key_tape_enable, false)
            val tpWow = cache.get(R.string.key_tape_wow, 25f)
            val tpFlutter = cache.get(R.string.key_tape_flutter, 30f)
            val tpSat = cache.get(R.string.key_tape_saturation, 35f)
            val tpBias = cache.get(R.string.key_tape_bias, -20f)
            val tpBump = cache.get(R.string.key_tape_head_bump, 3f)
            val tpMix = cache.get(R.string.key_tape_mix, 100f)

            cache.select(Constants.PREF_EXCITER)
            val exEnabled = cache.get(R.string.key_exciter_enable, false)
            val exF1 = cache.get(R.string.key_exciter_freq1, 150f)
            val exF2 = cache.get(R.string.key_exciter_freq2, 900f)
            val exF3 = cache.get(R.string.key_exciter_freq3, 4500f)
            val exA1 = cache.get(R.string.key_exciter_amount1, 30f)
            val exA2 = cache.get(R.string.key_exciter_amount2, 12f)
            val exA3 = cache.get(R.string.key_exciter_amount3, 18f)
            val exA4 = cache.get(R.string.key_exciter_amount4, 35f)
            val exChar = cache.get(R.string.key_exciter_character, "3").toInt()
            val exDrive = cache.get(R.string.key_exciter_drive, 6f)
            val exMix = cache.get(R.string.key_exciter_mix, 100f)

            cache.select(Constants.PREF_LOWEND)
            val leEnabled = cache.get(R.string.key_lowend_enable, false)
            val leSubsonic = cache.get(R.string.key_lowend_subsonic, 30f)
            val leWeightFreq = cache.get(R.string.key_lowend_weight_freq, 90f)
            val leWeightGain = cache.get(R.string.key_lowend_weight_gain, 3f)
            val leMudFreq = cache.get(R.string.key_lowend_mud_freq, 300f)
            val leMudGain = cache.get(R.string.key_lowend_mud_gain, -2.5f)
            val leMix = cache.get(R.string.key_lowend_mix, 100f)

            cache.select(Constants.PREF_SUBHARMONIC)
            val subhEnabled = cache.get(R.string.key_subharmonic_enable, false)
            // f/2 first; only the octave is up by default.
            val subhAmounts = floatArrayOf(
                cache.get(R.string.key_subharmonic_amount2, 100f),
                cache.get(R.string.key_subharmonic_amount3, 0f),
                cache.get(R.string.key_subharmonic_amount4, 0f),
                cache.get(R.string.key_subharmonic_amount5, 0f),
                cache.get(R.string.key_subharmonic_amount6, 0f),
                cache.get(R.string.key_subharmonic_amount7, 0f),
                cache.get(R.string.key_subharmonic_amount8, 0f),
                cache.get(R.string.key_subharmonic_amount9, 0f),
                cache.get(R.string.key_subharmonic_amount10, 0f),
            )
            val subhBand = cache.get(R.string.key_subharmonic_band, 120f)
            val subhMix = cache.get(R.string.key_subharmonic_mix, 50f)
            val subhOutput = cache.get(R.string.key_subharmonic_output, 0f)

            cache.select(Constants.PREF_TRANSIENT)
            val trEnabled = cache.get(R.string.key_transient_enable, false)
            val trFreqLow = cache.get(R.string.key_transient_freq_low, 200f)
            val trFreqHigh = cache.get(R.string.key_transient_freq_high, 3000f)
            val trAttackLow = cache.get(R.string.key_transient_attack_low, 45f)
            val trSustainLow = cache.get(R.string.key_transient_sustain_low, -20f)
            val trAttackMid = cache.get(R.string.key_transient_attack_mid, 30f)
            val trSustainMid = cache.get(R.string.key_transient_sustain_mid, -15f)
            val trAttackHigh = cache.get(R.string.key_transient_attack_high, 0f)
            val trSustainHigh = cache.get(R.string.key_transient_sustain_high, 0f)
            val trRange = cache.get(R.string.key_transient_range, 9f)
            val trMix = cache.get(R.string.key_transient_mix, 100f)

            cache.select(Constants.PREF_IMAGING)
            val imgEnabled = cache.get(R.string.key_imaging_enable, false)
            val imgMonoBelow = cache.get(R.string.key_imaging_mono_below, 120f)
            val imgFreqLow = cache.get(R.string.key_imaging_freq_low, 250f)
            val imgFreqMid = cache.get(R.string.key_imaging_freq_mid, 1500f)
            val imgFreqHigh = cache.get(R.string.key_imaging_freq_high, 6000f)
            val imgWidthLow = cache.get(R.string.key_imaging_width_low, 1.0f)
            val imgWidthMid = cache.get(R.string.key_imaging_width_mid, 1.15f)
            val imgWidthHigh = cache.get(R.string.key_imaging_width_high, 1.6f)
            val imgMix = cache.get(R.string.key_imaging_mix, 100f)

            cache.select(Constants.PREF_DYNAMICEQ)
            val dyneqEnabled = cache.get(R.string.key_dyneq_enable, false)
            val dyneqMix = cache.get(R.string.key_dyneq_mix, 100f)
            val dyneqMs = cache.get(R.string.key_dyneq_ms_mode, "0").toInt()
            // Three bands, each read as its own preferences. Kept in the order
            // the engine expects: frequency, Q, threshold, ratio, attack,
            // release, range, mode.
            val dyneqBands = floatArrayOf(
                cache.get(R.string.key_dyneq1_freq, 180f),
                cache.get(R.string.key_dyneq1_q, 1.0f),
                cache.get(R.string.key_dyneq1_threshold, -22f),
                cache.get(R.string.key_dyneq1_ratio, 3f),
                cache.get(R.string.key_dyneq1_attack, 15f),
                cache.get(R.string.key_dyneq1_release, 150f),
                cache.get(R.string.key_dyneq1_range, -6f),
                cache.get(R.string.key_dyneq1_mode, "0").toFloat(),

                cache.get(R.string.key_dyneq2_freq, 3200f),
                cache.get(R.string.key_dyneq2_q, 1.4f),
                cache.get(R.string.key_dyneq2_threshold, -26f),
                cache.get(R.string.key_dyneq2_ratio, 3f),
                cache.get(R.string.key_dyneq2_attack, 3f),
                cache.get(R.string.key_dyneq2_release, 80f),
                cache.get(R.string.key_dyneq2_range, -5f),
                cache.get(R.string.key_dyneq2_mode, "0").toFloat(),

                cache.get(R.string.key_dyneq3_freq, 6800f),
                cache.get(R.string.key_dyneq3_q, 3.0f),
                cache.get(R.string.key_dyneq3_threshold, -30f),
                cache.get(R.string.key_dyneq3_ratio, 4f),
                cache.get(R.string.key_dyneq3_attack, 1f),
                cache.get(R.string.key_dyneq3_release, 40f),
                cache.get(R.string.key_dyneq3_range, -8f),
                cache.get(R.string.key_dyneq3_mode, "0").toFloat(),
            )

            cache.select(Constants.PREF_MULTIBANDDIST)
            val mbdEnabled = cache.get(R.string.key_mbd_enable, false)
            val mbdBands = cache.get(R.string.key_mbd_bands, Constants.DEFAULT_MBD_BANDS)
            val mbdRouting = cache.get(R.string.key_mbd_routing, "0").toInt()
            val mbdModel = cache.get(R.string.key_mbd_model, "0").toInt()
            val mbdDrive = cache.get(R.string.key_mbd_drive, 35f)
            val mbdBias = cache.get(R.string.key_mbd_bias, 0f)
            val mbdShape = cache.get(R.string.key_mbd_shape, 50f)
            val mbdBits = cache.get(R.string.key_mbd_bits, 16f)
            val mbdDownsample = cache.get(R.string.key_mbd_downsample, 0f)
            val mbdTone = cache.get(R.string.key_mbd_tone, 50f)
            val mbdBandGain = cache.get(R.string.key_mbd_band_gain, 100f)
            val mbdChorusRate = cache.get(R.string.key_mbd_chorus_rate, 0.6f)
            val mbdChorusDepth = cache.get(R.string.key_mbd_chorus_depth, 6f)
            val mbdChorusFeedback = cache.get(R.string.key_mbd_chorus_feedback, 0f)
            val mbdChorusSpread = cache.get(R.string.key_mbd_chorus_spread, 50f)
            val mbdChorusVoices = cache.get(R.string.key_mbd_chorus_voices, "1").toInt() + 1
            val mbdChorusMix = cache.get(R.string.key_mbd_chorus_mix, 0f)
            val mbdMix = cache.get(R.string.key_mbd_mix, 100f)

            cache.select(Constants.PREF_ECHODELAY)
            val echoEnabled = cache.get(R.string.key_echo_enable, false)
            val echoInput = cache.get(R.string.key_echo_input, 100f)
            val echoTime = cache.get(R.string.key_echo_time, 350f)
            val echoSmoothing = cache.get(R.string.key_echo_smoothing, 20f)
            val echoOffset = cache.get(R.string.key_echo_offset, 0f)
            val echoKeepPitch = cache.get(R.string.key_echo_keep_pitch, false)
            val echoModel = cache.get(R.string.key_echo_model, "1").toInt()
            val echoStereo = cache.get(R.string.key_echo_stereo, 50f)
            val echoFeedback = cache.get(R.string.key_echo_feedback, 40f)
            val echoCutoff = cache.get(R.string.key_echo_cutoff, 12000f)
            val echoRes = cache.get(R.string.key_echo_res, 10f)
            val echoFilter = cache.get(R.string.key_echo_filter, "0").toInt()
            val echoSmpRate = cache.get(R.string.key_echo_smp_rate, 100f)
            val echoBits = cache.get(R.string.key_echo_bits, 24f)
            val echoModRate = cache.get(R.string.key_echo_mod_rate, 0f)
            val echoModTime = cache.get(R.string.key_echo_mod_time, 0f)
            val echoModCutoff = cache.get(R.string.key_echo_mod_cutoff, 0f)
            val echoDiffusion = cache.get(R.string.key_echo_diffusion, 0f)
            val echoSpread = cache.get(R.string.key_echo_spread, 0f)
            val echoDistMode = cache.get(R.string.key_echo_dist_mode, "1").toInt()
            val echoDistLevel = cache.get(R.string.key_echo_dist_level, 0f)
            val echoKnee = cache.get(R.string.key_echo_knee, 50f)
            val echoSymmetry = cache.get(R.string.key_echo_symmetry, 0f)
            val echoTone = cache.get(R.string.key_echo_tone, 0f)
            val echoWet = cache.get(R.string.key_echo_wet, 35f)
            val echoDry = cache.get(R.string.key_echo_dry, 100f)

            cache.select(Constants.PREF_PITCHSHIFT)
            val psEnabled = cache.get(R.string.key_pitchshift_enable, false)
            val psSemitones = cache.get(R.string.key_pitchshift_semitones, 0f)
            val psMix = cache.get(R.string.key_pitchshift_mix, 100f)
            val psMode = cache.get(R.string.key_pitchshift_mode, "0").toInt()

            cache.select(Constants.PREF_SPECTRUMEXT)
            val spxEnabled = cache.get(R.string.key_spectrumext_enable, false)
            val spxBark = cache.get(R.string.key_spectrumext_bark, 7600f)
            val spxStrength = cache.get(R.string.key_spectrumext_strength, 45f)

            cache.select(Constants.PREF_EQ)
            val eqEnabled = cache.get(R.string.key_eq_enable, false)
            val eqFilterType = cache.get(R.string.key_eq_filter_type, "0").toInt()
            val eqInterpolationMode = cache.get(R.string.key_eq_interpolation, "0").toInt()
            val eqBands = cache.get(R.string.key_eq_bands, Constants.DEFAULT_EQ)

            cache.select(Constants.PREF_GEQ)
            val geqEnabled = cache.get(R.string.key_geq_enable, false)
            val geqLinearPhase = cache.get(R.string.key_geq_linear_phase, false)
            val geqBands = cache.get(R.string.key_geq_nodes, Constants.DEFAULT_GEQ)

            cache.select(Constants.PREF_PEQ)
            val peqEnabled = cache.get(R.string.key_peq_enable, false)
            val peqBandsStr = cache.get(R.string.key_peq_bands, Constants.DEFAULT_PEQ)
            val peqPreamp = cache.get(R.string.key_peq_preamp, 0f)

            cache.select(Constants.PREF_REVERB)
            val reverbEnabled = cache.get(R.string.key_reverb_enable, false)
            val reverbPreset = cache.get(R.string.key_reverb_preset, "15").toInt()

            cache.select(Constants.PREF_STEREOWIDE)
            val swEnabled = cache.get(R.string.key_stereowide_enable, false)
            val swMode = cache.get(R.string.key_stereowide_mode, 60f)

            cache.select(Constants.PREF_CROSSFEED)
            val crossfeedEnabled = cache.get(R.string.key_crossfeed_enable, false)
            val crossfeedMode = cache.get(R.string.key_crossfeed_mode, "5").toInt()

            cache.select(Constants.PREF_TUBE)
            val tubeEnabled = cache.get(R.string.key_tube_enable, false)
            val tubeDrive = cache.get(R.string.key_tube_drive, 2f)

            cache.select(Constants.PREF_DDC)
            val ddcEnabled = cache.get(R.string.key_ddc_enable, false)
            val ddcFile = cache.get(R.string.key_ddc_file, "")

            cache.select(Constants.PREF_LIVEPROG)
            val liveProgEnabled = cache.get(R.string.key_liveprog_enable, false)
            val liveprogFile = cache.get(R.string.key_liveprog_file, "")
            cache.select(Constants.PREF_LIVEPROG2)
            val liveprog2Enabled = cache.get(R.string.key_liveprog2_enable, false)
            val liveprog2File = cache.get(R.string.key_liveprog2_file, "")

            cache.select(Constants.PREF_LIVEPROG3)
            val liveprog3Enabled = cache.get(R.string.key_liveprog3_enable, false)
            val liveprog3File = cache.get(R.string.key_liveprog3_file, "")

            cache.select(Constants.PREF_LIVEPROG4)
            val liveprog4Enabled = cache.get(R.string.key_liveprog4_enable, false)
            val liveprog4File = cache.get(R.string.key_liveprog4_file, "")

            cache.select(Constants.PREF_CONVOLVER)
            val convolverEnabled = cache.get(R.string.key_convolver_enable, false)
            val convolverFile = cache.get(R.string.key_convolver_file, "")
            val convolverSampleRateFiles = cache.get(R.string.key_convolver_sample_rate_files, "")
            val convolverAdvImp = cache.get(R.string.key_convolver_adv_imp, Constants.DEFAULT_CONVOLVER_ADVIMP)
            val convolverMode = cache.get(R.string.key_convolver_mode, "0").toInt()

            // A card can be both changed and forced, and several requests can
            // force the same one; it only needs sending once.
            val targets = LinkedHashSet<String>().apply {
                addAll(cache.changedNamespaces)
                addAll(forceUpdateNamespaces)
            }
            // The graphic and the parametric EQ share one filter, so one design
            // serves both when both cards are in this run.
            var combinedEqResult: Boolean? = null
            targets.forEach {
                Timber.i("Committing new changes in namespace '$it'")
                CrashBreadcrumb.mark(context, "apply start: " + it)

                val result = try { when (it) {
                    Constants.PREF_OUTPUT -> setOutputControl(limiterThreshold, limiterRelease, outputPostGain, limiterMode)
                    Constants.PREF_COMPANDER -> setCompander(compEnabled, compTimeConst, compGranularity, compTfTransforms, compResponse)
                    Constants.PREF_BASS -> setBassBoost(bassEnabled, bassMaxGain)
                    Constants.PREF_BASSEX -> setBassExciter(bassExEnabled, bassExCutoff, bassExIntensity, bassExMix, bassExBand2, bassExCutoff2, bassExIntensity2, bassExMix2)
                    Constants.PREF_VDYNBASS -> {
                        val p = if (vdbMode in vdynBassPresets.indices) vdynBassPresets[vdbMode]
                                else floatArrayOf(vdbX1, vdbX2, vdbY1, vdbY2, vdbSgx, vdbSgy)
                        setVDynBass(vdbEnabled, vdbGain, p[0], p[1], p[2], p[3], p[4], p[5])
                    }
                    Constants.PREF_DIFFSURROUND -> setDiffSurround(dsEnabled, dsDelayL, dsDelayR)
                    Constants.PREF_CLARITY -> setViperClarity(clEnabled, clMode, clGain)
                    Constants.PREF_FIELDSURROUND -> setFieldSurround(fsEnabled, fsStrength, fsMid)
                    Constants.PREF_AGC -> setAgc(agcEnabled, agcTarget, agcMaxBoost)
                    Constants.PREF_HPSURROUND -> setHpSurround(hpsEnabled, hpsStrength, hpsRoom)
                    Constants.PREF_FETCOMP -> setFetComp(fetEnabled, fetThr, fetRatio, fetAtt, fetRel, fetMakeup)
                    Constants.PREF_CURE -> setCure(cureEnabled, cureLevel)
                    Constants.PREF_VIPERBASS -> setViperBass(vbEnabled, vbMode, vbFreq, vbGain)
                    Constants.PREF_VREVERB -> setVReverb(
                        vrEnabled, vrModel, vrRoom, vrDamp, vrWidth, vrPredelay, vrDecay,
                        vrDiffusion, vrMod, vrBass, vrEr, vrWet, vrDry)
                    Constants.PREF_SPEAKEROPT -> setSpeakerOpt(soEnabled, soStrength)
                    Constants.PREF_PITCHSHIFT -> setPitchShift(psEnabled, psSemitones, psMix, psMode)
                    Constants.PREF_MAXIMIZER -> setMaximizer(
                        maxrEnabled, maxrMode, maxrGain, maxrCeiling, maxrRelease,
                        maxrCharacter, maxrTransient, maxrTruePeak, maxrStereoLink,
                        maxrOversample, maxrClipShape
                    )
                    Constants.PREF_TAPE -> setTape(
                        tpEnabled, tpWow, tpFlutter, tpSat, tpBias, tpBump, tpMix
                    )
                    Constants.PREF_BALANCE -> setBalance(
                        balEnabled, balBalance, balSwap, balMono
                    )
                    Constants.PREF_LUFS -> setLufsNormalizer(
                        lufsEnabled, lufsTarget, lufsMaxBoost, lufsMaxCut, lufsSpeed, lufsPeakGuard
                    )
                    Constants.PREF_LOUDNESS -> {
                        // The volume before the settings and the switch, so
                        // switching on starts from the right correction.
                        val follow = ldEnabled && ldFollow
                        followMediaVolume(follow)
                        setLoudnessVolume(if (follow) MediaVolume.listeningDb(context).toFloat() else ldVolume)
                        setLoudness(
                            ldEnabled, ldMode, ldRefLevel, ldRefOffset, ldStrength,
                            ldBassHz, ldBassSlope, ldBassAmount, ldTrebleHz, ldTrebleSlope,
                            ldTrebleAmount, ldPhon, ldSubsonic, ldSubsonicHz, ldSubsonicOrder,
                            ldSubsonicQ
                        )
                    }
                    Constants.PREF_SMOOTH_VOLUME -> sendSmoothVolume(true)
                    Constants.PREF_SHAPER -> setSpectralShaper(
                        shEnabled, shAmount, shSensitivity, shLow, shHigh, shSpeed,
                        shFocus, shTones, shListen, shMs
                    )
                    Constants.PREF_BINAURAL -> setBinaural(
                        binEnabled, binAmount, binWidth, binSurround, binHeight, binRoom,
                        binSource, binFile, binEvenOut, binSpeakerOff
                    )
                    Constants.PREF_VOICEISOLATION -> setVoiceIsolation(
                        viEnabled, viReduction, viVoiceReduction, viBoost, viAuto
                    )
                    Constants.PREF_VINYL -> setVinyl(
                        vnEnabled, vnSurface, vnCrackle, vnCrackleSize, vnPops,
                        vnClicks, vnSizzle, vnHiss, vnPrickle, vnRumble, vnWear,
                        vnFollow, vnMix
                    )
                    Constants.PREF_EXCITER -> setExciter(
                        exEnabled, exF1, exF2, exF3, exA1, exA2, exA3, exA4,
                        exChar, exDrive, exMix
                    )
                    Constants.PREF_LOWEND -> setLowEnd(
                        leEnabled, leSubsonic, leWeightFreq, leWeightGain,
                        leMudFreq, leMudGain, leMix
                    )
                    Constants.PREF_SUBHARMONIC -> setSubHarmonic(
                        subhEnabled, subhAmounts, subhBand, subhMix, subhOutput
                    )
                    Constants.PREF_TRANSIENT -> setTransient(
                        trEnabled, trFreqLow, trFreqHigh,
                        trAttackLow, trSustainLow, trAttackMid, trSustainMid,
                        trAttackHigh, trSustainHigh, trRange, trMix
                    )
                    Constants.PREF_IMAGING -> setImaging(
                        imgEnabled, imgMonoBelow, imgFreqLow, imgFreqMid, imgFreqHigh,
                        imgWidthLow, imgWidthMid, imgWidthHigh, imgMix
                    )
                    Constants.PREF_DYNAMICEQ -> {
                        // Bands before the switch, so a band never goes live
                        // with the previous card's settings behind it.
                        setDynamicEqBandsInternal(dyneqBands)
                        setDynamicEq(dyneqEnabled, dyneqMix, dyneqMs)
                    }
                    Constants.PREF_MULTIBANDDIST -> {
                        // Bands first: the cascade has to be in place before
                        // the stage that feeds off it is switched on.
                        setMultibandDistBands(mbdBands)
                        setMultibandDist(
                            mbdEnabled, mbdRouting, mbdModel, mbdDrive, mbdBias, mbdShape,
                            mbdBits, mbdDownsample, mbdTone, mbdBandGain,
                            mbdChorusRate, mbdChorusDepth, mbdChorusFeedback,
                            mbdChorusSpread, mbdChorusVoices, mbdChorusMix, mbdMix
                        )
                    }
                    Constants.PREF_ECHODELAY -> setEchoDelay(
                        echoEnabled, echoInput, echoTime, echoSmoothing, echoOffset, echoKeepPitch, echoModel, echoStereo, echoFeedback, echoCutoff, echoRes, echoFilter, echoSmpRate, echoBits, echoModRate, echoModTime, echoModCutoff, echoDiffusion, echoSpread, echoDistMode, echoDistLevel, echoKnee, echoSymmetry, echoTone, echoWet, echoDry
                    )
                    Constants.PREF_SPECTRUMEXT -> setSpectrumExtension(spxEnabled, spxBark, spxStrength)
                    Constants.PREF_EQ -> setMultiEqualizer(eqEnabled, eqFilterType, eqInterpolationMode, eqBands)
                    Constants.PREF_GEQ, Constants.PREF_PEQ -> combinedEqResult ?: run {
                        // Phase mode first: it rebuilds the coefficient
                        // generator, so the nodes must be re-sent after it.
                        setEqPhaseMode(geqLinearPhase)
                        setGraphicEqCombined(geqEnabled, geqBands, peqEnabled, peqBandsStr, peqPreamp)
                    }.also { combinedEqResult = it }
                    Constants.PREF_REVERB -> setReverb(reverbEnabled, reverbPreset)
                    Constants.PREF_STEREOWIDE -> setStereoEnhancement(swEnabled, swMode)
                    Constants.PREF_CROSSFEED -> setCrossfeed(crossfeedEnabled, crossfeedMode)
                    Constants.PREF_TUBE -> setVacuumTube(tubeEnabled, tubeDrive)
                    Constants.PREF_DDC -> setVdc(ddcEnabled, ddcFile)
                    // A script that is switched off is not compiled; that costs a
                    // compile, its @init and a large memory clear for nothing, and
                    // the other slots already behave this way. A reload of this
                    // very script from the editor or the parameter screen still
                    // compiles it, because those show the result.
                    Constants.PREF_LIVEPROG ->
                        if (!liveProgEnabled && !compileDisabledLiveprog)
                            setLiveprogInternal(false, "", "")
                        else
                            setLiveprog(liveProgEnabled, liveprogFile)
                    Constants.PREF_LIVEPROG2 -> setLiveprogSlot(1, liveprog2Enabled, liveprog2File)
                    Constants.PREF_LIVEPROG3 -> setLiveprogSlot(2, liveprog3Enabled, liveprog3File)
                    Constants.PREF_LIVEPROG4 -> setLiveprogSlot(3, liveprog4Enabled, liveprog4File)
                    Constants.PREF_CONVOLVER -> {
                        val mappedFile = ConvolverSampleRateFiles.resolve(
                            convolverSampleRateFiles,
                            sampleRate.toInt(),
                            convolverFile,
                        )
                        val selectedFile = mappedFile.takeIf {
                            File(FileLibraryPreference.createFullPathCompat(context, it)).isFile
                        } ?: convolverFile
                        setConvolver(convolverEnabled, selectedFile, convolverMode, convolverAdvImp)
                    }
                    else -> true
                } }
                catch (e: Throwable) {
                    Timber.e(e, "Exception while applying namespace ")
                    try {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            android.widget.Toast.makeText(context, "DSP section '" + it + "' failed: " + e, android.widget.Toast.LENGTH_LONG).show()
                        }
                    } catch (_: Exception) {}
                    false
                }

                CrashBreadcrumb.mark(context, "apply done: " + it)

                if(!result) {
                    Timber.e("Failed to apply $it")
                }
            }

            // A new engine, or one whose settings were all sent again, gets
            // the level too, without waiting for the next key press.
            sendSmoothVolume(false)

            cache.markChangesAsCommitted()
            Timber.i("Preferences synchronized")
        }
    }

    /**
     * Call with the sync mutex held. Once the engine has the level, the
     * controller is told which one, since it only raises the system volume
     * after every engine has the lower gain that goes with the raise.
     */
    private fun sendSmoothVolume(force: Boolean): Boolean {
        val c = smoothVolume ?: return true
        val target = c.engineTarget
        val wanted = target.on to target.gainDb
        val ok = (!force && wanted == smoothVolumeSent) ||
            // Not remembered unless it arrived, so the next sync tries again.
            setSmoothVolume(wanted.first, wanted.second).also { smoothVolumeSent = if (it) wanted else null }
        if (ok) c.confirm(smoothVolumeListener, target.serial)
        return ok
    }

    /** For an engine that was recreated underneath, which has none of it. */
    protected fun forgetSmoothVolume() {
        smoothVolumeSent = null
    }

    fun setMultiEqualizer(enable: Boolean, filterType: Int, interpolationMode: Int, bands: String): Boolean
    {
        val doubleArray = DoubleArray(30)
        val array = bands.split(";")
        for((i, str) in array.withIndex())
        {
            val number = str.toDoubleOrNull()
            if(number == null) {
                Timber.e("setFirEqualizer: malformed EQ string")
                return false
            }
            doubleArray[i] = number
        }

        return setMultiEqualizerInternal(enable, filterType, interpolationMode, doubleArray)
    }

    fun setCompander(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: String): Boolean
    {
        val doubleArray = DoubleArray(14)
        val array = bands.split(";")
        for((i, str) in array.withIndex())
        {
            val number = str.toDoubleOrNull()
            if(number == null) {
                Timber.e("setCompander: malformed string")
                return false
            }
            doubleArray[i] = number
        }

        return setCompanderInternal(enable, timeConstant, granularity, tfTransforms, doubleArray)
    }

    fun setVdc(enable: Boolean, vdcPath: String): Boolean
    {
        val fullPath = FileLibraryPreference.createFullPathCompat(context, vdcPath)

        if(!File(fullPath).exists() || File(fullPath).isDirectory) {
            Timber.w("setVdc: file does not exist")
            setVdcInternal(false, "")
            return true /* non-critical */
        }

        return safeFileReader(fullPath)?.use {
            setVdcInternal(enable, it.readText())
        } ?: false
    }

    /**
     * The Binaural upmix needs a head set before it can do anything. It comes
     * from a small prepared copy; when there is none yet, the set is read in
     * the background (in an isolated helper process) and the effect stays off
     * until [Constants.ACTION_BINAURAL_SET_READY] brings this back here.
     */
    fun setBinaural(
        enable: Boolean, amount: Float, width: Float, surround: Float, height: Float, room: Float,
        source: String, file: String, evenOut: Boolean, speakerOff: Boolean,
    ): Boolean {
        val group = routingObserver?.currentDevice?.group
        val onSpeakers = speakerOff &&
            (group == RoutingObserver.DeviceGroup.SPEAKER || group == RoutingObserver.DeviceGroup.HDMI)
        val src = if (!enable || onSpeakers) null else BinauralSets.source(context, source, file)
        val set = src?.let { BinauralSets.cached(context, it, evenOut) }
        if (src == null || set == null) {
            // Off for some other reason, so an older "cannot be used at
            // this rate" no longer applies
            BinauralSets.clearRateProblems(context)
            if (src != null) BinauralSets.request(context, src, evenOut)
            return setBinauralInternal(false, amount, width, surround, height, room, null)
        }
        // Before the first stream the rate is not known yet; the engine runs
        // at 48 kHz until then, and a rate change brings this back.
        val rate = sampleRate.toInt().takeIf { it in 8000..384000 } ?: 48000
        // Kept per set and rate, and noted for the card when the set cannot
        // serve this rate, so the effect is not silently off
        val forRate = BinauralSets.forRate(context, src, evenOut, set, rate)
        if (forRate == null) {
            Timber.w("setBinaural: the set cannot be brought to $rate Hz")
            return setBinauralInternal(false, amount, width, surround, height, room, null)
        }
        return setBinauralInternal(true, amount, width, surround, height, room, forRate)
    }

    /**
     * [set] is null when switching off; otherwise it is loaded (if it is not
     * the one already loaded) before the switch goes on.
     */
    protected abstract fun setBinauralInternal(
        enable: Boolean, amount: Float, width: Float, surround: Float, height: Float, room: Float,
        set: BinauralSets.ForRate?,
    ): Boolean

    /**
     * Voice isolation runs a speech model on the captured stream, so only the rootless engine can
     * do it; the rooted engine's card is greyed out and this does nothing there.
     *
     * [reductionPct] and [voiceReductionPct] are 0 to 100, [boostDb] 0 to 6.
     */
    open fun setVoiceIsolation(
        enable: Boolean, reductionPct: Float, voiceReductionPct: Float, boostDb: Float, autoMode: Boolean,
    ): Boolean = true

    fun setConvolver(enable: Boolean, impulseResponsePath: String, optimizationMode: Int, waveEditStr: String): Boolean
    {
        val path = FileLibraryPreference.createFullPathCompat(context, impulseResponsePath)
        val targetSampleRate = sampleRate.toInt()

        // Handle disabled state before everything else
        if(!enable || !File(path).exists() || File(path).isDirectory) {
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            return true
        }

        val advConv = waveEditStr.split(";")
        val advSetting = IntArray(6)
        advSetting.fill(0)
        advSetting[0] = -80
        advSetting[1] = -100
        try
        {
            if (advConv.size == 6)
            {
                for (i in advConv.indices) advSetting[i] = Integer.valueOf(advConv[i])
            }
            else {
                Timber.w("setConvolver: AdvImp setting has the wrong size (${advConv.size})")
                callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
            }
        }
        catch(ex: NumberFormatException) {
            Timber.e("setConvolver: NumberFormatException while parsing AdvImp setting. Using defaults.")
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
        }

        val info = IntArray(4)
        val imp = JdspImpResToolbox.ReadImpulseResponseToFloat(
            path,
            targetSampleRate,
            info,
            optimizationMode,
            advSetting
        )

        if(imp == null) {
            Timber.e("setConvolver: Failed to read IR")
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.Corrupted)
            return false
        }

        // check frame count
        if(info[1] == 0) {
            Timber.e("setConvolver: IR has no frames")
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.NoFrames)
            return false
        }

        // check if advSetting was invalid
        if(info[3] == 0) {
            Timber.w("setConvolver: advSetting was invalid")
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
        }

        return setConvolverInternal(true, imp, info[0], info[1], info[2], targetSampleRate)
    }

    fun setGraphicEq(enable: Boolean, bands: String): Boolean
    {
        // Sanity check
        if(!bands.contains("GraphicEQ:", true)) {
            Timber.e("setGraphicEq: malformed string")
            setGraphicEqInternal(false, "")
            return false
        }

        return setGraphicEqInternal(enable, bands)
    }

    fun setGraphicEqCombined(
        geqEnabled: Boolean, geqBands: String,
        peqEnabled: Boolean, peqBandsStr: String,
        peqPreamp: Float = 0f
    ): Boolean {
        // Parse PEQ bands and compute biquad magnitude response at 512 points
        val peqBands = ParametricEqBandList()
        peqBands.deserialize(peqBandsStr)
        val hasPeqBands = peqEnabled && peqBands.isNotEmpty()

        // A band assigned to one ear means two curves to build: the bands for
        // that ear, plus everything marked as both. Worth checking for rather
        // than always doing, because it costs a second filter build and almost
        // nobody will use it.
        val perChannel = hasPeqBands && peqBands.any { it.channel != ParametricEqChannel.BOTH }
        val peqResponseLeft = if (perChannel) {
            BiquadUtils.computeCombinedResponse(
                peqBands.filterTo(ParametricEqBandList()) { it.channel != ParametricEqChannel.RIGHT },
                numPoints = 512)
        } else null
        val peqResponseRight = if (perChannel) {
            BiquadUtils.computeCombinedResponse(
                peqBands.filterTo(ParametricEqBandList()) { it.channel != ParametricEqChannel.LEFT },
                numPoints = 512)
        } else null
        val peqResponse = if (hasPeqBands) {
            BiquadUtils.computeCombinedResponse(peqBands, numPoints = 512)
        } else null

        val anyEnabled = geqEnabled || hasPeqBands
        if (!anyEnabled) {
            return setGraphicEqInternal(false, "")
        }

        // Apply preamp offset to PEQ response
        val preampOffset = if (hasPeqBands) peqPreamp.toDouble() else 0.0

        if (perChannel && peqResponseLeft != null && peqResponseRight != null) {
            // The graphic EQ has no per-channel concept of its own, so when it
            // is on its curve is merged into both ears alike.
            val mergeGeq = geqEnabled && geqBands.contains("GraphicEQ:", true)
            val left = if (mergeGeq) mergeGeqWithPeq(geqBands, peqResponseLeft, preampOffset)
                       else BiquadUtils.toGraphicEqString(peqResponseLeft, preampOffset)
            val right = if (mergeGeq) mergeGeqWithPeq(geqBands, peqResponseRight, preampOffset)
                        else BiquadUtils.toGraphicEqString(peqResponseRight, preampOffset)
            return setGraphicEqStereoInternal(true, left, right)
        }

        if (peqResponse != null && geqEnabled && geqBands.contains("GraphicEQ:", true)) {
            // Both PEQ and GEQ enabled: merge magnitudes
            val combined = mergeGeqWithPeq(geqBands, peqResponse, preampOffset)
            return setGraphicEqInternal(true, combined)
        } else if (peqResponse != null) {
            // Only PEQ enabled
            val peqString = BiquadUtils.toGraphicEqString(peqResponse, preampOffset)
            return setGraphicEqInternal(true, peqString)
        } else if (geqEnabled) {
            // Only GEQ enabled
            return setGraphicEq(geqEnabled, geqBands)
        }

        return setGraphicEqInternal(false, "")
    }

    private fun mergeGeqWithPeq(
        geqBands: String,
        peqResponse: List<Pair<Double, Double>>,
        preampOffset: Double = 0.0
    ): String {
        // Parse GEQ nodes from "GraphicEQ: f1 g1; f2 g2; ..." string
        val geqNodes = GraphicEqCurve.parse(geqBands)

        // For each PEQ sample point, interpolate GEQ gain (log-linear) and sum
        val sb = StringBuilder("GraphicEQ: ")
        for ((peqFreq, peqGain) in peqResponse) {
            val geqGain = GraphicEqCurve.interpolate(geqNodes, peqFreq)
            sb.append("${dfMergeFreq.format(peqFreq)} ${dfMergeGain.format(peqGain + geqGain + preampOffset)}; ")
        }

        return sb.toString()
    }

    /**
     * Loads a script into one of the chained Liveprog slots (1-3). Slot 0 is
     * the original Liveprog card and goes through [setLiveprog].
     */
    fun setLiveprogSlot(slot: Int, enable: Boolean, path: String): Boolean {
        if (slot < 1 || slot > 3) return false
        if (path.isBlank()) return setLiveprogSlotInternal(slot, false, "", "")

        val fullPath = FileLibraryPreference.createFullPathCompat(context, path)
        val file = File(fullPath)
        if (!file.exists() || file.isDirectory) {
            Timber.w("setLiveprogSlot: file does not exist ($fullPath)")
            return setLiveprogSlotInternal(slot, false, "", "")
        }
        return safeFileReader(fullPath)?.use {
            setLiveprogSlotInternal(slot, enable, file.name, it.readText())
        } ?: setLiveprogSlotInternal(slot, false, "", "")
    }

    fun setLiveprog(enable: Boolean, path: String): Boolean
    {
        val fullPath = FileLibraryPreference.createFullPathCompat(context, path)

        if(!File(fullPath).exists() || File(fullPath).isDirectory) {
            Timber.w("setLiveprog: file does not exist")
            return setLiveprogInternal(false, "", "")
        }

        return safeFileReader(fullPath)?.use {
            val name = File(fullPath).name
            setLiveprogInternal(enable, name, it.readText())
        } ?: false
    }

    private fun safeFileReader(path: String) =
        try { FileReader(path) }
        catch (ex: FileNotFoundException) {
            /* Exception may occur when old presets created with version <1.4.3 are swapped
               between root, rootless, debug, or release builds due to path name differences. */
            Timber.w(ex)
            null
        }

    // Effect config
    abstract fun setOutputControl(threshold: Float, release: Float, postGain: Float, limiterMode: Int = 0): Boolean
    abstract fun setBassExciter(enable: Boolean, cutoff: Float, intensity: Float, mix: Float, band2: Boolean, cutoff2: Float, intensity2: Float, mix2: Float): Boolean
    abstract fun setVDynBass(enable: Boolean, gain: Float, x1: Float, x2: Float, y1: Float, y2: Float, sgx: Float, sgy: Float): Boolean
    abstract fun setDiffSurround(enable: Boolean, delayLms: Float, delayRms: Float): Boolean
    abstract fun setViperClarity(enable: Boolean, mode: Int, gain: Float): Boolean
    abstract fun setFieldSurround(enable: Boolean, strength: Float, midImage: Float): Boolean
    abstract fun setAgc(enable: Boolean, target: Float, maxBoost: Float): Boolean
    abstract fun setHpSurround(enable: Boolean, strength: Float, room: Float): Boolean
    abstract fun setFetComp(enable: Boolean, threshold: Float, ratio: Float, attack: Float, release: Float, makeup: Float): Boolean
    abstract fun setCure(enable: Boolean, level: Int): Boolean
    abstract fun setViperBass(enable: Boolean, mode: Int, freq: Float, gain: Float): Boolean
    abstract fun setVReverb(enable: Boolean, model: Int, room: Float, damp: Float,
                            width: Float, predelay: Float, decay: Float, diffusion: Float,
                            mod: Float, bass: Float, er: Float, wet: Float, dry: Float): Boolean
    abstract fun setSpeakerOpt(enable: Boolean, strength: Float): Boolean
    abstract fun setPitchShift(enable: Boolean, semitones: Float, mix: Float, mode: Int): Boolean
    /**
     * Hands the band-select cascade to the engine as a flat array of
     * (frequency, gain, q, type) groups, in the same order the editor shows
     * them. The type codes are [me.timschneeberger.rootlessjamesdsp.model.ParametricEqFilterType.code],
     * which the engine mirrors as MbdFilterType; the two must not drift.
     */
    fun setMultibandDistBands(serialized: String): Boolean {
        val bands = ParametricEqBandList()
        bands.deserialize(serialized)
        if (bands.isEmpty())
            return setMultibandDistBandsInternal(null)
        val flat = FloatArray(bands.size * 4)
        for ((i, band) in bands.withIndex()) {
            flat[i * 4] = band.frequency.toFloat()
            flat[i * 4 + 1] = band.gain.toFloat()
            flat[i * 4 + 2] = band.q.toFloat()
            flat[i * 4 + 3] = band.filterType.code.toFloat()
        }
        return setMultibandDistBandsInternal(flat)
    }

    abstract fun setTape(enable: Boolean, wow: Float, flutter: Float, saturation: Float, bias: Float, headBump: Float, mix: Float): Boolean
    abstract fun setBalance(enable: Boolean, balance: Float, swap: Boolean, mono: Float): Boolean
    abstract fun setLufsNormalizer(enable: Boolean, target: Float, maxBoost: Float, maxCut: Float, speed: Int, peakGuard: Boolean): Boolean
    abstract fun setLoudness(enable: Boolean, mode: Int, refLevel: Float, refOffset: Float, strength: Float, bassHz: Float, bassSlope: Float, bassAmount: Float, trebleHz: Float, trebleSlope: Float, trebleAmount: Float, phon: Float, subsonic: Boolean, subsonicHz: Float, subsonicOrder: Int, subsonicQ: Float): Boolean
    /** The media volume in dB, 0 at full volume. */
    abstract fun setLoudnessVolume(volumeDb: Float): Boolean
    abstract fun setSmoothVolume(enable: Boolean, gainDb: Float): Boolean
    abstract fun setSpectralShaper(enable: Boolean, amount: Float, sensitivity: Float, lowHz: Float, highHz: Float, speed: Float, focus: Int, catchTones: Boolean, listen: Boolean, msMode: Int): Boolean
    abstract fun setVinyl(enable: Boolean, surface: Float, crackle: Float, crackleSize: Float, pops: Float, clicks: Float, sizzle: Float, hiss: Float, prickle: Float, rumble: Float, wear: Float, follow: Float, mix: Float): Boolean
    abstract fun setExciter(enable: Boolean, f1: Float, f2: Float, f3: Float, a1: Float, a2: Float, a3: Float, a4: Float, character: Int, drive: Float, mix: Float): Boolean
    abstract fun setLowEnd(enable: Boolean, subsonic: Float, weightHz: Float, weightDb: Float, mudHz: Float, mudDb: Float, mix: Float): Boolean
    /** [amounts] holds nine percentages, f/2 first, up to f/10. */
    abstract fun setSubHarmonic(enable: Boolean, amounts: FloatArray, bandHz: Float, mix: Float, outputDb: Float): Boolean
    abstract fun setTransient(enable: Boolean, freqLow: Float, freqHigh: Float, attackLow: Float, sustainLow: Float, attackMid: Float, sustainMid: Float, attackHigh: Float, sustainHigh: Float, range: Float, mix: Float): Boolean
    abstract fun setImaging(enable: Boolean, monoBelow: Float, freqLow: Float, freqMid: Float, freqHigh: Float, widthLow: Float, widthMid: Float, widthHigh: Float, mix: Float): Boolean
    abstract fun setDynamicEq(enable: Boolean, mix: Float, msMode: Int): Boolean
    protected abstract fun setDynamicEqBandsInternal(bands: FloatArray?): Boolean

    abstract fun setMaximizer(enable: Boolean, mode: Int, gain: Float, ceiling: Float, release: Float, character: Float, transient: Float, truePeak: Boolean, stereoLink: Float, oversample: Int, clipShape: Int): Boolean
    protected abstract fun setMultibandDistBandsInternal(bands: FloatArray?): Boolean
    abstract fun setMultibandDist(enable: Boolean, routing: Int, model: Int, drive: Float, bias: Float, shape: Float, bits: Float, downsample: Float, tone: Float, bandGain: Float, chorusRate: Float, chorusDepth: Float, chorusFeedback: Float, chorusSpread: Float, chorusVoices: Int, chorusMix: Float, mix: Float): Boolean
    abstract fun setEchoDelay(enable: Boolean, input: Float, time: Float, smoothing: Float, offset: Float, keepPitch: Boolean, model: Int, stereo: Float, feedback: Float, cutoff: Float, res: Float, filter: Int, smpRate: Float, bits: Float, modRate: Float, modTime: Float, modCutoff: Float, diffusion: Float, spread: Float, distMode: Int, distLevel: Float, knee: Float, symmetry: Float, tone: Float, wet: Float, dry: Float): Boolean
    abstract fun setChainOrder(order: IntArray?): Boolean

    abstract fun setSpectrumExtension(enable: Boolean, barkFreq: Float, strength: Float): Boolean
    abstract fun setReverb(enable: Boolean, preset: Int): Boolean
    abstract fun setCrossfeed(enable: Boolean, mode: Int): Boolean
    abstract fun setCrossfeedCustom(enable: Boolean, fcut: Int, feed: Int): Boolean
    abstract fun setBassBoost(enable: Boolean, maxGain: Float): Boolean
    abstract fun setStereoEnhancement(enable: Boolean, level: Float): Boolean
    abstract fun setVacuumTube(enable: Boolean, level: Float): Boolean

    protected abstract fun setMultiEqualizerInternal(enable: Boolean, filterType: Int, interpolationMode: Int, bands: DoubleArray): Boolean
    protected abstract fun setCompanderInternal(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: DoubleArray): Boolean
    protected abstract fun setVdcInternal(enable: Boolean, vdc: String): Boolean
    protected abstract fun setConvolverInternal(
        enable: Boolean,
        impulseResponse: FloatArray,
        irChannels: Int,
        irFrames: Int,
        irCrc: Int,
        irSampleRate: Int,
    ): Boolean
    abstract fun setEqPhaseMode(linearPhase: Boolean): Boolean

    protected abstract fun setGraphicEqInternal(enable: Boolean, bands: String): Boolean

    /**
     * One curve per ear. Only called when the parametric EQ actually has a band
     * assigned to a single channel; everything else keeps going through
     * [setGraphicEqInternal], so the ordinary case is untouched.
     *
     * Root mode has no way to send two curves yet, so its override folds them
     * back into one and says so rather than applying a correction meant for one
     * ear to both.
     */
    protected abstract fun setGraphicEqStereoInternal(enable: Boolean, bandsLeft: String, bandsRight: String): Boolean
    protected abstract fun setLiveprogInternal(enable: Boolean, name: String, script: String): Boolean

    protected abstract fun setLiveprogSlotInternal(slot: Int, enable: Boolean, name: String, script: String): Boolean

    // Feature support
    abstract fun supportsEelVmAccess(): Boolean
    abstract fun supportsCustomCrossfeed(): Boolean

    // EEL VM utilities
    abstract fun enumerateEelVariables(): ArrayList<EelVmVariable>
    abstract fun manipulateEelVariable(name: String, value: Float): Boolean
    abstract fun freezeLiveprogExecution(freeze: Boolean)

    protected inner class DummyCallbacks : JamesDspWrapper.JamesDspCallbacks
    {
        override fun onLiveprogOutput(message: String) {}
        override fun onLiveprogExec(id: String) {}
        override fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?) {}
        override fun onVdcParseError() {}
        override fun onConvolverParseError(errorCode: ProcessorMessage.ConvolverErrorCode) {}
    }

    companion object {
        /**
         * Values per dynamic EQ band: frequency, Q, threshold dB, ratio,
         * attack ms, release ms, range dB, mode. Mirrors
         * DYNEQ_VALUES_PER_BAND in jdsp_header.h; the two must not drift.
         */
        const val DYNEQ_VALUES_PER_BAND = 8

        private val dfMergeFreq = java.text.DecimalFormat("0.00", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ENGLISH))
        private val dfMergeGain = java.text.DecimalFormat("0.000000", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ENGLISH))
    }

    /** Pushes the user's processing order (if any) down to the engine. */
    fun applyChainOrder() {
        // V4A-only mode runs the original ViPER4Android chain. Pinned at read
        // time so the user's own order is preserved and returns untouched when
        // the mode is switched off.
        if (V4aMode.isOn(context)) {
            setChainOrder(V4aMode.v4aChainOrder)
            return
        }
        val saved = context
            .getSharedPreferences(Constants.PREF_CHAIN_ORDER, Context.MODE_MULTI_PROCESS)
            .getString(Constants.KEY_CHAIN_ORDER, null)
        // Completed first, so an effect newer than the saved list runs where it
        // belongs rather than wherever the engine would append it.
        val order = saved
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.let { ChainOrder.complete(it) }
            ?.toIntArray()
        setChainOrder(if (order == null || order.isEmpty()) null else order)
    }

}

// x1, x2, y1, y2, sideGainX, sideGainY: from the ViperFX DynamicBass presets
internal val vdynBassPresets = arrayOf(
    floatArrayOf(140f,6200f,40f,60f,10f,80f),
    floatArrayOf(180f,5800f,55f,80f,10f,70f),
    floatArrayOf(300f,5600f,60f,105f,10f,50f),
    floatArrayOf(600f,5400f,60f,105f,10f,20f),
    floatArrayOf(100f,5600f,40f,80f,50f,50f),
    floatArrayOf(1200f,6200f,40f,80f,0f,20f),
    floatArrayOf(1000f,6200f,40f,80f,0f,10f),
    floatArrayOf(800f,6200f,40f,80f,10f,0f),
    floatArrayOf(400f,6200f,40f,80f,10f,0f),
    floatArrayOf(1200f,6200f,50f,90f,15f,10f),
    floatArrayOf(1000f,6200f,50f,90f,30f,10f),
    floatArrayOf(1100f,6200f,60f,100f,20f,0f),
    floatArrayOf(1200f,6200f,50f,100f,10f,50f),
    floatArrayOf(1200f,6200f,60f,100f,0f,30f),
    floatArrayOf(1200f,6200f,40f,80f,0f,30f),
    floatArrayOf(1000f,6200f,60f,100f,0f,0f),
    floatArrayOf(1000f,6200f,60f,120f,0f,0f),
    floatArrayOf(1000f,6200f,80f,140f,0f,0f),
    floatArrayOf(800f,6200f,80f,140f,0f,0f)
)
