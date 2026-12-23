package me.timschneeberger.rootlessjamesdsp.globalfx

/**
 * What to do with one of global mode's effects once the audio server has
 * dropped it.
 *
 * When the audio server restarts, every effect it handed out goes dead and
 * Android tells the app nothing: the control and enable listeners stay quiet,
 * hasControl() turns false and only calls into the effect start failing. So
 * the effect host asks each effect a harmless question now and then, and an
 * effect that cannot answer is made again.
 *
 * A single drop is worth recovering from. An effect that is dropped again
 * soon after it was made again, or over and over, is left off instead: making
 * it once more could take the whole audio server down with it each time, and
 * then the phone has no sound at all. Take back starts the count afresh.
 *
 * Plain state with the clock passed in, so it can be tested.
 */
class EffectRecovery(
    private val quickDropMs: Long = QUICK_DROP_MS,
    private val windowMs: Long = WINDOW_MS,
    private val maxDropsInWindow: Int = MAX_DROPS_IN_WINDOW,
    private val maxFailedRecreates: Int = MAX_FAILED_RECREATES,
) {
    enum class Decision { RECREATE, GIVE_UP }

    /** Effects made again after a drop. */
    var recoveries = 0
        private set

    /** When the last drop was noticed, 0 if never. */
    var lastDropMs = 0L
        private set

    /** Why it is no longer made again, null while it still is. */
    var gaveUpReason: String? = null
        private set

    val gaveUp: Boolean get() = gaveUpReason != null

    private val drops = ArrayDeque<Long>()
    private var recoveredAtMs = -1L
    private var failedRecreates = 0

    /** The effect stopped answering. */
    fun onDropped(nowMs: Long): Decision {
        lastDropMs = nowMs
        drops.addLast(nowMs)
        while (drops.isNotEmpty() && nowMs - drops.first() > windowMs) drops.removeFirst()
        if (gaveUp) return Decision.GIVE_UP

        if (recoveredAtMs >= 0 && nowMs - recoveredAtMs < quickDropMs) {
            gaveUpReason = "Dropped by the audio server again ${(nowMs - recoveredAtMs) / 1000}s " +
                "after it was set up again, so it is not set up again by itself"
            return Decision.GIVE_UP
        }
        if (drops.size > maxDropsInWindow) {
            gaveUpReason = "Dropped by the audio server ${drops.size} times in " +
                "${windowMs / 60_000} minutes, so it is not set up again by itself"
            return Decision.GIVE_UP
        }
        return Decision.RECREATE
    }

    /** It was made again after a drop. */
    fun onRecreated(nowMs: Long) {
        recoveries++
        recoveredAtMs = nowMs
        failedRecreates = 0
    }

    /** Making it again failed; the next check tries again unless that happened too often. */
    fun onRecreateFailed(): Decision {
        if (gaveUp) return Decision.GIVE_UP
        failedRecreates++
        if (failedRecreates >= maxFailedRecreates) {
            gaveUpReason = "Could not be set up again after the audio server dropped it " +
                "($failedRecreates tries)"
            return Decision.GIVE_UP
        }
        return Decision.RECREATE
    }

    /** Take back: forget the history and start over. */
    fun reset() {
        drops.clear()
        recoveredAtMs = -1L
        failedRecreates = 0
        gaveUpReason = null
    }

    companion object {
        const val QUICK_DROP_MS = 60_000L
        const val WINDOW_MS = 10 * 60_000L
        const val MAX_DROPS_IN_WINDOW = 3
        const val MAX_FAILED_RECREATES = 3

        /**
         * Whether a failed call means the effect is gone. A lost control
         * still answers questions (hasControl() is false then too), and
         * Android throws UnsupportedOperationException for a refused call and
         * IllegalArgumentException for a refused value. A dead effect fails
         * with a plain RuntimeException.
         */
        fun isDead(error: Throwable?): Boolean =
            error is RuntimeException &&
                error !is UnsupportedOperationException &&
                error !is IllegalArgumentException
    }
}
