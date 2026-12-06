package me.timschneeberger.rootlessjamesdsp.updates

/**
 * Calls [tick] every [intervalMs] while a screen is in front, and not at all otherwise, so a
 * process that is only alive for the audio service has no timer waking the main thread.
 *
 * [post] and [cancel] hand the work to a message queue (a Handler on the main thread in the app).
 */
internal class ForegroundTicker(
    private val intervalMs: Long,
    private val post: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val tick: () -> Unit,
) {
    private val task = object : Runnable {
        override fun run() {
            tick()
            post(this, intervalMs)
        }
    }

    /** A screen came to the front. Starts a fresh interval; calling it again does not add a second timer. */
    fun onResumed() {
        cancel(task)
        post(task, intervalMs)
    }

    /** The screen in front went away. */
    fun onPaused() {
        cancel(task)
    }
}
