package me.timschneeberger.rootlessjamesdsp.interop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.audiofx.AudioEffect
import android.media.audiofx.AudioEffectHidden
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.getParameterInt
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameter
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameterCharBuffer
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameterFloatArray
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameterIntArray
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameterImpulseResponseBuffer
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.crc
import me.timschneeberger.rootlessjamesdsp.utils.extensions.toShort
import timber.log.Timber
import java.util.UUID
import kotlin.math.roundToInt

class JamesDspRemoteEngine(
    context: Context,
    val sessionId: Int,
    val priority: Int,
    callbacks: JamesDspWrapper.JamesDspCallbacks? = null,
) : JamesDspBaseEngine(context, callbacks) {

    @Volatile private var convolverSampleRate = 0
    /** Rate the head set on the effect was made for; 0 while none is. */
    @Volatile private var binauralSampleRate = 0

    /** What the switch was last set to, so an effect made again can be put back the way it was. */
    @Volatile private var wantEnabled = false

    /*
     * Asked for on the main thread, done at the start of the next sync: that
     * runs off the main thread with the sync lock held, which is where the
     * effect may be replaced and the cache emptied without racing a sync.
     */
    @Volatile private var rebootRequested = false
    @Volatile private var cacheResetRequested = false

    /** Set while a sample rate check waits its turn, so a burst of playback events costs one. */
    private val rateCheckQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Constants.ACTION_SAMPLE_RATE_UPDATED -> syncWithPreferences(arrayOf(Constants.PREF_CONVOLVER, Constants.PREF_BINAURAL))
                Constants.ACTION_BINAURAL_SET_READY -> syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
                Constants.ACTION_PREFERENCES_UPDATED -> syncWithPreferences()
                Constants.ACTION_ASSETS_INSTALLED -> syncWithPreferences(Constants.LIBRARY_NAMESPACES)
                Constants.ACTION_SERVICE_RELOAD_LIVEPROG -> reloadLiveprog(intent.getStringExtra(Constants.EXTRA_LIVEPROG_FILE))
                Constants.ACTION_SERVICE_HARD_REBOOT_CORE -> { rebootRequested = true; syncWithPreferences() }
                Constants.ACTION_SERVICE_SOFT_REBOOT_CORE -> { cacheResetRequested = true; syncWithPreferences() }
            }
        }
    }

    private val slot = EffectSlot<AudioEffectHidden> { it.release() }.also { it.install(createEffect()) }

    val effect: AudioEffectHidden?
        get() = slot.current

    override var enabled: Boolean
        set(value) {
            wantEnabled = value
            try { effect?.enabled = value }
            catch (ex: IllegalStateException) { Timber.w(ex, "Could not switch the effect to $value") }
        }
        get() = effect?.enabled ?: false

    override var sampleRate: Float
        get() {
            val rate = effect.getParameterInt(20001)?.toFloat() ?: -0f
            // Every sync reads this, and the rest of the app only needs to
            // hear when it is not what it was last told.
            if (announcedRate.shouldAnnounce(rate)) super.sampleRate = rate
            return rate
        }
        set(_){}

    init {
        syncWithPreferences()

        val filter = IntentFilter()
        filter.addAction(Constants.ACTION_PREFERENCES_UPDATED)
        filter.addAction(Constants.ACTION_ASSETS_INSTALLED)
        filter.addAction(Constants.ACTION_SAMPLE_RATE_UPDATED)
        filter.addAction(Constants.ACTION_BINAURAL_SET_READY)
        filter.addAction(Constants.ACTION_SERVICE_RELOAD_LIVEPROG)
        filter.addAction(Constants.ACTION_SERVICE_HARD_REBOOT_CORE)
        filter.addAction(Constants.ACTION_SERVICE_SOFT_REBOOT_CORE)
        context.registerLocalReceiver(broadcastReceiver, filter)
        attachSmoothVolume()
    }

    private fun createEffect(): AudioEffectHidden {
        return try {
            AudioEffectHidden(EFFECT_TYPE_CUSTOM, EFFECT_JAMESDSP, priority, sessionId)
        } catch (e: Exception) {
            Timber.e("Failed to create JamesDSP effect")
            Timber.e(e)
            // The module may be gone, or have switched itself off.
            invalidateInstalledEngine()
            throw IllegalStateException(e)
        }
    }

    private fun checkEngine() {
        if (!isPidValid) {
            // Closed while this ran: the effect was released on purpose.
            if (slot.closed) return
            Timber.e("PID ($pid) for session $sessionId invalid. Engine probably crashed or detached.")
            toastFromAnyThread("Engine crashed. Rebooting JamesDSP.")
            rebootEngine()
        }

        if (isSampleRateAbnormal) {
            if (slot.closed) return
            Timber.e("PID ($pid) for session $sessionId invalid. Engine crashed.")
            toastFromAnyThread("Abnormal sampling rate. Rebooting JamesDSP.")
            rebootEngine()
        }
    }

    private fun toastFromAnyThread(message: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post { context.toast(message, false) }
    }

    /**
     * Makes the effect again. Only runs inside a sync (see [beforeSync]).
     *
     * The new instance has nothing: no settings, no payloads, and it is
     * switched off. So it is switched on the way the old one was, and the
     * cache of what was sent is emptied, so the sync that follows sends every
     * card and not only the ones that changed since the last one.
     *
     * close() runs on another thread and may come at any point. The effect
     * is only installed, and smooth volume only attached, while the slot is
     * held against it; if it came first, the new effect is released again.
     */
    private fun rebootEngine() {
        if (!slot.releaseCurrent()) return
        val fresh = try {
            createEffect()
        } catch (ex: IllegalStateException) {
            Timber.e("Failed to re-instantiate JamesDSP effect")
            Timber.e(ex.cause)
            // Nothing processes this session any more; it must not keep
            // smooth volume holding.
            detachSmoothVolume()
            return
        }
        val installed = slot.install(fresh) {
            try {
                it.enabled = wantEnabled
            } catch (ex: IllegalStateException) {
                Timber.w(ex, "Could not switch the new effect to $wantEnabled")
            }
            forgetSmoothVolume()
            attachSmoothVolume()
        }
        if (!installed) return
        clearCache()
        // The module may have been replaced under a restarted audio HAL.
        invalidateInstalledEngine()
    }

    /**
     * The checks that read from the effect (two binder calls) and the reboot
     * itself used to run on the caller's thread, which is the main thread for
     * every preference change and so for every tick of a slider. They run
     * here instead, where a wait for the effect lock costs nothing.
     */
    override fun beforeSync(): Boolean {
        if (slot.closed) return false
        if (cacheResetRequested) {
            cacheResetRequested = false
            clearCache()
        }
        if (rebootRequested) {
            rebootRequested = false
            rebootEngine()
        } else if (effect != null) {
            checkEngine()
        }
        return effect != null && !slot.closed
    }

    override fun syncWithPreferences(forceUpdateNamespaces: Array<String>?) {
        // A reboot is the one request that can bring a missing effect back.
        if(effect == null && !rebootRequested) {
            Timber.d("Rejecting update due to disposed engine")
            return
        }

        super.syncWithPreferences(forceUpdateNamespaces)
    }

    override fun close() {
        // First, so a sync that is running stops making effects for this engine.
        slot.close()
        context.unregisterLocalReceiver(broadcastReceiver)
        super.close()
        // That told the app the rate is 0; the next read has to say it again.
        announcedRate.forget()
    }

    override fun setBassExciter(enable: Boolean, cutoff: Float, intensity: Float, mix: Float, band2: Boolean, cutoff2: Float, intensity2: Float, mix2: Float): Boolean =
        sendForkEffect(PARAM_BASS_EXCITER, enable,
            floatArrayOf(cutoff, intensity, mix, if (band2) 1f else 0f, cutoff2, intensity2, mix2))

    override fun setVDynBass(enable: Boolean, gain: Float, x1: Float, x2: Float, y1: Float, y2: Float, sgx: Float, sgy: Float): Boolean =
        sendForkEffect(PARAM_VDYN_BASS, enable, floatArrayOf(gain, x1, x2, y1, y2, sgx, sgy))

    override fun setDiffSurround(enable: Boolean, delayLms: Float, delayRms: Float): Boolean =
        sendForkEffect(PARAM_DIFF_SURROUND, enable, floatArrayOf(delayLms, delayRms))

    override fun setViperClarity(enable: Boolean, mode: Int, gain: Float): Boolean =
        sendForkEffect(PARAM_CLARITY, enable, floatArrayOf(mode.toFloat(), gain))

    override fun setFieldSurround(enable: Boolean, strength: Float, midImage: Float): Boolean =
        sendForkEffect(PARAM_FIELD_SURROUND, enable, floatArrayOf(strength, midImage))

    override fun setAgc(enable: Boolean, target: Float, maxBoost: Float): Boolean =
        sendForkEffect(PARAM_AGC, enable, floatArrayOf(target, maxBoost))

    override fun setHpSurround(enable: Boolean, strength: Float, room: Float): Boolean =
        sendForkEffect(PARAM_HP_SURROUND, enable, floatArrayOf(strength, room))

    override fun setFetComp(enable: Boolean, threshold: Float, ratio: Float, attack: Float, release: Float, makeup: Float): Boolean =
        sendForkEffect(PARAM_FET_COMP, enable, floatArrayOf(threshold, ratio, attack, release, makeup))

    override fun setCure(enable: Boolean, level: Int): Boolean =
        sendForkEffect(PARAM_CURE, enable, floatArrayOf(level.toFloat()))

    override fun setViperBass(enable: Boolean, mode: Int, freq: Float, gain: Float): Boolean =
        sendForkEffect(PARAM_VIPER_BASS, enable, floatArrayOf(mode.toFloat(), freq, gain))

    override fun setVReverb(enable: Boolean, model: Int, room: Float, damp: Float,
                            width: Float, predelay: Float, decay: Float, diffusion: Float,
                            mod: Float, bass: Float, er: Float, wet: Float, dry: Float): Boolean =
        sendForkEffect(PARAM_VREVERB, enable, floatArrayOf(
            model.toFloat(), room, damp, width, predelay, decay,
            diffusion, mod, bass, er, wet, dry))

    override fun setSpeakerOpt(enable: Boolean, strength: Float): Boolean =
        sendForkEffect(PARAM_SPEAKER_OPT, enable, floatArrayOf(strength))

    override fun setMaximizer(enable: Boolean, mode: Int, gain: Float, ceiling: Float, release: Float, character: Float, transient: Float, truePeak: Boolean, stereoLink: Float, oversample: Int, clipShape: Int): Boolean =
        sendForkEffect(PARAM_MAXIMIZER, enable, floatArrayOf(
            mode.toFloat(), gain, ceiling, release, character, transient,
            if (truePeak) 1f else 0f, stereoLink, oversample.toFloat(),
            clipShape.toFloat()))

    // Not wired up in root mode yet: the HAL library does link
    // multibandDist.c (it is built from the same sources as the app), but
    // EffectParams.h has no id for it, so these succeed without doing
    // anything rather than reporting a failure the user cannot act on.
    /**
     * Held until the switch arrives. The system effect takes one array per
     * effect, so the bands and the mix travel together rather than as two
     * calls that could be interleaved with anything else.
     */
    private var pendingDyneqBands: FloatArray? = null
    private var pendingMbdBands: FloatArray? = null

    override fun setTape(enable: Boolean, wow: Float, flutter: Float, saturation: Float, bias: Float, headBump: Float, mix: Float): Boolean =
        sendForkEffect(PARAM_TAPE, enable, floatArrayOf(wow, flutter, saturation, bias, headBump, mix))

    override fun setBalance(enable: Boolean, balance: Float, swap: Boolean, mono: Float): Boolean =
        sendForkEffect(PARAM_BALANCE, enable, floatArrayOf(balance, if (swap) 1f else 0f, mono))

    override fun setLufsNormalizer(enable: Boolean, target: Float, maxBoost: Float, maxCut: Float, speed: Int, peakGuard: Boolean): Boolean =
        sendForkEffect(PARAM_LUFS, enable, floatArrayOf(target, maxBoost, maxCut, speed.toFloat(), if (peakGuard) 1f else 0f))

    override fun setLoudness(enable: Boolean, mode: Int, refLevel: Float, refOffset: Float, strength: Float, bassHz: Float, bassSlope: Float, bassAmount: Float, trebleHz: Float, trebleSlope: Float, trebleAmount: Float, phon: Float, subsonic: Boolean, subsonicHz: Float, subsonicOrder: Int, subsonicQ: Float): Boolean =
        sendForkEffect(PARAM_LOUDNESS, enable, floatArrayOf(
            mode.toFloat(), refLevel, refOffset, strength, bassHz, bassSlope, bassAmount,
            trebleHz, trebleSlope, trebleAmount, phon, if (subsonic) 1f else 0f, subsonicHz,
            subsonicOrder.toFloat(), subsonicQ))

    // The volume has no switch of its own; it goes as a single value.
    override fun setLoudnessVolume(volumeDb: Float): Boolean =
        effect.setParameterFloatArray(PARAM_LOUDNESS_VOLUME, floatArrayOf(volumeDb)) == AudioEffect.SUCCESS

    // 26032 / 26132: the level in dB, then the switch.
    override fun setSmoothVolume(enable: Boolean, gainDb: Float): Boolean =
        sendForkEffect(PARAM_SMOOTH_VOLUME, enable, floatArrayOf(gainDb))

    override fun setSpectralShaper(enable: Boolean, amount: Float, sensitivity: Float, lowHz: Float, highHz: Float, speed: Float, focus: Int, catchTones: Boolean, listen: Boolean, msMode: Int): Boolean =
        sendForkEffect(PARAM_SHAPER, enable, floatArrayOf(
            amount, sensitivity, lowHz, highHz, speed, focus.toFloat(),
            if (catchTones) 1f else 0f, if (listen) 1f else 0f, msMode.toFloat()
        ))

    /** Set once the module has shown it has no head set support (an older build). */
    private var binauralMissing = false

    override fun setBinauralInternal(
        enable: Boolean, amount: Float, width: Float, surround: Float, height: Float, room: Float,
        set: me.timschneeberger.rootlessjamesdsp.hrtf.BinauralSets.ForRate?,
    ): Boolean {
        if (enable && set != null && !binauralMissing) {
            binauralSampleRate = set.fs
            // Only a module that knows the head set can say which one it
            // holds; an older one refuses to answer, which is not a reason to
            // resend.
            val prev = effect.getParameterInt(30004)
            if (prev == null) {
                Timber.w("Binaural: the root module cannot hold a head set; not sending one")
                binauralMissing = true
            }
            Timber.i("Binaural set hash before: $prev, current: ${set.hash}")
            if (prev != null && prev != set.hash) {
                // Its own ids and buffer, so an impulse response and a head set
                // being sent at the same time cannot overwrite each other.
                effect.setParameterImpulseResponseBuffer(
                    PARAM_HRIR_PART, PARAM_HRIR_COMMIT, set.hrir, 0,
                    infoParameter = PARAM_HRIR_INFO,
                    info = intArrayOf(set.hrir.size, me.timschneeberger.rootlessjamesdsp.hrtf.BinauralSpeakers.COUNT,
                        set.taps, set.fs, set.cOff, partitionsFor(set.hrir.size)))
                effect.setParameter(PARAM_HRIR_HASH, set.hash)
            }
        } else {
            binauralSampleRate = 0
        }
        // The effect refuses the switch until a set has arrived.
        return sendForkEffect(PARAM_BINAURAL, enable && set != null, floatArrayOf(amount, width, surround, height, room))
    }

    override fun setVinyl(enable: Boolean, surface: Float, crackle: Float, crackleSize: Float, pops: Float, clicks: Float, sizzle: Float, hiss: Float, prickle: Float, rumble: Float, wear: Float, follow: Float, mix: Float): Boolean =
        sendForkEffect(PARAM_VINYL, enable, floatArrayOf(
            surface, crackle, crackleSize, pops, clicks, sizzle,
            hiss, prickle, rumble, wear, follow, mix))

    override fun setExciter(enable: Boolean, f1: Float, f2: Float, f3: Float, a1: Float, a2: Float, a3: Float, a4: Float, character: Int, drive: Float, mix: Float): Boolean =
        sendForkEffect(PARAM_EXCITER, enable, floatArrayOf(
            f1, f2, f3, a1, a2, a3, a4, character.toFloat(), drive, mix))

    override fun setLowEnd(enable: Boolean, subsonic: Float, weightHz: Float, weightDb: Float, mudHz: Float, mudDb: Float, mix: Float): Boolean =
        sendForkEffect(PARAM_LOWEND, enable, floatArrayOf(
            subsonic, weightHz, weightDb, mudHz, mudDb, mix))

    // Nine amounts, f/2 first, then the band, mix and output level: 26033.
    override fun setSubHarmonic(enable: Boolean, amounts: FloatArray, bandHz: Float, mix: Float, outputDb: Float): Boolean {
        val payload = FloatArray(SUBHARMONIC_DIVIDERS + 3)
        amounts.copyInto(payload, 0, 0, minOf(amounts.size, SUBHARMONIC_DIVIDERS))
        payload[SUBHARMONIC_DIVIDERS] = bandHz
        payload[SUBHARMONIC_DIVIDERS + 1] = mix
        payload[SUBHARMONIC_DIVIDERS + 2] = outputDb
        return sendForkEffect(PARAM_SUBHARMONIC, enable, payload)
    }

    override fun setTransient(enable: Boolean, freqLow: Float, freqHigh: Float, attackLow: Float, sustainLow: Float, attackMid: Float, sustainMid: Float, attackHigh: Float, sustainHigh: Float, range: Float, mix: Float): Boolean =
        sendForkEffect(PARAM_TRANSIENT, enable, floatArrayOf(
            freqLow, freqHigh, attackLow, sustainLow, attackMid, sustainMid,
            attackHigh, sustainHigh, range, mix))

    override fun setImaging(enable: Boolean, monoBelow: Float, freqLow: Float, freqMid: Float, freqHigh: Float, widthLow: Float, widthMid: Float, widthHigh: Float, mix: Float): Boolean =
        sendForkEffect(PARAM_IMAGING, enable, floatArrayOf(
            monoBelow, freqLow, freqMid, freqHigh, widthLow, widthMid, widthHigh, mix))

    override fun setDynamicEqBandsInternal(bands: FloatArray?): Boolean {
        pendingDyneqBands = bands
        return true
    }

    override fun setDynamicEq(enable: Boolean, mix: Float, msMode: Int): Boolean {
        val bands = pendingDyneqBands ?: FloatArray(0)
        val payload = FloatArray(3 + bands.size)
        payload[0] = mix
        payload[1] = (bands.size / JamesDspBaseEngine.DYNEQ_VALUES_PER_BAND).toFloat()
        payload[2] = msMode.toFloat()
        bands.copyInto(payload, 3)
        return sendForkEffect(PARAM_DYNAMIC_EQ, enable, payload)
    }

    override fun setMultibandDistBandsInternal(bands: FloatArray?): Boolean {
        pendingMbdBands = bands
        return true
    }

    // The bands are held until the settings follow and then go in the same
    // payload, as the dynamic EQ's do.
    override fun setMultibandDist(enable: Boolean, routing: Int, model: Int, drive: Float, bias: Float, shape: Float, bits: Float, downsample: Float, tone: Float, bandGain: Float, chorusRate: Float, chorusDepth: Float, chorusFeedback: Float, chorusSpread: Float, chorusVoices: Int, chorusMix: Float, mix: Float): Boolean {
        val bands = pendingMbdBands ?: FloatArray(0)
        val head = floatArrayOf(
            routing.toFloat(), model.toFloat(), drive, bias, shape, bits, downsample,
            tone, bandGain, chorusRate, chorusDepth, chorusFeedback, chorusSpread,
            chorusVoices.toFloat(), chorusMix, mix, (bands.size / 4).toFloat())
        return sendForkEffect(PARAM_MULTIBAND_DIST, enable, head + bands)
    }

    override fun setEchoDelay(enable: Boolean, input: Float, time: Float, smoothing: Float, offset: Float, keepPitch: Boolean, model: Int, stereo: Float, feedback: Float, cutoff: Float, res: Float, filter: Int, smpRate: Float, bits: Float, modRate: Float, modTime: Float, modCutoff: Float, diffusion: Float, spread: Float, distMode: Int, distLevel: Float, knee: Float, symmetry: Float, tone: Float, wet: Float, dry: Float): Boolean =
        sendForkEffect(PARAM_ECHO_DELAY, enable, floatArrayOf(
            input, time, smoothing, offset, if (keepPitch) 1f else 0f, model.toFloat(),
            stereo, feedback, cutoff, res, filter.toFloat(), smpRate, bits,
            modRate, modTime, modCutoff, diffusion, spread, distMode.toFloat(),
            distLevel, knee, symmetry, tone, wet, dry))

    override fun setPitchShift(enable: Boolean, semitones: Float, mix: Float, mode: Int): Boolean =
        sendForkEffect(PARAM_PITCH_SHIFT, enable, floatArrayOf(semitones, mix, mode.toFloat()))

    /**
     * Sends one fork effect: its values as a float array, then its enable flag.
     * Values go first so the effect is never switched on with stale settings.
     */
    private fun sendForkEffect(param: Int, enable: Boolean, values: FloatArray): Boolean {
        val ok = effect.setParameterFloatArray(param, values) == AudioEffect.SUCCESS
        return ok and (effect.setParameter(
            param + PARAM_FORK_ENABLE_OFFSET, (if (enable) 1 else 0).toShort()
        ) == AudioEffect.SUCCESS)
    }

    override fun setChainOrder(order: IntArray?): Boolean {
        // No order means the default one; a single -1 is the HAL's reset
        // marker.
        val payload = if (order == null || order.isEmpty()) intArrayOf(-1) else order
        return effect.setParameterIntArray(PARAM_CHAIN_ORDER, payload) == AudioEffect.SUCCESS
    }

    override fun setSpectrumExtension(enable: Boolean, barkFreq: Float, strength: Float): Boolean {
        // 26022 / 26122 in the HAL.
        return sendForkEffect(PARAM_SPECTRUM_EXT, enable, floatArrayOf(barkFreq, strength))
    }

    override fun setOutputControl(threshold: Float, release: Float, postGain: Float, limiterMode: Int): Boolean {
        // The mode goes as a fourth value; a module from before it ignores the
        // fourth value.
        return effect.setParameterFloatArray(
            1500,
            floatArrayOf(threshold, release, postGain, limiterMode.toFloat())
        ) == AudioEffect.SUCCESS
    }

    override fun setCompanderInternal(
        enable: Boolean,
        timeConstant: Float,
        granularity: Int,
        tfTransforms: Int,
        bands: DoubleArray
    ): Boolean {
        return (effect.setParameterFloatArray(
            115,
            floatArrayOf(timeConstant, granularity.toFloat(), tfTransforms.toFloat()) + bands.map { it.toFloat() }
        ) == AudioEffect.SUCCESS) and (effect.setParameter(1200, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setReverb(enable: Boolean, preset: Int): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(128, preset.toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1203, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setCrossfeed(enable: Boolean, mode: Int): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(188, mode.toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1208, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setCrossfeedCustom(enable: Boolean, fcut: Int, feed: Int): Boolean {
        throw UnsupportedOperationException()
    }

    override fun setBassBoost(enable: Boolean, maxGain: Float): Boolean {
        var ret = true
        if (enable) {
            ret = effect.setParameter(112, maxGain.roundToInt().toShort()) == AudioEffect.SUCCESS
            // 112 is whole dB only, and the slider is continuous, so 7.4 dB
            // became 7 in root mode. 26200 carries hundredths (15 dB is 1500,
            // well inside a short). Sent after 112, so a module that does not
            // know it still has the rounded value.
            ret = ret and (effect.setParameter(26200, (maxGain * 100).roundToInt().toShort()) == AudioEffect.SUCCESS)
        }
        return ret and (effect.setParameter(1201, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setStereoEnhancement(enable: Boolean, level: Float): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(137, level.roundToInt().toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1204, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setVacuumTube(enable: Boolean, level: Float): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(150, (level * 1000).roundToInt().toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1206, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setMultiEqualizerInternal(
        enable: Boolean,
        filterType: Int,
        interpolationMode: Int,
        bands: DoubleArray,
    ): Boolean {
        var ret = true

        if (enable) {
            val properties = floatArrayOf(
                filterType.toFloat(),
                if(interpolationMode == 1) 1.0f else -1.0f
            ) + bands.map { it.toFloat() }
            ret = effect.setParameterFloatArray(116, properties) == AudioEffect.SUCCESS
        }

        return ret and (effect.setParameter(1202, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setVdcInternal(enable: Boolean, vdc: String): Boolean {
        val prevCrc = this.ddcHash
        val currentCrc = vdc.crc()

        Timber.i("VDC hash before: $prevCrc, current: $currentCrc")
        if (prevCrc != currentCrc && enable) {
            effect.setParameterCharBuffer(12001, 10009, vdc, textSliceParameter())
            effect.setParameter(25001, currentCrc) // Commit hash
        }

        return effect.setParameter(1212, enable.toShort()) == AudioEffect.SUCCESS
    }

    override fun setConvolverInternal(
        enable: Boolean,
        impulseResponse: FloatArray,
        irChannels: Int,
        irFrames: Int,
        irCrc: Int,
        irSampleRate: Int,
    ): Boolean {

        convolverSampleRate = irSampleRate

        val prevCrc = this.convolverHash

        Timber.i("Convolver hash before: $prevCrc, current: $irCrc")
        if (prevCrc != irCrc && enable) {
            effect.setParameterImpulseResponseBuffer(12000, 10004, impulseResponse, irChannels)
            effect.setParameter(25003, irCrc) // Commit hash
        }

        return effect.setParameter(1205, enable.toShort()) == AudioEffect.SUCCESS
    }

    /**
     * Called on every playback change, from the main thread. Reading the rate
     * is a call into the audio server, so it is done on the sync thread, and a
     * check that is already waiting covers the ones that arrive meanwhile.
     * It also notices an effect lost to an audio server restart.
     */
    fun reloadConvolverIfSampleRateChanged() {
        if (!rateCheckQueued.compareAndSet(false, true)) return
        runOnSyncThread {
            rateCheckQueued.set(false)
            try {
                reloadForSampleRate()
            } catch (ex: Exception) {
                Timber.e(ex, "Sample rate check failed")
            }
        }
    }

    private fun reloadForSampleRate() {
        // No engine process behind the effect: the audio server restarted and
        // took the effect with it. Until now nothing noticed before the next
        // settings change, so audio played unprocessed. A sync checks the
        // engine first, makes the effect again and resends every setting.
        if (!isPidValid) {
            if (slot.closed) return
            Timber.w("Effect for session $sessionId lost its engine, recreating it")
            syncWithPreferences()
            return
        }
        val currentSampleRate = sampleRate.toInt()
        // The head set of the Binaural upmix is made for one rate too; the
        // effect plays nothing with a set for another rate until it is resent.
        if (currentSampleRate > 0 && binauralSampleRate > 0 && currentSampleRate != binauralSampleRate) {
            Timber.i("Binaural set rate changed from ${binauralSampleRate}Hz to ${currentSampleRate}Hz")
            syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
        }
        if (currentSampleRate > 0 && currentSampleRate != convolverSampleRate) {
            Timber.i(
                "Convolver sample rate changed from ${convolverSampleRate}Hz to ${currentSampleRate}Hz"
            )
            syncWithPreferences(arrayOf(Constants.PREF_CONVOLVER))
        }
    }

    override fun setEqPhaseMode(linearPhase: Boolean): Boolean =
        effect.setParameter(PARAM_EQ_PHASE, (if (linearPhase) 1 else 0).toShort()) == AudioEffect.SUCCESS

    override fun setGraphicEqInternal(enable: Boolean, bands: String): Boolean {
        val prevCrc = this.graphicEqHash
        val currentCrc = bands.crc()

        Timber.i("GraphicEQ hash before: $prevCrc, current: $currentCrc")
        if (prevCrc != currentCrc && enable) {
            effect.setParameterCharBuffer(12001, 10006, bands, textSliceParameter())
            effect.setParameter(25000, currentCrc) // Commit hash
        }

        return effect.setParameter(1210, enable.toShort()) == AudioEffect.SUCCESS
    }

    /**
     * Root mode has no way to send two curves: the buffered payload carries one
     * string and the effect library applies it to both ears. Rather than pick a
     * side, send the left curve and say what happened, because applying a
     * correction meant for one ear to both is worse than not applying it.
     */
    override fun setGraphicEqStereoInternal(enable: Boolean, bandsLeft: String, bandsRight: String): Boolean {
        if (enable && bandsLeft != bandsRight)
            Timber.w("setGraphicEqStereo: root mode cannot carry two curves; using the left one for both ears")
        return setGraphicEqInternal(enable, bandsLeft)
    }

    override fun setLiveprogSlotInternal(slot: Int, enable: Boolean, name: String, script: String): Boolean {
        if (slot !in 1..LIVEPROG_EXTRA_SLOTS) return false
        // A module before engine v10 has no ids for cards 2 to 4. Their cards
        // are greyed out with a note to flash the module, and anything sent
        // would be dropped without a word.
        if (!EngineName.takesLiveprogSlots(installedEngineName())) return true
        if (enable) sendLiveprog(slot, name, script)
        return effect.setParameter(PARAM_LIVEPROG_ENABLE + slot, enable.toShort()) == AudioEffect.SUCCESS
    }

    override fun setLiveprogInternal(enable: Boolean, name: String, script: String): Boolean {
        if (enable) sendLiveprog(0, name, script)
        return effect.setParameter(PARAM_LIVEPROG_ENABLE, enable.toShort()) == AudioEffect.SUCCESS
    }

    /**
     * Sends a script to Liveprog [slot] (0 is the first card) unless the
     * module already holds it, then the hash the module keeps for it.
     */
    private fun sendLiveprog(slot: Int, name: String, script: String) {
        val prevCrc = liveprogHash(slot)
        val currentCrc = script.crc()
        Timber.i("Liveprog ${slot + 1} hash before: $prevCrc, current: $currentCrc")
        if (prevCrc == currentCrc) return
        effect.setParameterCharBuffer(12001, liveprogCommit(slot), script, textSliceParameter())
        effect.setParameter(liveprogHashWrite(slot), currentCrc)
        reportLiveprogResult(slot, name, currentCrc)
    }

    /**
     * Tells the screen when the module refused a script, as the rootless
     * engine does with every compile. The module keeps the hash only for a
     * script that compiled, so a different one read back means it was
     * refused, and from engine v10 the module says why.
     *
     * The parser's message with the line number stays inside the audio
     * server (a reply carries four bytes), so the editor gets the kind of
     * error but cannot mark the line. Older modules cannot say why, and
     * guessing a code would point the editor at the wrong section, so they
     * report nothing.
     */
    private fun reportLiveprogResult(slot: Int, name: String, crc: Int) {
        if (!EngineName.takesLiveprogSlots(installedEngineName())) return
        if (liveprogHash(slot) == crc) {
            // Clears what the editor marked for an earlier refusal.
            if (liveprogResults.compiled(slot)) callbacks?.onLiveprogResult(1, name, null)
            return
        }
        val rc = effect.getParameterInt(PARAM_LIVEPROG_RESULT + slot) ?: return
        Timber.w("Liveprog ${slot + 1}: the module refused '$name' ($rc)")
        if (LiveprogResultFilter.isParseError(rc) && liveprogResults.shouldReportRefusal(slot, crc))
            callbacks?.onLiveprogResult(rc, name, null)
    }

    /**
     * The id for large text parts when the installed module takes them, null
     * for the 256-byte parts every module takes. A module that does not know
     * the id would drop the parts without a word and then commit an empty
     * text, so this must be sure: only a module that says so in its name.
     */
    private fun textSliceParameter(): Int? =
        if (EngineName.takesLargeTextSlices(installedEngineName())) PARAM_TEXT_SLICE else null

    // Feature support
    override fun supportsEelVmAccess(): Boolean { return false }
    override fun supportsCustomCrossfeed(): Boolean { return false }

    // EEL VM utilities (unavailable)
    override fun enumerateEelVariables(): ArrayList<EelVmVariable> { return arrayListOf() }
    override fun manipulateEelVariable(name: String, value: Float): Boolean { return false }
    override fun freezeLiveprogExecution(freeze: Boolean) {}

    // Status
    val pid: Int
        get() = effect.getParameterInt(20002) ?: -1
    val isPidValid: Boolean
        get() = pid > 0
    val isSampleRateAbnormal: Boolean
        get() = sampleRate <= 0
    val paramCommitCount: Int
        get() = effect.getParameterInt(19998) ?: -1
    val isPresetInitialized: Boolean
        get() = paramCommitCount > 0
    val bufferLength: Int
        get() = effect.getParameterInt(19999) ?: -1
    val allocatedBlockLength: Int
        get() = effect.getParameterInt(20000) ?: -1
    val graphicEqHash: Int
        get() = effect.getParameterInt(30000) ?: -1
    val ddcHash: Int
        get() = effect.getParameterInt(30001) ?: -1
    /** The hash the module keeps for Liveprog [slot]; slots 1 to 3 need engine v10. */
    fun liveprogHash(slot: Int): Int =
        effect.getParameterInt(if (slot == 0) 30002 else 30004 + slot) ?: -1
    val convolverHash: Int
        get() = effect.getParameterInt(30003) ?: -1
    val binauralHash: Int
        get() = effect.getParameterInt(30004) ?: -1

    enum class PluginState {
        Unavailable,
        Available,
        Unsupported,
        /** Something answers to our uuid, but it is not this fork's engine. */
        Foreign,
        /**
         * This fork's engine, but a build older than the app: it works, but
         * accepts and ignores what it does not know yet (see EngineName).
         */
        Outdated;

        /** Whether the engine runs at all, outdated or not. */
        val usable get() = this == Available || this == Outdated
    }

    companion object {
        /*
         * Ids for the effects this fork adds. They sit well clear of the
         * upstream range (which tops out in the 25000s) so a stock module and
         * this one can't misread each other's parameters. Each effect sends
         * its values as one float array rather than an id per value, which
         * keeps the two sides in step: adding a parameter changes the array,
         * not the id space.
         */
        private const val PARAM_FORK_BASE = 26000
        private const val PARAM_CLARITY = PARAM_FORK_BASE + 0
        private const val PARAM_FIELD_SURROUND = PARAM_FORK_BASE + 1
        private const val PARAM_AGC = PARAM_FORK_BASE + 2
        private const val PARAM_HP_SURROUND = PARAM_FORK_BASE + 3
        private const val PARAM_FET_COMP = PARAM_FORK_BASE + 4
        private const val PARAM_CURE = PARAM_FORK_BASE + 5
        private const val PARAM_VIPER_BASS = PARAM_FORK_BASE + 6
        private const val PARAM_VREVERB = PARAM_FORK_BASE + 7
        private const val PARAM_SPEAKER_OPT = PARAM_FORK_BASE + 8
        private const val PARAM_PITCH_SHIFT = PARAM_FORK_BASE + 9
        private const val PARAM_ECHO_DELAY = PARAM_FORK_BASE + 10
        private const val PARAM_EQ_PHASE = PARAM_FORK_BASE + 11
        private const val PARAM_CHAIN_ORDER = PARAM_FORK_BASE + 12
        private const val PARAM_DYNAMIC_EQ = PARAM_FORK_BASE + 13
        private const val PARAM_IMAGING = PARAM_FORK_BASE + 14
        private const val PARAM_TRANSIENT = PARAM_FORK_BASE + 15
        private const val PARAM_LOWEND = PARAM_FORK_BASE + 16
        private const val PARAM_EXCITER = PARAM_FORK_BASE + 17
        private const val PARAM_TAPE = PARAM_FORK_BASE + 18
        private const val PARAM_MAXIMIZER = PARAM_FORK_BASE + 19
        private const val PARAM_VINYL = PARAM_FORK_BASE + 20
        private const val PARAM_BALANCE = PARAM_FORK_BASE + 21
        private const val PARAM_SPECTRUM_EXT = PARAM_FORK_BASE + 22
        private const val PARAM_SHAPER = PARAM_FORK_BASE + 23
        private const val PARAM_BINAURAL = PARAM_FORK_BASE + 24
        private const val PARAM_BASS_EXCITER = PARAM_FORK_BASE + 25
        private const val PARAM_VDYN_BASS = PARAM_FORK_BASE + 26
        private const val PARAM_DIFF_SURROUND = PARAM_FORK_BASE + 27
        private const val PARAM_MULTIBAND_DIST = PARAM_FORK_BASE + 28
        private const val PARAM_LOUDNESS = PARAM_FORK_BASE + 29
        private const val PARAM_LOUDNESS_VOLUME = PARAM_FORK_BASE + 30
        private const val PARAM_LUFS = PARAM_FORK_BASE + 31
        private const val PARAM_SMOOTH_VOLUME = PARAM_FORK_BASE + 32
        private const val PARAM_SUBHARMONIC = PARAM_FORK_BASE + 33
        private const val SUBHARMONIC_DIVIDERS = 9
        /** The head set's payload: geometry, 4096-float parts, commit, hash. */
        private const val PARAM_HRIR_INFO = 9997
        private const val PARAM_HRIR_PART = 12002
        private const val PARAM_HRIR_COMMIT = 10011
        private const val PARAM_HRIR_HASH = 25004
        /**
         * Liveprog: the switch of the first card, the result of the last
         * script per card (engine v10), and the chained cards 2 to 4, whose
         * commit, switch and hash ids follow on from the first card's.
         */
        private const val PARAM_LIVEPROG_ENABLE = 1213
        private const val PARAM_LIVEPROG_RESULT = 30010
        private const val LIVEPROG_EXTRA_SLOTS = 3
        private fun liveprogCommit(slot: Int) = if (slot == 0) 10010 else 10011 + slot
        private fun liveprogHashWrite(slot: Int) = if (slot == 0) 25002 else 25004 + slot
        /** Which refusals have been shown, for every session's engine at once. */
        private val liveprogResults = LiveprogResultFilter()
        /** A text part of any length up to 16 KB, for modules from engine v9. */
        private const val PARAM_TEXT_SLICE = 12003
        private fun partitionsFor(floats: Int) = (floats + 4095) / 4096
        /** Enable flags live one hundred above their value id. */
        private const val PARAM_FORK_ENABLE_OFFSET = 100

        private val EFFECT_TYPE_CUSTOM = UUID.fromString("f98765f4-c321-5de6-9a45-123459495ab2")
        private val EFFECT_JAMESDSP = UUID.fromString("f27317f4-c984-4de6-9a90-545759495bf2")

        /**
         * The name the installed engine reports. Asking is one call into the
         * audio server for the list and one more for every effect on the
         * phone, and the cards ask for it as they open, so a name that was
         * found is kept. A module only changes with a reboot, which restarts
         * this process; a restarted audio HAL is the other time it could, so
         * rebooting an effect asks again. Not finding it is never kept.
         */
        private val installedName = CachedLookup<String> {
            AudioEffect.queryEffects().orEmpty().firstOrNull { it.uuid == EFFECT_JAMESDSP }?.name
        }

        /** What the app was last told the engine's rate was. */
        private val announcedRate = ChangeAnnouncer()

        /** Forget the installed module's name, so the next question asks the audio server again. */
        fun invalidateInstalledEngine() = installedName.invalidate()

        /** The name the installed engine reports, null when there is none. */
        fun installedEngineName(): String? = try {
            installedName.get()
        } catch (e: Exception) {
            Timber.w(e, "installedEngineName: could not query effects")
            null
        }

        /** The version in the installed engine's name, 0 when there is none or it is not ours. */
        fun installedEngineVersion(): Int = try {
            installedName.get()?.let { EngineName.version(it) } ?: 0
        } catch (e: Exception) {
            Timber.w(e, "installedEngineVersion: could not query effects")
            0
        }

        fun isPluginInstalled(): PluginState {
            return try {
                installedName.get()
                    ?.let { name ->
                        EngineName.state(name).also {
                            if (it == PluginState.Foreign)
                                Timber.w("isPluginInstalled: a different engine answers to this uuid: '$name'")
                            if (it == PluginState.Outdated)
                                Timber.w("isPluginInstalled: the root module is older than this app: '$name'")
                        }
                    } ?: PluginState.Unavailable
            } catch (e: Exception) {
                Timber.e("isPluginInstalled: exception raised")
                Timber.e(e)
                MainApplication.instance.showAlert(
                    "Error while checking audio effect status",
                    "Unexpected error while checking whether JamesDSP's audio effect library is installed. \n\n" +
                            "Error: $e",
                )
                PluginState.Unavailable
            }
        }
    }
}
