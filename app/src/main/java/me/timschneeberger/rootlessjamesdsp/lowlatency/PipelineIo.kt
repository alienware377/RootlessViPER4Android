package me.timschneeberger.rootlessjamesdsp.lowlatency

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Process
import me.timschneeberger.rootlessjamesdsp.smoothvolume.RootlessOutputLag
import timber.log.Timber
import kotlin.math.min

/**
 * The capture reads and output writes of the rootless processing thread.
 *
 * With [plan] null it does exactly what the thread always did (one blocking read, one
 * blocking write) and only keeps count so the delay can be measured. With a plan
 * it runs the low latency pipeline: small reads, a small output queue that is
 * filled on purpose and tuned by [QueueGovernor], and a resync when the thread
 * was away so long that the capture buffer is full of old audio.
 *
 * The capture comes from an AudioRecord (screen capture) or from the Shizuku
 * pipe. Only the AudioRecord has capture timestamps and a buffer of known size,
 * so only it gets the capture side of the delay figure and the resync. The pipe
 * reader already skips ahead when too much is waiting (it can see the pipe's
 * fill level exactly, which a timing guess cannot), so it owns that job there.
 *
 * Used from the processing thread only.
 */
class PipelineIo(
    private val sampleRate: Int,
    private val plan: LowLatencyPlan?,
    private val outputLag: RootlessOutputLag.Probe,
    private val tap: OutputTap? = null,
) {
    /** Gets every block that is written to the track, after any trimming and without the cushion silence. */
    interface OutputTap {
        fun tap(buffer: FloatArray, offset: Int, length: Int)
        fun tap(buffer: ShortArray, offset: Int, length: Int)
    }

    private val lowLatency = plan != null
    private val governor = plan?.let { QueueGovernor(it) }
    private val decision = QueueGovernor.Decision()
    private val jitter = ArrivalJitter()

    private val silenceChunk = (plan?.blockFrames ?: 0) * 2
    private val silenceShort = ShortArray(silenceChunk)
    private val silenceFloat = FloatArray(silenceChunk)

    // Capture side
    private var capture: AudioRecord? = null
    private var framesRead = 0L
    private var lastReadEndNs = 0L
    private var captureBufferFrames = 0
    private var drainLimit = 0
    private var captureSettleUntilNs = 0L
    private var pipeSource: Any? = null
    // What the pipe reader saw behind the last block, for the capture side of the delay figure
    private var pipeBacklogFrames = -1
    private var pipeChunkFrames = 0
    private var resyncs = 0
    private var skippedFrames = 0L

    // Output side
    private var framesWritten = 0L
    // The 32 bit head position, followed as a 64 bit count so a wrap after a day or so is not mistaken for a restart.
    private var lastHead = 0
    private var headPlayed = 0L
    private var startPending = false
    private var trackSettleUntilNs = 0L
    private var appliedBufferFrames = 0
    private var trackCapacityFrames = 0
    private var fastTrack = false

    // Measuring
    private val recordStamp = AudioTimestamp()
    private val trackStamp = AudioTimestamp()
    private var lastSampleNs = 0L
    private var samples = 0
    private var captureAvgMs = Double.NaN
    private var outputAvgMs = Double.NaN

    /** Call first thing on the processing thread. */
    fun onThreadStart() {
        if (!lowLatency) return
        // Late blocks are what costs dropouts here, so ask for the audio priority.
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (ex: Exception) {
            Timber.w(ex, "Could not raise the audio thread priority")
        }
    }

    /** Call once for each new output track, before it is first used. */
    fun trackBuilt(track: AudioTrack) {
        trackCapacityFrames = track.bufferCapacityInFrames
        fastTrack = track.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
        val gov = governor
        if (gov != null) {
            applyBufferSize(track, gov.bufferFrames)
        }
        Timber.d("lowlat: output track buffer=${track.bufferSizeInFrames} capacity=$trackCapacityFrames " +
                "fastPath=$fastTrack lowLatency=$lowLatency")
    }

    private fun applyBufferSize(track: AudioTrack, wanted: Int) {
        val target = min(wanted, trackCapacityFrames.takeIf { it > 0 } ?: wanted)
        if (target == appliedBufferFrames) return
        val got = track.setBufferSizeInFrames(target)
        appliedBufferFrames = if (got > 0) got else target
    }

    // Capture

    /** Starts (or restarts) the recorder; the frame count and timing start over with it. */
    fun startCapture(recorder: AudioRecord) {
        recorder.startRecording()
        capture = recorder
        pipeSource = null
        framesRead = 0
        lastReadEndNs = 0
        jitter.reset()
        captureSettleUntilNs = System.nanoTime() + SETTLE_NS
        captureBufferFrames = maxOf(recorder.bufferSizeInFrames, plan?.captureFrames ?: 0)
        val block = plan?.blockFrames ?: 0
        drainLimit = if (block > 0) captureBufferFrames / block + 2 else 0
        Timber.d("lowlat: capture buffer=${recorder.bufferSizeInFrames} frames")
    }

    /**
     * Counts a block that came from the Shizuku pipe. The frame count and the
     * jitter timing start over whenever [source] is a new pipe.
     *
     * The pipe reader owns the backlog of old input and skips ahead by itself;
     * [skippedFrames] is what it dropped just before this block. After such a
     * skip the old timing and the output queue's recent history describe
     * audio that is gone, so both are cleared and the output side does not
     * cut more on top of what the reader already cut.
     *
     * [backlogFrames] is how much audio the pipe held behind this block (-1 when
     * unknown) and [chunkFrames] how much the helper writes at a time. The pipe
     * has no capture timestamps, so these stand in for them in the delay figure.
     */
    fun readFromPipe(
        source: Any, frames: Int, skippedFrames: Long = 0,
        backlogFrames: Int = -1, chunkFrames: Int = 0,
    ) {
        val now = System.nanoTime()
        if (source !== pipeSource) {
            pipeSource = source
            capture = null
            framesRead = 0
            jitter.reset()
        }
        framesRead += frames + skippedFrames
        pipeBacklogFrames = backlogFrames
        pipeChunkFrames = chunkFrames
        if (skippedFrames > 0) {
            jitter.reset()
            governor?.noteInputSkip(now / 1_000_000L)
        }
        if (lowLatency) jitter.add(now, framesRead, sampleRate)
        lastReadEndNs = now
    }

    fun read(recorder: AudioRecord, buffer: ShortArray): Int =
        readBlock(buffer.size) { mode -> recorder.read(buffer, 0, buffer.size, mode) }

    fun read(recorder: AudioRecord, buffer: FloatArray): Int =
        readBlock(buffer.size) { mode -> recorder.read(buffer, 0, buffer.size, mode) }

    private inline fun readBlock(length: Int, pull: (Int) -> Int): Int {
        val before = System.nanoTime()
        val away = if (lastReadEndNs != 0L) before - lastReadEndNs else 0L
        var n = pull(AudioRecord.READ_BLOCKING)
        if (n > 0) framesRead += n / 2

        val gov = governor
        if (gov != null && n > 0 && away > LowLatencyPlan.stallThresholdNs(sampleRate, captureBufferFrames, gov.bufferFrames)) {
            // The thread was away for longer than the capture buffer holds, so what is
            // waiting there is old. The output ran dry meanwhile, so skipping it costs
            // nothing that was not already lost, and keeps the delay from staying up.
            skippedFrames += n / 2
            var loops = 0
            var drained: Int
            do {
                drained = pull(AudioRecord.READ_NON_BLOCKING)
                if (drained > 0) {
                    framesRead += drained / 2
                    skippedFrames += drained / 2
                }
                loops++
            } while (drained == length && loops < drainLimit)
            n = pull(AudioRecord.READ_BLOCKING)
            if (n > 0) framesRead += n / 2
            resyncs++
            // The frames that overflowed during the stall are gone, so the arrival timing
            // jumped by the stall, and the stall is what made the track run dry. Neither
            // says anything about how big the cushion should be.
            jitter.reset()
            gov.noteInputSkip(System.nanoTime() / 1_000_000L)
            Timber.d("lowlat: resync after ${away / 1_000_000} ms away, skipped $skippedFrames frames so far")
        }

        val after = System.nanoTime()
        if (lowLatency && n > 0) jitter.add(after, framesRead, sampleRate)
        lastReadEndNs = after
        return n
    }

    // Output

    /** Replaces starting the track. In low latency mode it starts with the next write. */
    fun playTrack(track: AudioTrack) {
        if (lowLatency) {
            startPending = true
            return
        }
        beginTrackCount(track)
        track.play()
    }

    private fun beginTrackCount(track: AudioTrack) {
        outputLag.restarted()
        framesWritten = 0
        lastHead = track.playbackHeadPosition
        headPlayed = 0
        trackSettleUntilNs = System.nanoTime() + SETTLE_NS
    }

    fun write(track: AudioTrack, buffer: ShortArray) =
        writeBlock(
            track, buffer.size,
            { offset, length, mode -> track.write(buffer, offset, length, mode) },
            { length -> track.write(silenceShort, 0, length, AudioTrack.WRITE_NON_BLOCKING) },
            { offset, length -> tap?.tap(buffer, offset, length) },
        )

    fun write(track: AudioTrack, buffer: FloatArray) =
        writeBlock(
            track, buffer.size,
            { offset, length, mode -> track.write(buffer, offset, length, mode) },
            { length -> track.write(silenceFloat, 0, length, AudioTrack.WRITE_NON_BLOCKING) },
            { offset, length -> tap?.tap(buffer, offset, length) },
        )

    private inline fun writeBlock(
        track: AudioTrack,
        samples: Int,
        data: (Int, Int, Int) -> Int,
        silence: (Int) -> Int,
        tapBlock: (Int, Int) -> Unit,
    ) {
        val gov = governor
        if (gov == null) {
            tapBlock(0, samples)
            val n = data(0, samples, AudioTrack.WRITE_BLOCKING)
            if (n > 0) wrote(track, n / 2)
            maybeSample(track)
            return
        }

        val frames = samples / 2
        val starting = startPending
        var skip = 0
        if (starting) {
            // The track is stopped, so the cushion and the first block queue up before it plays.
            beginTrackCount(track)
            gov.restart()
            applyBufferSize(track, gov.bufferFrames)
            putSilence(track, gov.marginFrames, silence)
        } else {
            val now = System.nanoTime() / 1_000_000L
            gov.onBlock(now, queueLevel(track), track.underrunCount, frames, jitter.jitterFrames(sampleRate), decision)
            if (decision.silenceFrames > 0) {
                applyBufferSize(track, gov.bufferFrames)
                putSilence(track, decision.silenceFrames, silence)
                Timber.d("lowlat: dropout, cushion now ${gov.marginFrames} frames")
            }
            skip = decision.dropFrames
        }

        if (skip < frames) {
            tapBlock(skip * 2, samples - skip * 2)
            val n = data(skip * 2, samples - skip * 2, AudioTrack.WRITE_BLOCKING)
            if (n > 0) wrote(track, n / 2)
        }
        if (starting) {
            startPending = false
            track.play()
        }
        maybeSample(track)
    }

    private inline fun putSilence(track: AudioTrack, frames: Int, one: (Int) -> Int) {
        var left = frames * 2
        while (left > 0) {
            val n = one(min(left, silenceChunk))
            if (n <= 0) break
            left -= n
            wrote(track, n / 2)
        }
    }

    private fun wrote(track: AudioTrack, frames: Int) {
        framesWritten += frames
        outputLag.wrote(track, frames)
    }

    /** Frames in the track that have not been played yet, or -1 when the reading makes no sense. */
    private fun queueLevel(track: AudioTrack): Int {
        val head = track.playbackHeadPosition
        val step = (head - lastHead).toLong() and 0xFFFFFFFFL
        // Between two readings the head moves forward by a little; a wrap is a small
        // step too, while a position that started over from zero looks like a huge one.
        headPlayed = if (step >= 0x80000000L) head.toLong() and 0xFFFFFFFFL else headPlayed + step
        lastHead = head
        val level = framesWritten - headPlayed
        return if (level in 0..(trackCapacityFrames.toLong().coerceAtLeast(1) * 2)) level.toInt() else -1
    }

    // Measuring

    private fun maybeSample(track: AudioTrack) {
        val now = System.nanoTime()
        if (now - lastSampleNs < SAMPLE_INTERVAL_NS) return
        lastSampleNs = now

        var captureMs: Double? = null
        val recorder = capture
        if (recorder != null && now >= captureSettleUntilNs &&
            recorder.getTimestamp(recordStamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
        ) {
            captureMs = DelayMath.captureAgeMs(
                framesRead, DelayMath.unwrap(framesRead, recordStamp.framePosition), recordStamp.nanoTime, now, sampleRate
            )
        } else if (recorder == null && pipeSource != null) {
            captureMs = DelayMath.pipeCaptureMs(pipeBacklogFrames, pipeChunkFrames, sampleRate)
        }
        var outputMs: Double? = null
        if (now >= trackSettleUntilNs && track.getTimestamp(trackStamp)) {
            outputMs = RootlessOutputLag.queuedMs(
                framesWritten, DelayMath.unwrap(framesWritten, trackStamp.framePosition), trackStamp.nanoTime, now, sampleRate
            )
        }
        captureMs?.let { captureAvgMs = smooth(captureAvgMs, it) }
        outputMs?.let { outputAvgMs = smooth(outputAvgMs, it) }

        val snapshot = LatencyReport.Snapshot(
            lowLatency = lowLatency,
            sampleRate = sampleRate,
            blockFrames = plan?.blockFrames ?: 0,
            outputBufferFrames = if (lowLatency) appliedBufferFrames else track.bufferSizeInFrames,
            dropouts = track.underrunCount,
            skippedFrames = skippedFrames,
            captureMs = captureAvgMs.takeUnless { it.isNaN() },
            outputMs = outputAvgMs.takeUnless { it.isNaN() },
            fastTrack = fastTrack,
            cushionFrames = governor?.marginFrames ?: 0,
            atMs = now / 1_000_000L,
        )
        LatencyReport.publish(snapshot)

        if (++samples % LOG_EVERY == 0) {
            Timber.d("lowlat: on=$lowLatency delay=${snapshot.totalMs?.toInt()} ms " +
                    "(capture ${captureAvgMs.toInt()} output ${outputAvgMs.toInt()}) " +
                    "cushion=${governor?.marginFrames} buffer=${snapshot.outputBufferFrames} " +
                    "jitter=${jitter.jitterFrames(sampleRate)} dropouts=${snapshot.dropouts} " +
                    "grown=${governor?.growCount} trimmed=${governor?.trimmedFrames} " +
                    "resyncs=$resyncs skipped=$skippedFrames")
        }
    }

    private fun smooth(avg: Double, reading: Double): Double =
        if (avg.isNaN()) reading else avg + (reading - avg) * SMOOTHING

    companion object {
        private const val SETTLE_NS = 500_000_000L
        private const val SAMPLE_INTERVAL_NS = 1_000_000_000L
        private const val SMOOTHING = 0.3
        private const val LOG_EVERY = 10

        /** The smallest capture buffer Android accepts for this format, in frames; 0 when it does not say. */
        fun captureMinFrames(sampleRate: Int, encoding: Int): Int {
            val bytes = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encoding)
            if (bytes <= 0) return 0
            val bytesPerFrame = 2 * if (encoding == AudioFormat.ENCODING_PCM_16BIT) 2 else 4
            return bytes / bytesPerFrame
        }
    }
}
