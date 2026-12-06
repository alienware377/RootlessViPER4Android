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
