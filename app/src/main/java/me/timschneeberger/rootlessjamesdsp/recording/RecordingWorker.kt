package me.timschneeberger.rootlessjamesdsp.recording

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One thread that runs jobs in order, and only exists while there is
 * something to do. The recorder's control jobs (a start, a stop, the
 * recovery pass) are rare, so a thread parked for the life of the service
 * would just sit there.
 */
internal object RecordingWorker {
    fun create(name: String, keepAliveMs: Long = 5_000): ExecutorService =
        ThreadPoolExecutor(
            1, 1, keepAliveMs, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
            ThreadFactory { Thread(it, name).apply { isDaemon = true } }
        ).apply { allowCoreThreadTimeOut(true) }
}

/**
 * Tracks whether the journal of unfinished recordings may still hold
 * something this process has to deal with. A process that finds nothing left
 * does not need to look again: new entries are written by this process, which
 * keeps them marked in use, and only a file that could not be published
 * (see [leftoverAppeared]) makes another pass worth it.
 */
internal class RecoverySweep {
    @Volatile private var clean = false
    private var epoch = 0

    val needed: Boolean get() = !clean

    /** Call before a pass reads the journal; hand the result to [passFinished]. */
    @Synchronized
    fun passStarted(): Int = epoch

    /**
     * A pass ended; [allDealtWith] is false when some file has to be tried
     * again or was skipped as in use. A leftover that appeared after
     * [passStarted] may be one the pass did not see, so then the sweep stays
     * needed.
     */
    @Synchronized
    fun passFinished(allDealtWith: Boolean, startedAt: Int) {
        if (allDealtWith && epoch == startedAt) clean = true
    }

    /** A file stays on the journal for a later try. */
    @Synchronized
    fun leftoverAppeared() {
        epoch++
        clean = false
    }
}
