package me.timschneeberger.rootlessjamesdsp.recording

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import me.timschneeberger.rootlessjamesdsp.utils.isRoot
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import timber.log.Timber
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * The recordings that are still pending MediaStore items, and what to do with
 * them. Every file is entered here before its first byte is written and
 * removed once it is published or deleted, so a recording the app died in the
 * middle of can be found, have its header fixed from the file length, and be
 * published at the next start.
 *
 * Items that this process is still writing are marked in use and left alone
 * by [recoverAll], whichever part of the app asks for the recovery.
 */
@RequiresApi(Build.VERSION_CODES.Q)
class PendingRecordings(context: Context) {
    private val app = context.applicationContext

    /** Enters a file that is about to be written, and marks it as being written. */
    fun add(uri: Uri) {
        inUse.add(uri.toString())
        synchronized(journalLock) {
            journal().edit().putStringSet(KEY, read() + uri.toString()).commit()
        }
    }

    /** The file is dealt with: forget it. */
    fun remove(uri: Uri) {
        synchronized(journalLock) {
            journal().edit().putStringSet(KEY, read() - uri.toString()).commit()
        }
        inUse.remove(uri.toString())
    }

    /** Nothing is writing the file any more, but it stays pending and recoverable. */
    fun release(uri: Uri) {
        // Out of use first: a pass that starts after the sweep is flagged
        // must not skip the file
        inUse.remove(uri.toString())
        sweep.leftoverAppeared()
    }

    /** True only when the item is no longer pending, so other apps can see it. */
    fun publish(uri: Uri): Boolean {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        return try { app.contentResolver.update(uri, values, null, null) == 1 }
        catch (e: Exception) {
            Timber.e(e, "Could not publish $uri")
            false
        }
    }

    fun discard(uri: Uri) {
        try { app.contentResolver.delete(uri, null, null) }
        catch (e: Exception) { Timber.w(e, "Could not delete $uri") }
        remove(uri)
    }

    /** Finishes every leftover from an earlier run. Safe to call from any thread, any number of times. */
    fun recoverAll() {
        synchronized(recoverLock) {
            if (!sweep.needed) return
            val startedAt = sweep.passStarted()
            var allDealtWith = true
            for (text in synchronized(journalLock) { read() }) {
                if (inUse.contains(text)) {
                    // Being written now; it may fail later and need this pass again
                    allDealtWith = false
                    continue
                }
                val uri = Uri.parse(text)
                if (recover(uri)) remove(uri) else allDealtWith = false
            }
            sweep.passFinished(allDealtWith, startedAt)
        }
    }

    /**
     * True when the item is dealt with (published or deleted), false when it
     * should be tried again later.
     */
    fun recover(uri: Uri): Boolean {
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

    private fun journal() = app.getSharedPreferences(JOURNAL, Context.MODE_PRIVATE)

    private fun read(): Set<String> = journal().getStringSet(KEY, emptySet()).orEmpty().toSet()

    companion object {
        private const val JOURNAL = "processed_recording"
        private const val KEY = "pending"

        // Shared by every instance: the service and the main screen both use this.
        private val journalLock = Any()
        private val recoverLock = Any()
        private val inUse: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val sweep = RecoverySweep()

        /** False once a pass has left nothing behind, so callers can skip the thread and the journal read. */
        val recoveryNeeded: Boolean get() = sweep.needed

        /**
         * Finishes leftovers off the main thread. The main screen calls this
         * on start, so a recording the app died in the middle of is published
         * even if processing is not switched on again soon.
         */
        fun recoverInBackground(context: Context) {
            if ((!isRootless() && !isRoot()) || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
            if (!sweep.needed) return
            val app = context.applicationContext
            Thread({
                try { PendingRecordings(app).recoverAll() }
                catch (e: Exception) { Timber.w(e, "Recovery of unfinished recordings failed") }
            }, "processed-recording-recovery").apply { isDaemon = true }.start()
        }
    }
}
