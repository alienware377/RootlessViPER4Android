package me.timschneeberger.rootlessjamesdsp.globalfx

/**
 * Remembers the last result of a pure computation and the inputs it came
 * from. Global mode rebuilds its plan on every settings change, and most of
 * them come from cards it does not use; the fit behind the plan is expensive
 * (a few thousand bins, a queue entry per pair of bins), so the same inputs
 * return the same plan without running it again.
 *
 * Not thread safe: it belongs to the effect thread.
 */
class PlanMemo<K, V : Any> {
    private var key: K? = null
    private var value: V? = null

    /** How many times [build] has had to run. */
    var builds = 0
        private set

    fun get(inputs: K, build: () -> V): V {
        val cached = value
        if (cached != null && key == inputs) return cached
        val built = build()
        builds++
        key = inputs
        value = built
        return built
    }

    /** Forget the result, for when something the inputs do not capture changed. */
    fun clear() {
        key = null
        value = null
    }
}
