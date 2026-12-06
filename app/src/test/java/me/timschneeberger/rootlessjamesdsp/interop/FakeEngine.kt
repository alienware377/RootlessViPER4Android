package me.timschneeberger.rootlessjamesdsp.interop

import android.content.Context
import me.timschneeberger.rootlessjamesdsp.hrtf.BinauralSets
import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * An engine that applies nothing and writes down what it was asked to apply.
 * [calls] keeps every setter call in order, [lastArgs] the newest arguments
 * per setter, which is what the "engine state" is for the tests.
 */
class FakeEngine(context: Context) : JamesDspBaseEngine(context) {
    val calls = CopyOnWriteArrayList<String>()
    val lastArgs = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val counts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()

    /** Runs inside every setter call, so a test can act "during a sync". */
    @Volatile
    var onCall: ((String) -> Unit)? = null

    fun count(name: String) = counts[name]?.get() ?: 0

    fun clearRecords() {
        calls.clear(); lastArgs.clear(); counts.clear()
    }

    private fun rec(name: String, vararg args: Any?): Boolean {
        val line = name + args.joinToString(",", "(", ")") {
            when (it) {
                is FloatArray -> it.contentToString()
                is DoubleArray -> it.contentToString()
                is IntArray -> it.contentToString()
                else -> it.toString()
            }
        }
        calls += line
        lastArgs[name] = line
        counts.getOrPut(name) { AtomicInteger() }.incrementAndGet()
        onCall?.invoke(name)
        return true
    }

    override var enabled: Boolean = true

    /** What [beforeSync] answers, and how often it was asked. */
    @Volatile
    var syncAllowed = true
    val beforeSyncCalls = AtomicInteger()
    @Volatile
    var onBeforeSync: (() -> Unit)? = null
    override fun beforeSync(): Boolean {
        beforeSyncCalls.incrementAndGet()
        onBeforeSync?.invoke()
        return syncAllowed
    }

    override fun keyName(res: Int): String = CountingPrefsContext.idToValue[res] ?: error("no string for resource id $res")

    // The real close also posts to the main looper, which a JVM test has not got.
    override fun close() = cancelAndAwaitSyncs()

    // The real one sends a broadcast, which needs a device.
    override fun reportSampleRate(value: Float) {}

    override fun supportsEelVmAccess() = false
    override fun supportsCustomCrossfeed() = false
    override fun enumerateEelVariables(): ArrayList<EelVmVariable> = arrayListOf()
    override fun manipulateEelVariable(name: String, value: Float) = true
    override fun freezeLiveprogExecution(freeze: Boolean) {}

    override fun setBinauralInternal(enable: Boolean, amount: Float, width: Float, surround: Float, height: Float, room: Float, set: BinauralSets.ForRate?): Boolean = rec("setBinauralInternal", enable, amount, width, surround, height, room, set)
    override fun setOutputControl(threshold: Float, release: Float, postGain: Float, limiterMode: Int): Boolean = rec("setOutputControl", threshold, release, postGain, limiterMode)
    override fun setBassExciter(enable: Boolean, cutoff: Float, intensity: Float, mix: Float, band2: Boolean, cutoff2: Float, intensity2: Float, mix2: Float): Boolean = rec("setBassExciter", enable, cutoff, intensity, mix, band2, cutoff2, intensity2, mix2)
    override fun setVDynBass(enable: Boolean, gain: Float, x1: Float, x2: Float, y1: Float, y2: Float, sgx: Float, sgy: Float): Boolean = rec("setVDynBass", enable, gain, x1, x2, y1, y2, sgx, sgy)
    override fun setDiffSurround(enable: Boolean, delayLms: Float, delayRms: Float): Boolean = rec("setDiffSurround", enable, delayLms, delayRms)
    override fun setViperClarity(enable: Boolean, mode: Int, gain: Float): Boolean = rec("setViperClarity", enable, mode, gain)
    override fun setFieldSurround(enable: Boolean, strength: Float, midImage: Float): Boolean = rec("setFieldSurround", enable, strength, midImage)
    override fun setAgc(enable: Boolean, target: Float, maxBoost: Float): Boolean = rec("setAgc", enable, target, maxBoost)
    override fun setHpSurround(enable: Boolean, strength: Float, room: Float): Boolean = rec("setHpSurround", enable, strength, room)
    override fun setFetComp(enable: Boolean, threshold: Float, ratio: Float, attack: Float, release: Float, makeup: Float): Boolean = rec("setFetComp", enable, threshold, ratio, attack, release, makeup)
    override fun setCure(enable: Boolean, level: Int): Boolean = rec("setCure", enable, level)
    override fun setViperBass(enable: Boolean, mode: Int, freq: Float, gain: Float): Boolean = rec("setViperBass", enable, mode, freq, gain)
    override fun setVReverb(enable: Boolean, model: Int, room: Float, damp: Float, width: Float, predelay: Float, decay: Float, diffusion: Float, mod: Float, bass: Float, er: Float, wet: Float, dry: Float): Boolean = rec("setVReverb", enable, model, room, damp, width, predelay, decay, diffusion, mod, bass, er, wet, dry)
    override fun setSpeakerOpt(enable: Boolean, strength: Float): Boolean = rec("setSpeakerOpt", enable, strength)
    override fun setPitchShift(enable: Boolean, semitones: Float, mix: Float, mode: Int): Boolean = rec("setPitchShift", enable, semitones, mix, mode)
    override fun setTape(enable: Boolean, wow: Float, flutter: Float, saturation: Float, bias: Float, headBump: Float, mix: Float): Boolean = rec("setTape", enable, wow, flutter, saturation, bias, headBump, mix)
    override fun setBalance(enable: Boolean, balance: Float, swap: Boolean, mono: Float): Boolean = rec("setBalance", enable, balance, swap, mono)
    override fun setLufsNormalizer(enable: Boolean, target: Float, maxBoost: Float, maxCut: Float, speed: Int, peakGuard: Boolean): Boolean = rec("setLufsNormalizer", enable, target, maxBoost, maxCut, speed, peakGuard)
    override fun setLoudness(enable: Boolean, mode: Int, refLevel: Float, refOffset: Float, strength: Float, bassHz: Float, bassSlope: Float, bassAmount: Float, trebleHz: Float, trebleSlope: Float, trebleAmount: Float, phon: Float, subsonic: Boolean, subsonicHz: Float, subsonicOrder: Int, subsonicQ: Float): Boolean = rec("setLoudness", enable, mode, refLevel, refOffset, strength, bassHz, bassSlope, bassAmount, trebleHz, trebleSlope, trebleAmount, phon, subsonic, subsonicHz, subsonicOrder, subsonicQ)
    override fun setLoudnessVolume(volumeDb: Float): Boolean = rec("setLoudnessVolume", volumeDb)
    override fun setSmoothVolume(enable: Boolean, gainDb: Float): Boolean = rec("setSmoothVolume", enable, gainDb)
    override fun setSpectralShaper(enable: Boolean, amount: Float, sensitivity: Float, lowHz: Float, highHz: Float, speed: Float, focus: Int, catchTones: Boolean, listen: Boolean, msMode: Int): Boolean = rec("setSpectralShaper", enable, amount, sensitivity, lowHz, highHz, speed, focus, catchTones, listen, msMode)
    override fun setVinyl(enable: Boolean, surface: Float, crackle: Float, crackleSize: Float, pops: Float, clicks: Float, sizzle: Float, hiss: Float, prickle: Float, rumble: Float, wear: Float, follow: Float, mix: Float): Boolean = rec("setVinyl", enable, surface, crackle, crackleSize, pops, clicks, sizzle, hiss, prickle, rumble, wear, follow, mix)
    override fun setExciter(enable: Boolean, f1: Float, f2: Float, f3: Float, a1: Float, a2: Float, a3: Float, a4: Float, character: Int, drive: Float, mix: Float): Boolean = rec("setExciter", enable, f1, f2, f3, a1, a2, a3, a4, character, drive, mix)
    override fun setLowEnd(enable: Boolean, subsonic: Float, weightHz: Float, weightDb: Float, mudHz: Float, mudDb: Float, mix: Float): Boolean = rec("setLowEnd", enable, subsonic, weightHz, weightDb, mudHz, mudDb, mix)
    override fun setSubHarmonic(enable: Boolean, amounts: FloatArray, bandHz: Float, mix: Float, outputDb: Float): Boolean = rec("setSubHarmonic", enable, amounts, bandHz, mix, outputDb)
    override fun setTransient(enable: Boolean, freqLow: Float, freqHigh: Float, attackLow: Float, sustainLow: Float, attackMid: Float, sustainMid: Float, attackHigh: Float, sustainHigh: Float, range: Float, mix: Float): Boolean = rec("setTransient", enable, freqLow, freqHigh, attackLow, sustainLow, attackMid, sustainMid, attackHigh, sustainHigh, range, mix)
    override fun setImaging(enable: Boolean, monoBelow: Float, freqLow: Float, freqMid: Float, freqHigh: Float, widthLow: Float, widthMid: Float, widthHigh: Float, mix: Float): Boolean = rec("setImaging", enable, monoBelow, freqLow, freqMid, freqHigh, widthLow, widthMid, widthHigh, mix)
    override fun setDynamicEq(enable: Boolean, mix: Float, msMode: Int): Boolean = rec("setDynamicEq", enable, mix, msMode)
    override fun setDynamicEqBandsInternal(bands: FloatArray?): Boolean = rec("setDynamicEqBandsInternal", bands)
    override fun setMaximizer(enable: Boolean, mode: Int, gain: Float, ceiling: Float, release: Float, character: Float, transient: Float, truePeak: Boolean, stereoLink: Float, oversample: Int, clipShape: Int): Boolean = rec("setMaximizer", enable, mode, gain, ceiling, release, character, transient, truePeak, stereoLink, oversample, clipShape)
    override fun setMultibandDistBandsInternal(bands: FloatArray?): Boolean = rec("setMultibandDistBandsInternal", bands)
    override fun setMultibandDist(enable: Boolean, routing: Int, model: Int, drive: Float, bias: Float, shape: Float, bits: Float, downsample: Float, tone: Float, bandGain: Float, chorusRate: Float, chorusDepth: Float, chorusFeedback: Float, chorusSpread: Float, chorusVoices: Int, chorusMix: Float, mix: Float): Boolean = rec("setMultibandDist", enable, routing, model, drive, bias, shape, bits, downsample, tone, bandGain, chorusRate, chorusDepth, chorusFeedback, chorusSpread, chorusVoices, chorusMix, mix)
    override fun setEchoDelay(enable: Boolean, input: Float, time: Float, smoothing: Float, offset: Float, keepPitch: Boolean, model: Int, stereo: Float, feedback: Float, cutoff: Float, res: Float, filter: Int, smpRate: Float, bits: Float, modRate: Float, modTime: Float, modCutoff: Float, diffusion: Float, spread: Float, distMode: Int, distLevel: Float, knee: Float, symmetry: Float, tone: Float, wet: Float, dry: Float): Boolean = rec("setEchoDelay", enable, input, time, smoothing, offset, keepPitch, model, stereo, feedback, cutoff, res, filter, smpRate, bits, modRate, modTime, modCutoff, diffusion, spread, distMode, distLevel, knee, symmetry, tone, wet, dry)
    override fun setChainOrder(order: IntArray?): Boolean = rec("setChainOrder", order)
    override fun setSpectrumExtension(enable: Boolean, barkFreq: Float, strength: Float): Boolean = rec("setSpectrumExtension", enable, barkFreq, strength)
    override fun setReverb(enable: Boolean, preset: Int): Boolean = rec("setReverb", enable, preset)
    override fun setCrossfeed(enable: Boolean, mode: Int): Boolean = rec("setCrossfeed", enable, mode)
    override fun setCrossfeedCustom(enable: Boolean, fcut: Int, feed: Int): Boolean = rec("setCrossfeedCustom", enable, fcut, feed)
    override fun setBassBoost(enable: Boolean, maxGain: Float): Boolean = rec("setBassBoost", enable, maxGain)
    override fun setStereoEnhancement(enable: Boolean, level: Float): Boolean = rec("setStereoEnhancement", enable, level)
    override fun setVacuumTube(enable: Boolean, level: Float): Boolean = rec("setVacuumTube", enable, level)
    override fun setMultiEqualizerInternal(enable: Boolean, filterType: Int, interpolationMode: Int, bands: DoubleArray): Boolean = rec("setMultiEqualizerInternal", enable, filterType, interpolationMode, bands)
    override fun setCompanderInternal(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: DoubleArray): Boolean = rec("setCompanderInternal", enable, timeConstant, granularity, tfTransforms, bands)
    override fun setVdcInternal(enable: Boolean, vdc: String): Boolean = rec("setVdcInternal", enable, vdc)
    override fun setConvolverInternal(enable: Boolean, impulseResponse: FloatArray, irChannels: Int, irFrames: Int, irCrc: Int, irSampleRate: Int): Boolean = rec("setConvolverInternal", enable, impulseResponse, irChannels, irFrames, irCrc, irSampleRate)
    override fun setEqPhaseMode(linearPhase: Boolean): Boolean = rec("setEqPhaseMode", linearPhase)
    override fun setGraphicEqInternal(enable: Boolean, bands: String): Boolean = rec("setGraphicEqInternal", enable, bands)
    override fun setGraphicEqStereoInternal(enable: Boolean, bandsLeft: String, bandsRight: String): Boolean = rec("setGraphicEqStereoInternal", enable, bandsLeft, bandsRight)
    override fun setLiveprogInternal(enable: Boolean, name: String, script: String): Boolean = rec("setLiveprogInternal", enable, name, script)
    override fun setLiveprogSlotInternal(slot: Int, enable: Boolean, name: String, script: String): Boolean = rec("setLiveprogSlotInternal", slot, enable, name, script)
}
