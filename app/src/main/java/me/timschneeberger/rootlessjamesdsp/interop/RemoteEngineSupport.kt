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

/**
 * The one effect an engine holds, and the rule that once the engine is closed
 * no effect may be installed again. The engine is closed from the main
 * thread while a sync on another thread may be replacing a crashed effect;
 * without this the sync could make a new effect on a closed engine that
 * nothing would ever release.
 */
internal class EffectSlot<T : Any>(private val release: (T) -> Unit) {
    private val lock = Any()

    @Volatile var current: T? = null
        private set

    @Volatile var closed = false
        private set

    /** Closes for good and releases what is held. A later [install] releases what it is given. */
    fun close() {
        closed = true
        synchronized(lock) {
            current?.let(release)
            current = null
        }
    }

    /** Lets go of the held effect so a new one can be made. False, with nothing done, once closed. */
    fun releaseCurrent(): Boolean = synchronized(lock) {
        if (closed) return false
        current?.let(release)
        current = null
        true
    }

    /**
     * Holds [fresh] and runs [whileHeld] with it before [close] can get in, so
     * what the caller sets up for it is never set up for a closed engine.
     * Once closed, releases [fresh] instead and returns false.
     */
    fun install(fresh: T, whileHeld: (T) -> Unit = {}): Boolean = synchronized(lock) {
        if (closed) {
            release(fresh)
            return false
        }
        current = fresh
        whileHeld(fresh)
        true
    }
}
