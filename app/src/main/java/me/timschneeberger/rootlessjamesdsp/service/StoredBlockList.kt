package me.timschneeberger.rootlessjamesdsp.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app list as it is stored, read once when the service starts.
 *
 * The service follows the list through LiveData, which hands its first value
 * over on the main thread. That is often after the first recorder was built,
 * and a recorder built before it has no list at all: in allowlist mode that
 * means every app is captured until the value arrives and the recorder is
 * built again. This read runs on its own from the start, so the first
 * recorder can use it while the LiveData value is still missing.
 *
 * A failed read counts as no list.
 */
internal class StoredBlockList(scope: CoroutineScope, read: suspend () -> List<Int>) {
    private val pending: Deferred<List<Int>?> = scope.async {
        runCatching { read() }.getOrNull()
    }

    @Volatile private var waitRanOut = false

    /**
     * Waits up to [timeoutMs] for the read. Null if it failed or is not done
     * by then. Once a wait has run out, later calls only look and do not wait
     * again, so a start that builds more than one recorder is held up once.
     */
    fun await(timeoutMs: Long): List<Int>? {
        if (waitRanOut) return now()
        return runCatching {
            runBlocking { withTimeoutOrNull(timeoutMs) { pending.await() } }
        }.getOrNull().also {
            if (!pending.isCompleted) waitRanOut = true
        }
    }

    /** The list if the read is done, without waiting. */
    fun now(): List<Int>? =
        if (pending.isCompleted) runCatching { runBlocking { pending.await() } }.getOrNull() else null

    companion object {
        /**
         * The list a recorder is built with: the followed value when there is
         * one, since it also carries later changes, otherwise the stored one.
         */
        fun pick(live: List<Int>?, stored: List<Int>?): List<Int> = live ?: stored.orEmpty()
    }
}
