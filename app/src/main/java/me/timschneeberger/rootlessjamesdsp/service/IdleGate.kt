package me.timschneeberger.rootlessjamesdsp.service

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Lets the processing thread sleep while there is nothing to process, and
 * wakes it the moment that changes, instead of looking again every 50 ms.
 *
 * The thread calls [awaitWhile] with the condition it is waiting out. Whoever
 * changes something that condition reads (an app starts playing, a rebuild is
 * requested, the thread is told to stop) calls [poke] afterwards. The
 * condition is checked under the lock the poke takes, so a change that lands
 * between the check and the wait is not missed. The timeout is only a safety
 * net, and it also lets the caller look at conditions that have no poke.
 */
internal class IdleGate(private val timeoutMs: Long = 2000L) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    /**
     * Returns when [shouldWait] turns false, [poke] was called, or the timeout
     * passed, whichever comes first. Throws InterruptedException when the
     * thread is interrupted.
     */
    @Throws(InterruptedException::class)
    fun awaitWhile(shouldWait: () -> Boolean) {
        lock.lockInterruptibly()
        try {
            var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (left > 0 && shouldWait()) {
                left = changed.awaitNanos(left)
                // Back to the caller after one wake-up, so it can act on the change
                if (left > 0) return
            }
        } finally {
            lock.unlock()
        }
    }

    /** Call after changing anything [awaitWhile]'s condition reads. */
    fun poke() {
        lock.withLock { changed.signalAll() }
    }
}
