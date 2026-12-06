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
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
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
class ProcessedRecording(context: Context, private val onChanged: () -> Unit) {
    private enum class Reason { USER, FORMAT, SERVICE }

    private class Active(val recorder: WavRecorder, val uri: Uri, val sampleRate: Int)

    private val app = context.applicationContext
    private val lock = Any()
    private var active: Active? = null

    /** Read by the audio thread for every buffer, so it is its own volatile. */
    @Volatile private var tapTarget: WavRecorder? = null
    @Volatile private var sampleRate = 0
    @Volatile private var closed = false

    private val worker = Executors.newSingleThreadExecutor {
        Thread(it, "processed-recording-control").apply { isDaemon = true }
    }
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
        onWorker { recoverLeftovers() }
    }

    /** Ends any recording and stops listening. The service is going away. */
    fun close() {
        closed = true
        try { app.unregisterLocalReceiver(requestReceiver) } catch (_: IllegalArgumentException) {}
        stop(Reason.SERVICE, async = false)
        worker.shutdown()
    }

    /** The pipeline is being built with this rate. A recording cannot follow a rate change. */
    fun onPipelineStarting(rate: Int) {
        sampleRate = rate
        val current = synchronized(lock) { active }
        if (current != null && current.sampleRate != rate) stop(Reason.FORMAT)
    }

    /** Audio thread: a buffer of processed samples, interleaved stereo. */
    fun tap(buffer: FloatArray) { tapTarget?.offerFloat(buffer, buffer.size) }

    fun tap(buffer: ShortArray) { tapTarget?.offerShort(buffer, buffer.size) }

    /** Requests only; the work runs on a thread of its own so a slow disk never stalls the screen. */
    fun start() = onWorker { startNow() }

    fun stop(): Unit = stop(Reason.USER)

    private fun onWorker(job: () -> Unit) {
        try { worker.execute(job) }
        catch (_: RejectedExecutionException) { /* closing */ }
    }

    private fun startNow() {
        val rate = sampleRate
        if (closed || rate <= 0) {
            say(R.string.record_needs_processing)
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
            journalAdd(uri)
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
                discard(uri)
                if (!closed && rate != sampleRate) say(R.string.record_failed_start)
                return
            }
            Timber.i("Recording processed audio to $uri at $rate Hz")
            changed()
            say(R.string.record_started)
        }
        catch (e: Exception) {
            Timber.e(e, "Could not start recording")
            uri?.let { discard(it) }
            say(R.string.record_failed_start)
        }
    }

    private fun stop(reason: Reason, async: Boolean = true) {
        val entry = detach() ?: return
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
        finish(entry, summary, Reason.SERVICE)
    }

    /** Publishes or discards the finished file and tells the user what happened. */
    private fun finish(entry: Active, summary: WavRecorder.Summary?, reason: Reason) {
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
            discard(entry.uri)
            kept = false
        }
        else {
            // A write error may have left the header unpatched; repair it from the length.
            visible = if (failed) recover(entry.uri) else publish(entry.uri)
            // A file that could not be published stays on the journal, so the
            // next start tries again before the system removes the pending item.
            if (visible) journalRemove(entry.uri)
        }

        val lostSeconds = summary.droppedFrames.toDouble() / entry.sampleRate
        when {
            failed || (kept && !visible) -> say(R.string.record_failed_write)
            !kept -> say(R.string.record_nothing_to_save)
            summary.end == WavRecorder.End.SIZE_LIMIT -> say(R.string.record_stopped_size)
            lostSeconds > 0.0 -> say(R.string.record_saved_gaps, lostSeconds)
            reason == Reason.FORMAT -> say(R.string.record_stopped_format)
            else -> say(R.string.record_saved)
        }
    }

    /** True only when the item is no longer pending, so other apps can see it. */
    private fun publish(uri: Uri): Boolean {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        return try { app.contentResolver.update(uri, values, null, null) == 1 }
        catch (e: Exception) {
            Timber.e(e, "Could not publish $uri")
            false
        }
    }

    private fun discard(uri: Uri) {
        try { app.contentResolver.delete(uri, null, null) }
        catch (e: Exception) { Timber.w(e, "Could not delete $uri") }
        journalRemove(uri)
    }

    // Leftovers from a recording that never reached its end

    private fun recoverLeftovers() {
        val running = synchronized(lock) { active?.uri?.toString() }
        for (text in journalRead()) {
            if (text == running) continue
            if (recover(Uri.parse(text))) journalRemove(Uri.parse(text))
        }
    }

    /** True when the item is dealt with (published or deleted), false when it should be tried again later. */
    private fun recover(uri: Uri): Boolean {
        val resolver = app.contentResolver
        try {
            val head = ByteArray(WavHeader.SIZE)
            val reader = resolver.openFileDescriptor(uri, "r") ?: return false
            val (length, got) = ParcelFileDescriptor.AutoCloseInputStream(reader).use { input ->
                var read = 0
                while (read < head.size) {
                    val n = input.read(head, read, head.size - read)
                    if (n < 0) break
                    read += n
                }
                input.channel.size() to read
            }
            val leftover = if (got == head.size) WavHeader.inspect(head, length) else null
            if (leftover == null) {
                // Empty, or not something this recorder wrote.
                resolver.delete(uri, null, null)
                return true
            }

            val writer = resolver.openFileDescriptor(uri, "rw") ?: return false
            ParcelFileDescriptor.AutoCloseOutputStream(writer).use { output ->
                val channel = output.channel
                val fixed = ByteBuffer.wrap(WavHeader.create(leftover.sampleRate, leftover.dataBytes))
                while (fixed.hasRemaining()) channel.write(fixed, fixed.position().toLong())
                val end = WavHeader.SIZE + leftover.dataBytes
                if (channel.size() > end) channel.truncate(end)
                channel.force(false)
            }
            val published = publish(uri)
            if (published) Timber.i("Recovered an unfinished recording: $uri")
            return published
        }
        catch (_: FileNotFoundException) {
            // The item is gone already, so there is nothing left to repair.
            return true
        }
        catch (e: Exception) {
            Timber.w(e, "Could not recover $uri")
            return false
        }
    }

    // Journal of items that are still pending

    private fun journal() = app.getSharedPreferences(JOURNAL, Context.MODE_PRIVATE)

    private fun journalRead(): Set<String> = journal().getStringSet(JOURNAL_KEY, emptySet()).orEmpty().toSet()

    @Synchronized
    private fun journalAdd(uri: Uri) {
        journal().edit().putStringSet(JOURNAL_KEY, journalRead() + uri.toString()).commit()
    }

    @Synchronized
    private fun journalRemove(uri: Uri) {
        journal().edit().putStringSet(JOURNAL_KEY, journalRead() - uri.toString()).commit()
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
        const val JOURNAL = "processed_recording"
        const val JOURNAL_KEY = "pending"
    }
}
