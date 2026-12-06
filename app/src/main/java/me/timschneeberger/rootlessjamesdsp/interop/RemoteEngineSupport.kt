package me.timschneeberger.rootlessjamesdsp.interop

/**
 * Remembers an answer that was found, and asks again when there was none or
 * after [invalidate]. A lookup that throws is not remembered either.
 */
internal class CachedLookup<T : Any>(private val lookup: () -> T?) {
    @Volatile private var value: T? = null

    fun get(): T? = value ?: lookup()?.also { value = it }

    fun invalidate() {
        value = null
    }
}

/**
 * Says whether a value is worth announcing: only when it differs from the one
 * announced last. [forget] makes the next one count again, for when something
 * else announced in between (the engine closing says 0).
 */
internal class ChangeAnnouncer {
    private var last = Float.NaN

    @Synchronized
    fun shouldAnnounce(value: Float): Boolean {
        if (value == last) return false
        last = value
        return true
    }

    @Synchronized
    fun forget() {
        last = Float.NaN
    }
}
