package me.timschneeberger.rootlessjamesdsp.interop

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import me.timschneeberger.rootlessjamesdsp.flavor.CrashlyticsImpl
import kotlin.reflect.KClass

class PreferenceCache(
    val context: Context,
    /** How a key resource turns into its name; only tests need to change it. */
    private val keyName: (Int) -> String = { context.getString(it) },
) {
    val changedNamespaces = ArrayList<String>()

    // Remembered per namespace, not per key name. Nothing reads the same key
    // from two namespaces today, but one preference key IS already shared by
    // two cards (the parametric EQ screen reuses the graphic EQ's
    // linear-phase key), so it is one line of engine code away from being
    // live, and the failure it produces is silent and very hard to see.
    //
    // What this list decides is whether a namespace's parameters get sent to
    // the engine at all. With a name-only cache, two namespaces sharing a key
    // overwrite each other's remembered value every sync. Mostly that marks
    // both as changed when neither is, which merely wastes work. But when the
    // value left behind by the other namespace happens to equal the new one,
    // the change reads as no change, the namespace is never marked, and the
    // control the user just moved is never applied.
    private val values = HashMap<String, HashMap<String, Any>>()
    private var selectedNamespace: String? = null
    private var selectedPrefs: SharedPreferences? = null

    /** Key names by resource id; they do not change while the app runs. */
    private val names = HashMap<Int, String>()

    /**
     * Picks the namespace the next [get] calls read from. The preferences
     * object is fetched once here rather than once per key: it is opened in
     * multi-process mode, so every fetch checks the file for a change made by
     * someone else (a preset or a backup is written straight to the file),
     * which is a system call. One check per namespace per sync is enough,
     * since whoever wrote the file asks for a new sync afterwards.
     */
    fun select(namespace: String) {
        selectedNamespace = namespace
        selectedPrefs = getPreferences(context, namespace)
    }

    fun clear() {
        try {
            values.clear()
        }
        catch (_: Exception) {}
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(@StringRes nameRes: Int, default: T, type: KClass<T>): T {
        val namespace = selectedNamespace
            ?: throw IllegalStateException("No active namespace selected")
        val prefs = selectedPrefs
            ?: throw IllegalStateException("No active namespace selected")

        val name = names.getOrPut(nameRes) { keyName(nameRes) }
        val current = read(prefs, name, default, type)

        val previous = values.getOrPut(namespace) { HashMap() }.put(name, current as Any)
        if (previous == null || previous != current) {
            if (!changedNamespaces.contains(namespace))
                changedNamespaces.add(namespace)
            // Crash reports carry the last settings the engine was given. Only
            // a value that moved needs sending, the rest is already there.
            CrashlyticsImpl.setCustomKey("dsp_$name", current.toString())
        }
        return current
    }

    inline fun <reified T : Any> get(@StringRes nameRes: Int, default: T) =
        get(nameRes, default, T::class)

    fun markChangesAsCommitted() {
        changedNamespaces.clear()
    }

    companion object {
        @Suppress("DEPRECATION")
        fun getPreferences(
            context: Context,
            namespace: String,
        ): SharedPreferences {
            return context.getSharedPreferences(namespace, Context.MODE_MULTI_PROCESS)
        }

        @Suppress("UNCHECKED_CAST")
        private fun <T : Any> read(prefs: SharedPreferences, name: String, default: T, type: KClass<T>): T =
            when(type) {
                Boolean::class -> prefs.getBoolean(name, default as Boolean) as T
                String::class -> prefs.getString(name, default as String) as T
                Int::class -> prefs.getInt(name, default as Int) as T
                Float::class -> prefs.getFloat(name, default as Float) as T
                else -> throw IllegalArgumentException("Unknown type")
            }

        fun <T : Any> uncachedGet(
            context: Context,
            namespace: String,
            @StringRes nameRes: Int,
            default: T,
            type: KClass<T>
        ): T = read(getPreferences(context, namespace), context.getString(nameRes), default, type)

        /** Reads from preferences the caller already opened, so one namespace costs one lookup. */
        fun <T : Any> uncachedGet(prefs: SharedPreferences, name: String, default: T, type: KClass<T>): T =
            read(prefs, name, default, type)

        inline fun <reified T : Any> uncachedGet(
            context: Context,
            namespace: String,
            @StringRes nameRes: Int,
            default: T
        ) = uncachedGet(context, namespace, nameRes, default, T::class)
    }
}
