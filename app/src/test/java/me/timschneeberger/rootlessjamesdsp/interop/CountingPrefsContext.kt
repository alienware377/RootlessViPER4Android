package me.timschneeberger.rootlessjamesdsp.interop

import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory

/**
 * A Context for engine and preference tests: string resources come from the
 * real res/values files, preferences live in memory and every
 * getSharedPreferences call is counted (on a device, each one in multi-process
 * mode costs a stat of the file).
 */
class CountingPrefsContext(private val dir: File) : ContextWrapper(null) {
    private val prefs = ConcurrentHashMap<String, MemoryPrefs>()
    val prefsFetches = AtomicInteger()

    /** Called with the namespace each time its preferences are fetched, so a test can act between two cards' reads. */
    @Volatile
    var onFetch: ((String) -> Unit)? = null

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        prefsFetches.incrementAndGet()
        onFetch?.invoke(name)
        return prefs.getOrPut(name) { MemoryPrefs() }
    }

    override fun getFilesDir(): File = dir
    override fun getExternalFilesDir(type: String?): File = dir

    /** Writes a value the way another process or a preset import would. */
    fun put(namespace: String, keyRes: Int, value: Any) {
        val p = prefs.getOrPut(namespace) { MemoryPrefs() }
        p.map[idToValue[keyRes]!!] = value
    }

    class MemoryPrefs : SharedPreferences {
        val map = ConcurrentHashMap<String, Any>()
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String, defValue: String?) = map[key] as String? ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?) =
            (map[key] as Set<String>?)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int) = map[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long) = map[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float) = map[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean) = map[key] as Boolean? ?: defValue
        override fun contains(key: String) = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    companion object {
        /** Every <string> in res/values, by name. */
        private val nameToValue: Map<String, String> by lazy {
            val out = HashMap<String, String>()
            val res = File("src/main/res/values")
            val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            res.listFiles { f -> f.extension == "xml" }!!.forEach { f ->
                val nodes = builder.parse(f).getElementsByTagName("string")
                for (i in 0 until nodes.length) {
                    val n = nodes.item(i)
                    out[n.attributes.getNamedItem("name").nodeValue] = n.textContent
                }
            }
            out
        }

        /** Resource id to string value, through the generated R.string fields. */
        val idToValue: Map<Int, String> by lazy {
            val out = HashMap<Int, String>()
            val cls = Class.forName("me.timschneeberger.rootlessjamesdsp.R\$string")
            cls.fields.forEach { f ->
                nameToValue[f.name]?.let { out[f.getInt(null)] = it }
            }
            out
        }
    }
}
