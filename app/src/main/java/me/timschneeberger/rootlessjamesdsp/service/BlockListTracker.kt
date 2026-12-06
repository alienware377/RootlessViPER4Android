package me.timschneeberger.rootlessjamesdsp.service

/**
 * Remembers which app list the current AudioRecord was built with, so that a
 * list change that arrives later only rebuilds it when the list is really
 * different.
 *
 * The list is loaded from the database in the background. The first value
 * usually shows up just after the service started, when the first recorder
 * was already built (with the list as it was then, empty if nothing had
 * arrived yet). That value is the same list as before in the common case of
 * an unchanged or empty list, and rebuilding the recorder for it is a gap in
 * the audio and two extra session polls for nothing.
 *
 * Reading the list for a build and checking a new value against it must not
 * interleave, or a value that lands between the read and the record is
 * checked against the older list and the change is lost. Both are done
 * under one lock.
 */
internal class BlockListTracker {
    private var applied: Set<Int>? = null

    /** Reads the list with [read] and records it as the one the next recorder is built with. */
    @Synchronized
    fun take(read: () -> List<Int>): List<Int> {
        val list = read()
        applied = list.toSet()
        return list
    }

    /** True when a recorder was built and [now] is a different list from the one it was built with. */
    @Synchronized
    fun needsRebuild(now: List<Int>): Boolean {
        val built = applied ?: return false
        return built != now.toSet()
    }
}
