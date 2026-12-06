package me.timschneeberger.rootlessjamesdsp.utils.preferences

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.CountingPrefsContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class PreferencesTest {
    /** A map-backed store with a working editor; the real one lives in the framework. */
    private class MapPrefs : SharedPreferences {
        val map = ConcurrentHashMap<String, Any>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String, defValue: String?) = map[key] as String? ?: defValue
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String, defValue: Int) = map[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long) = map[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float) = map[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = map[key] as Boolean? ?: defValue
        override fun contains(key: String) = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val puts = HashMap<String, Any>()
            override fun putString(key: String, value: String?) = apply { puts[key] = value!! }
            override fun putStringSet(key: String, values: MutableSet<String>?) = this
            override fun putInt(key: String, value: Int) = apply { puts[key] = value }
            override fun putLong(key: String, value: Long) = apply { puts[key] = value }
            override fun putFloat(key: String, value: Float) = apply { puts[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { puts[key] = value }
            override fun remove(key: String) = this
            override fun clear() = this
            override fun commit(): Boolean { map.putAll(puts); return true }
            override fun apply() { map.putAll(puts) }
        }
    }

    /** Looks defaults up by name, as the app's resources would: every boolean default is true. */
    private class FakeResources(val lookups: AtomicInteger) : Resources(null, null, null) {
        override fun getIdentifier(name: String, defType: String, defPackage: String): Int {
            lookups.incrementAndGet()
            // A little work between the lookup and the read, so a race has room to show.
            Thread.yield()
            return if (name.startsWith("default_") && defType == "bool") 1 else 0
        }
        override fun getBoolean(id: Int) = true
    }

    // Context.getString cannot be faked on the JVM, so the keys are resolved here instead.
    private class TestPrefs(context: android.content.Context) : Preferences.AbstractPreferences(context) {
        override fun namespace() = "test"
        override fun keyOf(nameRes: Int): String = CountingPrefsContext.idToValue[nameRes]!!
    }

    private class FakeContext : ContextWrapper(null) {
        val lookups = AtomicInteger()
        private val res = FakeResources(lookups)
        val store = MapPrefs()
        override fun getResources(): Resources = res
        override fun getPackageName() = "test.pkg"
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = store
    }

    @Test
    fun readsAndWritesRoundTrip() {
        val ctx = FakeContext()
        val prefs = TestPrefs(ctx)

        // Nothing stored: the default.
        assertTrue(prefs.get<Boolean>(R.string.key_powered_on))

        prefs.set(R.string.key_powered_on, false)
        assertFalse(prefs.get<Boolean>(R.string.key_powered_on))

        prefs.set(R.string.key_powered_on, true, async = false)
        assertTrue(prefs.get<Boolean>(R.string.key_powered_on))

        // A value written elsewhere, behind this class's back, is read as it is.
        ctx.store.map[CountingPrefsContext.idToValue[R.string.key_powered_on]!!] = false
        assertFalse(prefs.get<Boolean>(R.string.key_powered_on))
    }

    @Test
    fun resetGoesBackToTheDefault() {
        val prefs = TestPrefs(FakeContext())
        prefs.set(R.string.key_geq_enable, false)
        prefs.reset<Boolean>(R.string.key_geq_enable)
        assertTrue(prefs.get<Boolean>(R.string.key_geq_enable))
    }

    @Test
    fun defaultsAreSafeToFetchFromSeveralThreads() {
        // Every string resource stands in for a key, so the cache is filled with
        // hundreds of entries by all threads at once and has to grow while they do.
        val ids = CountingPrefsContext.idToValue.entries.distinctBy { it.value }.map { it.key }
        assertTrue(ids.size > 500)
        val ctx = FakeContext()
        val prefs = TestPrefs(ctx)
        val threads = 8
        val start = CountDownLatch(1)
        val wrong = AtomicInteger()
        val errors = ConcurrentHashMap<String, Throwable>()
        val workers = (0 until threads).map { t ->
            thread {
                start.await()
                try {
                    // Each thread walks the keys from its own start, so they meet new keys together.
                    for (n in ids.indices) {
                        val id = ids[(n + t * ids.size / threads) % ids.size]
                        if (!prefs.getDefault<Boolean>(id)) wrong.incrementAndGet()
                    }
                } catch (e: Throwable) {
                    errors["thread $t"] = e
                }
            }
        }
        start.countDown()
        workers.forEach { it.join() }
        assertTrue(errors.toString(), errors.isEmpty())
        assertEquals(0, wrong.get())

        // No entry was lost to a race: every key is cached.
        val field = Preferences.AbstractPreferences::class.java.getDeclaredField("defaultCache")
        field.isAccessible = true
        assertEquals(ids.size, (field.get(prefs) as Map<*, *>).size)
    }
}
