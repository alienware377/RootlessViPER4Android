package me.timschneeberger.rootlessjamesdsp.interop

/**
 * Announces the engine's sample rate, and stops doing so once the engine is
 * closed. A rate that finishes being set after the close must not be
 * announced over the closing 0, or the app shows a live rate for an engine
 * that is gone. The lock is held for the announcement only, never for the
 * work of setting the rate (which can wait behind a long impulse response
 * load), so a close from the main thread never waits for that work.
 */
internal class RateReportGate(private val send: (Float) -> Unit) {
    private val lock = Any()
    private var closed = false

    /** Announces [rate] unless the gate is closed. */
    fun publish(rate: Float) {
        synchronized(lock) {
            if (!closed) send(rate)
        }
    }

    /** Announces 0 and drops every later announcement. */
    fun close() {
        synchronized(lock) {
            closed = true
            send(0f)
        }
    }
}
