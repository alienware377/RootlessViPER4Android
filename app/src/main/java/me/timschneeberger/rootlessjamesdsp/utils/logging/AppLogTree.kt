package me.timschneeberger.rootlessjamesdsp.utils.logging

import android.util.Log
import fr.bipi.tressence.common.formatter.LogcatFormatter
import me.timschneeberger.rootlessjamesdsp.flavor.CrashlyticsImpl
import timber.log.Timber

/**
 * The one tree the app logs through: logcat, the support log file and, in
 * builds that report crashes, the crash reporter.
 *
 * These used to be three separate DebugTrees. Each of those works out the
 * log tag by building a Throwable and walking the stack, and the file one
 * wrote and flushed on the calling thread, so every log line paid for two or
 * three stack walks and a disk write. Here the tag is worked out once (by
 * DebugTree) and the file write is a queue insert.
 */
class AppLogTree(
    private val reportToCrashlytics: Boolean,
) : Timber.DebugTree() {

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        super.log(priority, tag, message, t)

        file?.append(LogcatFormatter.INSTANCE.format(priority, tag, message))

        if (reportToCrashlytics) {
            CrashlyticsImpl.log("[${priorityAsString(priority)}] ${tag ?: "???"}: $message")
            t?.takeIf { priority >= Log.WARN }?.let(CrashlyticsImpl::recordException)
        }
    }

    private fun priorityAsString(priority: Int): String = when (priority) {
        Log.VERBOSE -> "V"
        Log.DEBUG -> "D"
        Log.INFO -> "I"
        Log.WARN -> "W"
        Log.ERROR -> "E"
        Log.ASSERT -> "A"
        else -> "?"
    }

    companion object {
        /** Set once the log file exists; lines logged before that only reach logcat. */
        @Volatile
        var file: AsyncLogFile? = null

        /**
         * Waits until what has been logged so far is in the file. For code
         * about to read the file, or about to lose the process.
         */
        fun flush(timeoutMs: Long = 500) {
            file?.flush(timeoutMs)
        }
    }
}
