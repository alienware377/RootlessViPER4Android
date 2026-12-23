package me.timschneeberger.rootlessjamesdsp.recording

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.RejectedExecutionException

/**
 * Saves the processed audio of the rootless service to a WAV file in
 * Music/ViPER4Android, the same samples that go to the speaker.
 *
 * The service owns one of these. It calls [onPipelineStarting] when the audio
 * pipeline is (re)built and [tap] with every buffer the engine produced; the
 * rest is driven by the screens and the notification through broadcasts.
 *
 * While a file is being written it is a pending MediaStore item, so no other
 * app sees half a file. Its address is also kept in a small journal: if the
 * app dies mid-recording, [attach] finds the leftovers at the next start,
 * fixes their header from the file length and publishes them.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class ProcessedRecording(
    context: Context,
    /** A start that was asked for did not happen; the owner may have something to tear down. */
    private val onStartFailed: () -> Unit = {},
    private val onChanged: () -> Unit,
) {
    private class Active(val recorder: WavRecorder, val uri: Uri, val sampleRate: Int)

    private val app = context.applicationContext
    private val pending = PendingRecordings(context)
    private val lock = Any()
    private var active: Active? = null

    /** Read by the audio thread for every buffer, so it is its own volatile. */
    @Volatile private var tapTarget: WavRecorder? = null
    @Volatile private var sampleRate = 0
    @Volatile private var closed = false

    private val worker = RecordingWorker.create("processed-recording-control")
    private val main = Handler(Looper.getMainLooper())

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                RecordingState.ACTION_REQUEST_START -> start()
                RecordingState.ACTION_REQUEST_STOP -> stop()
            }
        }
    }

    /** Starts listening for requests and finishes recordings an earlier run left behind. */
    fun attach() {
        val filter = IntentFilter().apply {
            addAction(RecordingState.ACTION_REQUEST_START)
            addAction(RecordingState.ACTION_REQUEST_STOP)
        }
        app.registerLocalReceiver(requestReceiver, filter)
        // Nothing to look at on most starts, and then no thread is made for it
        if (PendingRecordings.recoveryNeeded) onWorker { pending.recoverAll() }
    }

    /** Ends any recording and stops listening. The service is going away. */
    fun close() {
        closed = true
        try { app.unregisterLocalReceiver(requestReceiver) } catch (_: IllegalArgumentException) {}
        end(StopReason.SERVICE, async = false)
        worker.shutdown()
    }

    /** The pipeline is being built with this rate. A recording cannot follow a rate change. */
    fun onPipelineStarting(rate: Int) {
        sampleRate = rate
        val current = synchronized(lock) { active }
        if (current != null && current.sampleRate != rate) end(StopReason.FORMAT)
    }

    /** Audio thread: a buffer of processed samples, interleaved stereo. */
    fun tap(buffer: FloatArray) { tapTarget?.offerFloat(buffer, buffer.size) }

    fun tap(buffer: ShortArray) { tapTarget?.offerShort(buffer, buffer.size) }

    /** The same for part of a buffer: [length] samples from [offset]. */
    fun tap(buffer: FloatArray, offset: Int, length: Int) { tapTarget?.offerFloat(buffer, length, offset) }

    fun tap(buffer: ShortArray, offset: Int, length: Int) { tapTarget?.offerShort(buffer, length, offset) }

    /** Requests only; the work runs on a thread of its own so a slow disk never stalls the screen. */
    fun start() = onWorker { startNow() }

    fun stop(): Unit = end(StopReason.USER)

    /** Stops with a reason other than a plain stop, so the message can say why. */
    fun stop(reason: StopReason): Unit = end(reason)

    private fun onWorker(job: () -> Unit) {
        try { worker.execute(job) }
        catch (_: RejectedExecutionException) { /* closing */ }
    }

    private fun startNow() {
        val rate = sampleRate
        if (closed || rate <= 0) {
            say(R.string.record_needs_processing)
            onStartFailed()
            return
        }
        if (synchronized(lock) { active != null }) return

        val resolver = app.contentResolver
        var uri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, RecordingFileName.forTime(System.currentTimeMillis()))
                put(MediaStore.MediaColumns.MIME_TYPE, MIME_WAV)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IOException("MediaStore gave no address")
            pending.add(uri)
            val descriptor = resolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("MediaStore gave no file")
            val channel = ParcelFileDescriptor.AutoCloseOutputStream(descriptor).channel
            val recorder = WavRecorder(channel, rate, onEnded = ::onRecorderEnded)
            try { recorder.start() }
            catch (e: IOException) {
                try { channel.close() } catch (_: IOException) {}
                throw e
            }

            val entry = Active(recorder, uri, rate)
            // The pipeline may have been rebuilt at another rate while the file
            // was being set up; samples at the wrong rate would play too fast
            // or too slow, so such a file is not used.
            val accepted = synchronized(lock) {
                if (closed || active != null || rate != sampleRate) false
                else { active = entry; tapTarget = recorder; RecordingState.isActive = true; true }
            }
            if (!accepted) {
                recorder.finish()
                pending.discard(uri)
                if (!closed && rate != sampleRate) say(R.string.record_failed_start)
                onStartFailed()
                return
            }
            Timber.i("Recording processed audio to $uri at $rate Hz")
            changed()
            say(R.string.record_started)
        }
        catch (e: Exception) {
            Timber.e(e, "Could not start recording")
            uri?.let { pending.discard(it) }
            say(R.string.record_failed_start)
            onStartFailed()
        }
    }

    private fun end(reason: StopReason, async: Boolean = true) {
        val entry = detach()
        if (entry == null) {
            // A start may still be opening the file on the worker. The stop
            // goes in behind it, so that file ends here too and says why.
            if (async && !closed) onWorker { detach()?.let { finish(it, it.recorder.finish(5_000), reason) } }
            return
        }
        // Shutting the service down waits on the main thread, so it waits less.
        val job = { finish(entry, entry.recorder.finish(if (async) 5_000 else 2_000), reason) }
        if (async && !closed) onWorker(job) else job()
    }

    /** Takes the recording away from the audio thread at once, and from the screens. */
    private fun detach(): Active? {
        val entry = synchronized(lock) {
            val current = active
            active = null
            tapTarget = null
            RecordingState.isActive = false
            current
        } ?: return null
        changed()
        return entry
    }

    /** The writer gave up on its own: the file is full, or the disk failed. */
    private fun onRecorderEnded(recorder: WavRecorder, summary: WavRecorder.Summary) {
        val entry = synchronized(lock) {
            val current = active ?: return
            if (current.recorder !== recorder) return
            active = null
            tapTarget = null
            RecordingState.isActive = false
            current
        }
        changed()
        finish(entry, summary, StopReason.SERVICE)
    }

    /** Publishes or discards the finished file and says what happened. */
    private fun finish(entry: Active, summary: WavRecorder.Summary?, reason: StopReason) {
        if (summary == null) {
            // The writer is stuck on the disk. The pending item stays in the
            // journal and is repaired at the next start.
            say(R.string.record_failed_write)
            return
        }

        val failed = summary.end == WavRecorder.End.WRITE_ERROR
        var kept = true
        var visible = false
        if (summary.frames == 0L) {
            pending.discard(entry.uri)
            kept = false
        }
        else {
            // A write error may have left the header unpatched; repair it from the length.
            visible = if (failed) pending.recover(entry.uri) else pending.publish(entry.uri)
            // A file that could not be published stays on the journal, so the
            // next start tries again before the system removes the pending item.
            if (visible) pending.remove(entry.uri) else pending.release(entry.uri)
        }

        val lostSeconds = summary.droppedFrames.toDouble() / entry.sampleRate
        val message = RecordingOutcome.message(
            failed, kept, visible, summary.end == WavRecorder.End.SIZE_LIMIT, lostSeconds, reason
        )
        if (message == R.string.record_saved_gaps) say(message, lostSeconds) else say(message)
    }

    // Messages

    private fun changed() {
        onChanged()
        app.sendLocalBroadcast(Intent(RecordingState.ACTION_CHANGED))
    }

    private fun say(res: Int, vararg args: Any) {
        main.post { app.toast(app.getString(res, *args)) }
    }

    private companion object {
        const val FOLDER = "ViPER4Android"
        const val MIME_WAV = "audio/x-wav"
    }
}
