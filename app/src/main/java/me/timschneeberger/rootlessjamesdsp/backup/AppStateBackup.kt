package me.timschneeberger.rootlessjamesdsp.backup

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp

/**
 * The parts of a backup that are not effect settings: the app's own settings
 * and the excluded apps list.
 *
 * Both are stored as JSON in the archive's "app" folder. Older versions only
 * extract the files they know, so they restore the rest of a backup made here
 * and leave these out.
 *
 * Anything new the app stores has to end up in a backup too: a new app setting
 * is carried automatically unless it is listed in [localKeys]; a new settings
 * file or database needs a place in [BackupManager.backupSources] and in the
 * restore, and BackupCoverageTest fails until it has one or is listed there as
 * deliberately left out.
 */
object AppStateBackup {
    const val DIR = "app"
    const val FILE_SETTINGS = "$DIR/settings.json"
    const val FILE_EXCLUDED_APPS = "$DIR/excluded_apps.json"

    /**
     * App settings that describe this phone or this install rather than a
     * choice, so a restore must not carry them over: setup and notice state,
     * update checks, measured speeds and the backup folder (a folder grant
     * only this install holds).
     */
    internal val localKeys = intArrayOf(
        R.string.key_first_boot,
        R.string.key_snooze_translation_notice,
        R.string.key_assets_installed_version,
        R.string.key_android15_screenrecord_restriction_seen,
        R.string.key_update_check_timeout,
        R.string.key_update_check_skip,
        R.string.key_reset_proc_mode_fix_applied,
        R.string.key_is_activity_active,
        R.string.key_is_app_compat_activity_active,
        R.string.key_powered_on,
        R.string.key_benchmark_c0,
        R.string.key_benchmark_c1,
        R.string.key_audioformat_low_latency_status,
        R.string.key_backup_location,
        R.string.key_debug_database,
    )

    fun localKeyNames(ctx: Context): Set<String> = localKeys.map(ctx::getString).toSet()

    /** Every setting in [all] except [skip], as JSON with each value's type, in key order. */
    fun encodeSettings(all: Map<String, *>, skip: Set<String>): String {
        val root = JsonObject()
        for (key in all.keys.filter { it !in skip }.sorted()) {
            val entry = JsonObject()
            when (val v = all[key]) {
                is Boolean -> { entry.addProperty("type", "boolean"); entry.addProperty("value", v) }
                is Int -> { entry.addProperty("type", "int"); entry.addProperty("value", v) }
                is Long -> { entry.addProperty("type", "long"); entry.addProperty("value", v) }
                is Float -> { entry.addProperty("type", "float"); entry.addProperty("value", v) }
                is String -> { entry.addProperty("type", "string"); entry.addProperty("value", v) }
                is Set<*> -> {
                    entry.addProperty("type", "set")
                    entry.add("value", JsonArray().apply {
                        v.filterIsInstance<String>().sorted().forEach { add(it) }
                    })
                }
                else -> continue
            }
            root.add(key, entry)
        }
        return root.toString()
    }

    /** The settings [encodeSettings] wrote; an entry it cannot read is left out. */
    fun decodeSettings(json: String): Map<String, Any> {
        val out = linkedMapOf<String, Any>()
        val root = JsonParser.parseString(json).asJsonObject
        for ((key, element) in root.entrySet()) {
            runCatching {
                val entry = element.asJsonObject
                val value = entry.get("value")
                out[key] = when (entry.get("type").asString) {
                    "boolean" -> value.asBoolean
                    "int" -> value.asInt
                    "long" -> value.asLong
                    "float" -> value.asFloat
                    "string" -> value.asString
                    "set" -> value.asJsonArray.map { it.asString }.toSet()
                    else -> return@runCatching
                }
            }
        }
        return out
    }

    fun applySettings(editor: SharedPreferences.Editor, values: Map<String, Any>, skip: Set<String>) {
        for ((key, value) in values) {
            if (key in skip) continue
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            }
        }
    }

    /**
     * The excluded apps, by package name. The uid is kept for reference only:
     * it differs between phones, so a restore looks it up again.
     */
    fun encodeExcludedApps(apps: List<BlockedApp>): String {
        val root = JsonArray()
        apps.filter { !it.packageName.isNullOrBlank() }
            .sortedBy { it.packageName }
            .forEach { app ->
                root.add(JsonObject().apply {
                    addProperty("package", app.packageName)
                    addProperty("name", app.appName)
                    addProperty("uid", app.uid)
                })
            }
        return root.toString()
    }

    fun decodeExcludedApps(json: String): List<BlockedApp> =
        JsonParser.parseString(json).asJsonArray.mapNotNull { element ->
            runCatching {
                val o = element.asJsonObject
                val pkg = o.get("package")?.takeUnless { it.isJsonNull }?.asString
                if (pkg.isNullOrBlank()) return@runCatching null
                BlockedApp(
                    o.get("uid")?.takeUnless { it.isJsonNull }?.asInt ?: -1,
                    pkg,
                    o.get("name")?.takeUnless { it.isJsonNull }?.asString
                )
            }.getOrNull()
        }
}
