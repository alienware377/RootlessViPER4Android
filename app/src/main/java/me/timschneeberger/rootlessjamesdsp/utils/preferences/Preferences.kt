package me.timschneeberger.rootlessjamesdsp.utils.preferences

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.flavor.CrashlyticsImpl
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass

class Preferences(val context: Context) {

    inner class App : AbstractPreferences(context) {
        override fun namespace() = Constants.PREF_APP
    }

    inner class Var : AbstractPreferences(context) {
        override fun namespace() = Constants.PREF_VAR
    }

    abstract class AbstractPreferences(val context: Context) {
        abstract fun namespace(): String

        /** The preference key a string resource names; open so a test can do without a real Context. */
        protected open fun keyOf(@StringRes nameRes: Int): String = context.getString(nameRes)

        val preferences: SharedPreferences by lazy {
            context.getSharedPreferences(namespace(), Context.MODE_PRIVATE)
        }

        // Read from the main, IO and capture threads alike.
        private val defaultCache = ConcurrentHashMap<String, Any>()

        // The last value handed to the crash reporter for each key, so a read only builds
        // the report key and calls out when the value is not what was last reported.
        private val reported = ConcurrentHashMap<String, Any>()

        private fun report(key: String, value: Any) {
            if (reported[key] == value) return
            reported[key] = value
            CrashlyticsImpl.setCustomKey("${namespace()}_$key", value.toString())
        }

        /**
         * @remarks This function takes a StringRes pointing to a preference key.
         *          There MUST be a default value with the same key name in defaults.xml,
         *          otherwise an exception will be thrown when loading the default value.
         *
         * @return Returns the current value of the preference or the default value if none is set
         */
        @Suppress("UNCHECKED_CAST")
        fun <T : Any> get(@StringRes nameRes: Int, default: T? = null, type: KClass<T>): T {
            val key = keyOf(nameRes)
            val defValue = default ?: getDefault(nameRes, type)

            return when(type) {
                Boolean::class -> preferences.getBoolean(key, defValue as Boolean) as T
                String::class -> preferences.getString(key, defValue as String) as T
                Int::class -> preferences.getInt(key, defValue as Int) as T
                Long::class -> preferences.getLong(key, defValue as Long) as T
                Float::class -> preferences.getFloat(key, defValue as Float) as T
                else -> throw IllegalArgumentException("Unknown type ${type.qualifiedName}")
            }.also {
                report(key, it)
            }
        }

        inline fun <reified T : Any> get(@StringRes nameRes: Int): T {
            return get<T>(nameRes, null, T::class)
        }

        @Suppress("UNCHECKED_CAST")
        fun <T : Any> getDefault(@StringRes nameRes: Int, type: KClass<T>): T {
            val key = keyOf(nameRes)
            return if(defaultCache.containsKey(key)) {
                defaultCache[key] as T
            }
            else {
                @SuppressLint("DiscouragedApi")
                val defaultRes = context.resources.getIdentifier(
                    "default_$key",
                    when(type)
                    {
                        Boolean::class -> "bool"
                        String::class -> "string"
                        Int::class -> "integer"
                        Long::class -> "integer"
                        Float::class -> "integer"
                        else -> throw IllegalArgumentException("Unknown type ${type.qualifiedName}")
                    },
                    context.packageName
                )

                if(defaultRes == 0) {
                    throw IllegalStateException("Preference key '$key' has no default set")
                }

                (when(type) {
                    Boolean::class -> context.resources.getBoolean(defaultRes)
                    String::class -> context.resources.getString(defaultRes)
                    Int::class -> context.resources.getInteger(defaultRes)
                    Long::class -> context.resources.getInteger(defaultRes).toLong()
                    Float::class -> context.resources.getInteger(defaultRes).toFloat()
                    else -> throw IllegalArgumentException("Unknown type")
                } as T).also {
                    defaultCache[key] = it as Any
                }
            }
        }

        inline fun <reified T : Any> getDefault(@StringRes nameRes: Int): T {
            return getDefault(nameRes, T::class)
        }

        @SuppressLint("ApplySharedPref")
        fun <T : Any> reset(@StringRes nameRes: Int, async: Boolean = true, type: KClass<T>) {
            set(nameRes, getDefault(nameRes, type), async, type)
        }

        inline fun <reified T : Any> reset(@StringRes nameRes: Int, async: Boolean = true) {
            return reset(nameRes, async, T::class)
        }

        @SuppressLint("ApplySharedPref")
        fun <T : Any> set(@StringRes nameRes: Int, value: T, async: Boolean = true, type: KClass<T>) {
            val key = keyOf(nameRes)
            val edit = preferences.edit()
            report(key, value)

            when(type) {
                Boolean::class -> edit.putBoolean(key, value as Boolean)
                String::class -> edit.putString(key, value as String)
                Int::class -> edit.putInt(key, value as Int)
                Long::class -> edit.putLong(key, value as Long)
                Float::class -> edit.putFloat(key, value as Float)
                else -> throw IllegalArgumentException("Unknown type ${type.qualifiedName}")
            }.run {
                if(async)
                    apply()
                else
                    commit()
            }
        }

        inline fun <reified T : Any> set(@StringRes nameRes: Int, value: T, async: Boolean = true) {
            set(nameRes, value, async, T::class)
        }

        open fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            preferences.registerOnSharedPreferenceChangeListener(listener)
        }

        open fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            preferences.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
}