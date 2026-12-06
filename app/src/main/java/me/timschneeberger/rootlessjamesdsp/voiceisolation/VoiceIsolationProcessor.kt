/*
 * Ported from android-realtime-voice-isolation by André Naumann
 * (https://github.com/sk2andy/android-realtime-voice-isolation), MIT licence,
 * by way of the evoeram fork of RootlessJamesDSP (GPLv3), which made it a stage of the rootless
 * playback loop. Copyright (c) 2026 André Naumann. See THIRD_PARTY_NOTICES.md for the full notice.
 */
package me.timschneeberger.rootlessjamesdsp.voiceisolation

import timber.log.Timber
import kotlin.math.log10

/**
 * The voice isolation stage for one stream at one sample rate: two channels, each with its own
 * model session, framing and mixer.
 *
 * Everything is built in the constructor, which loads the model and so belongs on a background
 * thread; the audio thread only ever calls [processFloat] or [processShort]. A model that cannot
 * be loaded throws from the constructor, and the caller carries on without the stage.
 *
 * The left channel runs on a worker thread while the caller does the right one: two inferences
 * one after the other per hop would double the time a block takes. The hand-over is a lock and a
 * counter rather than an executor, which would allocate a task per block on the audio thread.
 * A block handed to the worker is always finished, even while the stage is being closed: the
 * worker writes into the caller's buffer, and the model's session must outlive the run using it.
 */
internal class VoiceIsolationProcessor(
    val sampleRate: Int,
    createBackend: () -> EnhancerBackend,
) : AutoCloseable {
    @Volatile
    var settings: VoiceIsolationSettings = VoiceIsolationSettings()

    /** Set when a block failed; the stage then passes audio through untouched. */
    @Volatile
    var failure: Throwable? = null
        private set

    /** Called once, on the audio thread, when [failure] is first set. */
    @Volatile
    var onFailure: ((Throwable) -> Unit)? = null

    private val channels: Array<Channel>

    init {
        val built = ArrayList<Channel>(2)
        try {
            repeat(2) { built += Channel(sampleRate, createBackend()) }
        } catch (e: Throwable) {
            built.forEach { it.close() }
            throw e
        }
        channels = built.toTypedArray()
    }

    private val hopBudgetMs: Float =
        channels[0].backend.hopSize * 1000f / channels[0].backend.modelSampleRate

    /** Delay the stage adds, in milliseconds. */
    val latencyMs: Float get() = channels[0].framing.latencyMs

    private var outputPeak = 0f

    /** Blocks the worker was woken for; the rest were done on the calling thread. */
    var handedOffBlocks = 0L
        private set

    private val workerLock = Object()
    private var blockSeq = 0L
    private var doneSeq = 0L
    private var workerFailure: Throwable? = null
    /** No new block is handed over once this is set; one already handed over still runs. */
    private var workerClosed = false
    private var workerExited = false
    private var taskBuffer: FloatArray? = null
    private var taskFrames = 0
    private var taskOffset = 0
    private var taskSettings: VoiceIsolationSettings? = null

    private val worker = Thread({ workerLoop() }, "voice-isolation-left").apply {
        isDaemon = true
        start()
    }

    private fun workerLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
            // Not fatal: the channel still runs, just at normal priority.
        }
        var lastSeq = 0L
        try {
            while (true) {
                val buffer: FloatArray
                val frames: Int
                val offset: Int
                val blockSettings: VoiceIsolationSettings
                synchronized(workerLock) {
                    while (blockSeq == lastSeq) {
                        if (workerClosed) return
                        try {
                            workerLock.wait()
                        } catch (e: InterruptedException) {
                            workerClosed = true
                        }
                    }
                    lastSeq = blockSeq
                    buffer = taskBuffer ?: return
                    frames = taskFrames
                    offset = taskOffset
                    blockSettings = taskSettings ?: return
                }
                var failed: Throwable? = null
                try {
                    channels[0].framing.process(buffer, 0, frames, offset, blockSettings)
                } catch (e: Throwable) {
                    failed = e
                }
                // Always report done, so a failure here cannot leave the audio thread waiting.
                synchronized(workerLock) {
                    if (failed != null) workerFailure = failed
                    doneSeq = lastSeq
                    workerLock.notifyAll()
                }
            }
        } finally {
            synchronized(workerLock) {
                workerExited = true
                workerLock.notifyAll()
            }
        }
    }

    /** Processes [frames] interleaved stereo frames of [buffer] from [offset], in place. */
    fun processFloat(buffer: FloatArray, offset: Int, frames: Int) {
        if (failure != null || frames <= 0) return
        synchronized(this) {
            if (failure != null) return
            runBlock(buffer, offset, frames)
        }
    }

    /**
     * As [processFloat], for 16-bit samples: [frames] frames of [buffer] from [offset] go through
     * the stage into [output] from its start. They stay floats so that what comes next can still
     * catch a boosted voice above full scale. Returns false when the stage did not run, and
     * [output] then holds nothing of use.
     */
    fun processShort(buffer: ShortArray, offset: Int, frames: Int, output: FloatArray): Boolean {
        if (failure != null || frames <= 0) return false
        synchronized(this) {
            if (failure != null) return false
            PcmConverter.toFloatRange(buffer, output, offset, frames * 2)
            return runBlock(output, 0, frames)
        }
    }

    private fun runBlock(buffer: FloatArray, offset: Int, frames: Int): Boolean {
        val blockSettings = settings
        var failed: Throwable? = null
        if (channels[0].framing.completesHop(frames)) {
            val seq: Long
            synchronized(workerLock) {
                if (workerClosed) return false
                taskBuffer = buffer
                taskFrames = frames
                taskOffset = offset
                taskSettings = blockSettings
                seq = ++blockSeq
                workerLock.notifyAll()
            }
            handedOffBlocks++
            try {
                channels[1].framing.process(buffer, 1, frames, offset, blockSettings)
            } catch (e: Throwable) {
                failed = e
            }
            var interrupted = false
            synchronized(workerLock) {
                // Wait for the left channel even if the right one failed or the stage is closing: the
                // worker writes into the buffer the caller is about to hand on, and the next block
                // would overwrite the task while it is still inside the model. A hop takes a bounded
                // time, so an interrupt is only passed on once it is done.
                while (doneSeq < seq && !workerExited) {
                    try {
                        workerLock.wait()
                    } catch (e: InterruptedException) {
                        interrupted = true
                    }
                }
                if (failed == null) failed = workerFailure
                if (failed == null && doneSeq < seq) failed = IllegalStateException("The left channel's worker stopped")
                workerFailure = null
                taskBuffer = null
                taskSettings = null
            }
            if (interrupted) Thread.currentThread().interrupt()
        } else {
            // No hop finishes in this block, so neither channel runs the model: the work is a few
            // dozen samples of resampling, less than waking the worker and waiting for it costs.
            // The worker is idle (the last block it was given has been waited for), and the lock
            // taken on the next hand-over publishes what this thread did to the left channel.
            synchronized(workerLock) {
                if (workerClosed) return false
            }
            try {
                channels[0].framing.process(buffer, 0, frames, offset, blockSettings)
                channels[1].framing.process(buffer, 1, frames, offset, blockSettings)
            } catch (e: Throwable) {
                failed = e
            }
        }
        failed?.let {
            fail(it)
            return false
        }

        var peak = outputPeak
        for (index in offset until offset + frames * 2) {
            val sample = if (buffer[index] < 0f) -buffer[index] else buffer[index]
            if (sample > peak) peak = sample
        }
        outputPeak = peak
        return true
    }

    private fun fail(e: Throwable) {
        if (failure != null) return
        failure = e
        Timber.e(e, "Voice isolation stopped after a processing failure")
        onFailure?.invoke(e)
    }

    fun inferenceMs(): Float = channels.maxOf { it.backend.inferenceMs() }

    fun underruns(): Long = channels.sumOf { it.framing.underruns }

    fun speechDetected(): Boolean = channels.any { it.mixer.speechDetected }

    /**
     * The numbers behind [stats], read on the audio thread (a few loads, no formatting) so that
     * the line itself can be built and written somewhere else.
     */
    class Stats internal constructor(
        private val inferenceMs: Float,
        private val hopBudgetMs: Float,
        private val latencyMs: Float,
        private val speech: Boolean,
        private val peak: Float,
        private val late: Long,
    ) {
        fun format(): String =
            "voice isolation: inference %.2f ms of %.2f ms, latency %.1f ms, speech %s, out %.0f dBFS, late %d".format(
                inferenceMs, hopBudgetMs, latencyMs, speech,
                if (peak > 0f) 20f * log10(peak) else -120f, late,
            )
    }

    /** Takes the numbers for a log line and starts a new output peak. */
    fun snapshot(): Stats {
        val peak = outputPeak
        outputPeak = 0f
        return Stats(inferenceMs(), hopBudgetMs, latencyMs, speechDetected(), peak, underruns())
    }

    /** One line for the log: how close inference runs to its real-time budget, and what it does. */
    fun stats(): String = snapshot().format()

    /**
     * Lets a block in flight finish, stops the worker and frees both sessions. The worker is never
     * interrupted or given up on: closing a session under a run still using it would crash in
     * native code, so a slow hop can only make this slower.
     */
    override fun close() {
        synchronized(workerLock) {
            workerClosed = true
            workerLock.notifyAll()
        }
        synchronized(this) {
            var interrupted = false
            while (worker.isAlive) {
                try {
                    worker.join()
                } catch (e: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            channels.forEach { it.close() }
        }
    }

    private class Channel(sampleRate: Int, val backend: EnhancerBackend) : AutoCloseable {
        private val isolated = FloatArray(backend.hopSize)
        val mixer = IsolationIntensityMixer(backend.hopSize, backend.modelSampleRate)
        val framing = HopPipeline(sampleRate, backend.modelSampleRate, backend.hopSize) { dry, voice, keep, settings ->
            backend.process(dry, isolated)
            mixer.mix(dry, isolated, voice, keep, settings)
            mixer.detectedDelayHops
        }

        override fun close() = backend.close()
    }

    companion object {
        /** Two channels of the largest capture block the settings allow. */
        const val MAX_BLOCK_SAMPLES = 16384
    }
}
