package me.timschneeberger.rootlessjamesdsp.session.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
 * One poll runs at a time. Everything here is called from the main thread.
 *
 * Requests come in three kinds:
 *  - [pollOnce] with blocking = true waits for its turn and then polls.
 *  - [pollOnce] with blocking = false polls now. If a poll is already reading, it only polls again
 *    when that read started before the request, since a read that started later has seen
 *    everything the request was about.
 *  - [requestPoll] is for the system's change notifications, which come in bursts (a player
 *    starting sends several in a row, and game sounds send them all the time). The first one polls
 *    at once; the ones that follow while that poll runs, and for [cooldownMs] after it, add up to
 *    one more poll when the cooldown ends. So a burst costs at most two polls, a steady stream one
 *    per cooldown, and a request is never left unanswered: the poll after the last request always
 *    starts after it.
 *
 * Everything this class started ends in [destroy]: the loops are cancelled and a poll that is
 * still reading is dropped without calling [handle].
 */
internal class SessionPoller<D>(
    mainContext: CoroutineContext,
    private val readContext: CoroutineContext,
    private val read: () -> D,
    private val handle: (D) -> Unit,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private val scope = CoroutineScope(SupervisorJob() + mainContext)
    private val mutex = Mutex()
    private var continuousJob: Job? = null
    private var continuousIntervalMs = 0L
    private var throttleJob: Job? = null
    private var destroyed = false

    // Requests and reads are numbered so that "was this request seen by a read that started
    // after it" is a comparison. The read counters are what the counts were when it started.
    private var explicitRequests = 0L
    private var eventRequests = 0L
    private var explicitSeen = 0L
    private var eventSeen = 0L

    /** One poll, now. See the class comment for what happens when one is already running. */
    fun pollOnce(blocking: Boolean) {
        if (destroyed) return
        if (!blocking) explicitRequests++
        scope.launch {
            // The poll that holds the lock checks for newer requests when it is done.
            if (!blocking && mutex.isLocked) return@launch
            poll()
        }
    }

    /** A change notification from the system: polls, but not more often than once per cooldown. */
    fun requestPoll() {
        if (destroyed) return
        eventRequests++
        if (throttleJob?.isActive == true) return

        throttleJob = scope.launch {
            do {
                poll()
                delay(cooldownMs)
            } while (eventRequests > eventSeen)
            throttleJob = null
        }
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
                // Turning the loop off or changing its interval must not drop a read that is
                // already under way, or the requests that arrived meanwhile would go unanswered
                // (the poll holding the lock is the one that answers them). The cancel takes
                // effect in the delay after the poll.
                withContext(NonCancellable) { poll() }
                delay(intervalMs)
            }
        }
    }

    fun destroy() {
        destroyed = true
        continuousJob = null
        throttleJob = null
        // Takes down the loops and any poll that is still reading.
        scope.cancel()
    }

    private suspend fun poll() {
        if (destroyed) return

        mutex.withLock {
            do {
                val explicitAtStart = explicitRequests
                val eventsAtStart = eventRequests
                val result = withContext(readContext) { read() }
                if (destroyed) return
                handle(result)
                // Only now are the requests up to the start of this read answered.
                explicitSeen = explicitAtStart
                eventSeen = eventsAtStart
            } while (explicitRequests > explicitSeen && !destroyed)
        }
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 300L
    }
}
