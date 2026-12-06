package me.timschneeberger.rootlessjamesdsp.interop

import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PreferenceCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun cacheFor(ctx: CountingPrefsContext) =
        PreferenceCache(ctx) { CountingPrefsContext.idToValue.getValue(it) }

    /** The cache as it was before: fetches the preferences again for every key. */
    private class ReferenceCache(val ctx: CountingPrefsContext) {
        val changed = ArrayList<String>()
        private val seen = HashMap<String, Any>()
        private var ns: String? = null
        fun select(n: String) { ns = n }
        fun clear() = seen.clear()
        inline fun <reified T : Any> get(res: Int, default: T): T {
            val name = CountingPrefsContext.idToValue.getValue(res)
            val current = PreferenceCache.getPreferences(ctx, ns!!).let {
                when (T::class) {
                    Boolean::class -> it.getBoolean(name, default as Boolean)
                    Float::class -> it.getFloat(name, default as Float)
                    String::class -> it.getString(name, default as String)
                    else -> it.getInt(name, default as Int)
                } as T
            }
            val key = "$ns/$name"
            val unchanged = seen.containsKey(key) && seen[key] == current
            if (!unchanged && !changed.contains(ns)) changed.add(ns!!)
            seen[key] = current
            return current
        }
    }

    /** One pass over a few cards, shaped like a sync. */
    private fun pass(c: PreferenceCache): List<Any> {
        val out = ArrayList<Any>()
        c.select(Constants.PREF_BASS)
        out += c.get(R.string.key_bass_enable, false)
        out += c.get(R.string.key_bass_max_gain, 5f)
        c.select(Constants.PREF_OUTPUT)
        out += c.get(R.string.key_output_postgain, 0f)
        out += c.get(R.string.key_limiter_mode, "0")
        c.select(Constants.PREF_REVERB)
        out += c.get(R.string.key_reverb_enable, false)
        out += c.get(R.string.key_reverb_preset, "15")
        return out
    }

    private fun pass(c: ReferenceCache): List<Any> {
        val out = ArrayList<Any>()
        c.select(Constants.PREF_BASS)
        out += c.get(R.string.key_bass_enable, false)
        out += c.get(R.string.key_bass_max_gain, 5f)
        c.select(Constants.PREF_OUTPUT)
        out += c.get(R.string.key_output_postgain, 0f)
        out += c.get(R.string.key_limiter_mode, "0")
        c.select(Constants.PREF_REVERB)
        out += c.get(R.string.key_reverb_enable, false)
        out += c.get(R.string.key_reverb_preset, "15")
        return out
    }

    @Test
    fun valuesAndChangedNamespacesMatchTheOldCacheThroughAScriptedSequence() {
        val ctx = CountingPrefsContext(tmp.root)
        val now = cacheFor(ctx)
        val before = ReferenceCache(ctx)

        val steps: List<() -> Unit> = listOf(
            { },                                                               // first read: everything is new
            { },                                                               // nothing moved
            { ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, 8f) },  // one card
            { ctx.put(Constants.PREF_BASS, R.string.key_bass_max_gain, 8f) },  // same value written again
            { ctx.put(Constants.PREF_OUTPUT, R.string.key_output_postgain, -3f)
              ctx.put(Constants.PREF_REVERB, R.string.key_reverb_enable, true) }, // two at once
            { ctx.put(Constants.PREF_REVERB, R.string.key_reverb_preset, "3") }, // a file rewritten behind the app's back
            { },
        )
        for ((i, step) in steps.withIndex()) {
            step()
            val a = pass(now)
            val b = pass(before)
            assertEquals("values, step $i", b, a)
            assertEquals("changed, step $i", before.changed, now.changedNamespaces)
            now.markChangesAsCommitted(); before.changed.clear()
        }

        // After a clear everything counts as new again.
        now.clear(); before.clear()
        pass(now); pass(before)
        assertEquals(before.changed, now.changedNamespaces)
        assertEquals(3, now.changedNamespaces.size)
    }

    @Test
    fun theSameKeyInTwoNamespacesIsTrackedPerNamespace() {
        val ctx = CountingPrefsContext(tmp.root)
        val c = cacheFor(ctx)
        ctx.put(Constants.PREF_GEQ, R.string.key_geq_linear_phase, true)
        ctx.put(Constants.PREF_PEQ, R.string.key_geq_linear_phase, true)
        for (ns in listOf(Constants.PREF_GEQ, Constants.PREF_PEQ)) {
            c.select(ns); c.get(R.string.key_geq_linear_phase, false)
        }
        c.markChangesAsCommitted()
        // Only the second card's copy moves; the first one's same value must not hide it.
        ctx.put(Constants.PREF_PEQ, R.string.key_geq_linear_phase, false)
        for (ns in listOf(Constants.PREF_GEQ, Constants.PREF_PEQ)) {
            c.select(ns); c.get(R.string.key_geq_linear_phase, false)
        }
        assertEquals(listOf(Constants.PREF_PEQ), c.changedNamespaces)
    }

    @Test
    fun preferencesAreFetchedOncePerNamespaceNotOncePerKey() {
        val ctx = CountingPrefsContext(tmp.root)
        val c = cacheFor(ctx)
        ctx.prefsFetches.set(0)
        pass(c)
        // Three namespaces, six keys.
        assertEquals(3, ctx.prefsFetches.get())

        ctx.prefsFetches.set(0)
        pass(ReferenceCache(ctx))
        assertEquals(6, ctx.prefsFetches.get())
    }
}
