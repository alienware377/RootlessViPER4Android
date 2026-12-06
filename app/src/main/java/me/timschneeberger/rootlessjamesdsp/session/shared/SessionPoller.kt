package me.timschneeberger.rootlessjamesdsp.session.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * The polling half of a session manager, free of Android types so it can be tested on the JVM.
 *
 * [read] is the slow part (the system dumps) and runs on [readContext]. [handle] gets its result
 * back on [mainContext], because the session databases are only touched from there.
 * One poll runs at a time.
 *
 * Everything this class started ends in [destroy]: the continuous loop is cancelled and a poll that
 * is still reading is dropped without calling [handle].
 */
internal class SessionPoller<D>(
    mainContext: CoroutineContext,
    private val readContext: CoroutineContext,
    private val read: () -> D,
    private val handle: (D) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + mainContext)
    private val mutex = Mutex()
    private var continuousJob: Job? = null
    private var continuousIntervalMs = 0L
    private var destroyed = false

    /** One poll. A non-blocking request is skipped while another poll is running. */
    fun pollOnce(blocking: Boolean) {
        if (destroyed) return
        scope.launch { poll(blocking) }
    }

    /**
     * Polls every [intervalMs] while it is set, or stops the loop when it is null. Setting the
     * interval that is already running changes nothing, so a repeated setting never makes a
     * second loop.
     */
    fun setContinuous(intervalMs: Long?) {
        if (destroyed) return
        if (intervalMs == null) {
            continuousJob?.cancel()
            continuousJob = null
            return
        }
        if (continuousJob?.isActive == true && continuousIntervalMs == intervalMs) return

        continuousJob?.cancel()
        continuousIntervalMs = intervalMs
        continuousJob = scope.launch {
            while (isActive) {
                poll(true)
                delay(intervalMs)
            }
        }
    }

    fun destroy() {
        destroyed = true
        continuousJob?.cancel()
        continuousJob = null
        // Also takes down polls that were started by pollOnce and are still reading.
        scope.cancel()
    }

    private suspend fun poll(blocking: Boolean) {
        if (destroyed) return
        if (mutex.isLocked && !blocking) return

        mutex.withLock {
            val result = withContext(readContext) { read() }
            if (!destroyed) handle(result)
        }
    }
}
