package me.timschneeberger.rootlessjamesdsp.capture

/**
 * Tells the helper's pump what to do when the recorder keeps answering a
 * blocking read with 0 bytes.
 *
 * A read that waits for data never returns 0 on a healthy recorder. The Java
 * AudioRecord does report 0 when the native read would block or was
 * interrupted, which is what a stopped or invalidated recorder does, and then
 * every call comes back at once. Without a brake the pump would spin a core of
 * the shell process while the pipe stays empty and the app waits for audio.
 *
 * A few quick retries cover a one-off. After that the pump sleeps between
 * attempts, and when nothing has come for [GIVE_UP_MS] the capture is ended so
 * the app can fall back like it does for any other loss.
 *
 * Used from the pump thread only.
 */
internal class ZeroReadWatch(private val clockMs: () -> Long) {
    sealed class Verdict {
        /** Read again right away. */
        object Retry : Verdict()
        /** Wait this long, then read again. */
        class Sleep(val ms: Long) : Verdict()
        /** The recorder is not delivering. End the capture. */
        object GiveUp : Verdict()
    }

    private var zeros = 0
    private var since = 0L

    /** A read returned audio. */
    fun onData() {
        zeros = 0
    }

    /** A read returned nothing. */
    fun onZero(): Verdict {
        val now = clockMs()
        if (zeros == 0) since = now
        zeros++
        return when {
            now - since >= GIVE_UP_MS -> Verdict.GiveUp
            zeros <= QUICK_RETRIES -> Verdict.Retry
            else -> Verdict.Sleep(SLEEP_MS)
        }
    }

    companion object {
        const val QUICK_RETRIES = 20
        const val SLEEP_MS = 5L
        const val GIVE_UP_MS = 1000L
        const val REASON = "the recorder returned no audio"
    }
}
