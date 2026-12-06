package me.timschneeberger.rootlessjamesdsp.service

import timber.log.Timber
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One run of the processing loop, on its own thread, with its own stop flag.
 *
 * The loop spends its time in blocking reads and writes that an interrupt does
 * not wake, so ending it is a matter of asking and then waiting until it has
 * really left. [stop] sets the flag, interrupts, and keeps calling [wake]
 * (which makes the blocked call return: stop the recorder, stop the track,
 * close the pipe) until the thread is gone. Whatever must not overlap with
 * the thread, such as a new pipeline on the same engine or freeing that
 * engine, is handed to [stop] and runs only after the thread has exited.
 *
 * The flag belongs to this run alone. A shared flag that the next run resets
 * would revive a thread that was still in a blocking call when it was set.
 * The body always runs, even when the stop came before it started, so that its
 * own cleanup (releasing the recorder and track) is never skipped.
 */
internal class PipelineThread(
    private val name: String,
    private val wake: () -> Unit,
    private val body: (Stop) -> Unit,
) {
    class Stop internal constructor() {
        @Volatile
        var requested = false
            internal set
    }

    val token = Stop()

    private val exited = CountDownLatch(1)
    private val lock = Any()
    private var stopping = false
    private var finished = false
    private val afterExit = ArrayList<() -> Unit>()

    private val thread = Thread({
        try {
            body(token)
        } finally {
            exited.countDown()
        }
    }, name)

    fun start() = thread.start()

    val hasExited: Boolean get() = exited.count == 0L

    /** True from the first [stop] call on. */
    val isStopping: Boolean get() = token.requested

    /**
     * Ends the thread without waiting for it. [then] runs once the thread has
     * exited, on the thread that watches it (or at once, if that is already
     * over). Safe to call again; every [then] runs exactly once.
     */
    fun stop(then: (() -> Unit)? = null) {
        var runNow = false
        synchronized(lock) {
            if (then != null) {
                if (finished) runNow = true else afterExit += then
            }
            if (!stopping) {
                stopping = true
                token.requested = true
                thread.interrupt()
                Thread({ watch() }, "$name-stop").apply { isDaemon = true }.start()
            }
        }
        if (runNow) then!!.invoke()
    }

    /** Waits for the thread to exit. False if it is still running after [timeoutMs]. */
    fun awaitExit(timeoutMs: Long): Boolean = exited.await(timeoutMs, TimeUnit.MILLISECONDS)

    private fun watch() {
        var waits = 0
        while (!hasExited) {
            try { wake() } catch (e: Throwable) { Timber.w(e, "Waking the pipeline thread failed") }
            if (exited.await(WAKE_INTERVAL_MS, TimeUnit.MILLISECONDS)) break
            if (++waits == SLOW_EXIT_WAITS)
                Timber.w("$name has not stopped after ${waits * WAKE_INTERVAL_MS} ms, still waiting")
        }
        val run: List<() -> Unit>
        synchronized(lock) {
            finished = true
            run = afterExit.toList()
            afterExit.clear()
        }
        run.forEach {
            try { it() } catch (e: Throwable) { Timber.e(e, "Work after the pipeline thread ended failed") }
        }
    }

    companion object {
        /** Blocked calls are woken again this often, in case the thread went back into one. */
        const val WAKE_INTERVAL_MS = 250L
        private const val SLOW_EXIT_WAITS = 20
    }
}
