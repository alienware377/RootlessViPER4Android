package me.timschneeberger.rootlessjamesdsp.interop

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs [action] on a background thread when the audio thread asks for it.
 *
 * Writing the crash breadcrumb opens, appends to and sometimes rewrites a
 * file, behind a lock the settings sync also takes. None of that belongs in
 * the processing loop, where a flash stall of a few tens of milliseconds is
 * a dropout. [request] only flips a flag and hands the work over; requests
 * that arrive while one is still waiting are folded into it.
 */
internal class AsyncMark(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "breadcrumb").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    },
    private val action: () -> Unit,
) : AutoCloseable {
    private val queued = AtomicBoolean(false)

    fun request() {
        if (!queued.compareAndSet(false, true)) return
        try {
            executor.execute {
                queued.set(false)
                try { action() } catch (_: Exception) {}
            }
        } catch (_: RejectedExecutionException) {
            queued.set(false)
        }
    }

    override fun close() {
        executor.shutdown()
    }
}
