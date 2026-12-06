package me.timschneeberger.rootlessjamesdsp.voiceisolation

import java.util.concurrent.Executors

/**
 * Runs the voice isolation log line off the audio thread: building the text and handing it to the
 * log trees (one of which writes a file) is not something a capture block should wait for.
 */
internal object VoiceStatsLog {
    private val executor by lazy {
        Executors.newSingleThreadExecutor { task -> Thread(task, "voice-isolation-log").apply { isDaemon = true } }
    }

    fun post(task: Runnable) {
        try {
            executor.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Never shut down by us; nothing to do if the process is going away.
        }
    }
}
