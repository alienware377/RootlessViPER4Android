package me.timschneeberger.rootlessjamesdsp.interop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Turns a stream of "bring the engine up to date" requests into as few runs as
 * possible, without ever losing the last one.
 *
 * Every write on an effect screen asks for a sync, and a slider drag writes
 * dozens of times a second, while one sync reads every card. Running one sync
 * per request only queues work: the engine ends up applying values the user
 * has already dragged past, and the final value lands late.
 *
 * At most one run is in flight. A request that arrives meanwhile only sets a
 * flag (and adds its forced namespaces to a merged set), and exactly one more
 * run follows. That run starts after the flag was cleared and reads the
 * preferences afterwards, so a write that lands at any point during a run is
 * seen by the next one. The first request after a quiet spell runs at once;
 * the runs after it start at least [minIntervalMs] apart, which is the most a
 * request can be held back.
 */
internal class SyncCoalescer(
    private val scope: CoroutineScope,
    private val minIntervalMs: Long,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val run: suspend (forced: Set<String>) -> Unit,
) {
    private val lock = Any()
    private var pending = false
    private var running = false
    private val forced = LinkedHashSet<String>()
    private var lastStartMs = 0L
    private var hasStarted = false

    /** Number of runs started so far. For tests and logs. */
    @Volatile
    var runs = 0
        private set

    /** True when nothing is running or waiting to run. */
    val idle: Boolean
        get() = synchronized(lock) { !running && !pending }

    fun request(forceNamespaces: Collection<String>? = null) {
        val launchWorker: Boolean
        synchronized(lock) {
            pending = true
            if (forceNamespaces != null) forced.addAll(forceNamespaces)
            launchWorker = !running
            if (launchWorker) running = true
        }
        if (launchWorker) scope.launch { drain() }
    }

    private suspend fun drain() {
        try {
            while (true) {
                val wait = synchronized(lock) {
                    if (!pending) {
                        running = false
                        return
                    }
                    if (hasStarted) minIntervalMs - (clockMs() - lastStartMs) else 0L
                }
                // Requests that come in during the wait are merged into the run.
                if (wait > 0) pause(wait)

                val batch: Set<String> = synchronized(lock) {
                    pending = false
                    hasStarted = true
                    lastStartMs = clockMs()
                    runs++
                    LinkedHashSet(forced).also { forced.clear() }
                }
                run(batch)
            }
        } catch (t: Throwable) {
            // Let the next request start a fresh worker instead of finding a
            // dead one marked as running.
            synchronized(lock) { running = false }
            throw t
        }
    }

    companion object {
        /**
         * The longest a request waits for the one before it. Short enough that
         * a slider still sounds live, long enough that a drag of 60 writes a
         * second costs about 30 syncs instead of 60.
         */
        const val DEFAULT_MIN_INTERVAL_MS = 30L
    }
}
