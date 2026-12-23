package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File

/**
 * The links from outputs to saved presets, as a map of profile id to the
 * preset's file name in the Presets folder. Nothing here touches Android, so
 * the rules can be tested on their own.
 */
object PresetLinks {
    sealed interface Resolved {
        /** No preset chosen: the output keeps the settings it last had */
        object Own : Resolved
        data class Linked(val name: String) : Resolved
        /** A preset was chosen, but its file is not there right now */
        data class Missing(val name: String) : Resolved
    }

    fun decode(json: String?): Map<String, String> {
        if (json.isNullOrBlank())
            return emptyMap()
        return try {
            Json.decodeFromString<Map<String, String>>(json)
                .filter { it.key.isNotBlank() && it.value.isNotBlank() }
        } catch (ex: Exception) {
            Timber.w(ex, "Unreadable preset links")
            emptyMap()
        }
    }

    /** Sorted, so the same links always give the same text and an unchanged backup stays unchanged */
    fun encode(links: Map<String, String>): String =
        Json.encodeToString<Map<String, String>>(LinkedHashMap(links.toSortedMap()))

    /**
     * A link is never dropped just because the file is missing: during a
     * restore, or before a preset is imported again, it comes back. Until then
     * the output falls back to its own settings.
     */
    fun resolve(links: Map<String, String>, profileId: String, exists: (String) -> Boolean): Resolved {
        val name = links[profileId] ?: return Resolved.Own
        return if (exists(name)) Resolved.Linked(name) else Resolved.Missing(name)
    }

    fun withLink(links: Map<String, String>, profileId: String, name: String?): Map<String, String> =
        links.toMutableMap().apply {
            if (name.isNullOrBlank()) remove(profileId) else put(profileId, name)
        }

    /** A preset file was renamed: every output that loads it follows */
    fun renamed(links: Map<String, String>, oldName: String, newName: String): Map<String, String> =
        links.mapValues { (_, v) -> if (v == oldName) newName else v }

    /** A preset file was deleted: the outputs that loaded it go back to their own settings */
    fun removed(links: Map<String, String>, name: String): Map<String, String> =
        links.filterValues { it != name }

    /**
     * Whether deleting preset [name] takes the link of the output playing now
     * ([currentId]), so its own settings have to be loaded straight away.
     */
    fun removalHitsPlaying(links: Map<String, String>, currentId: String?, name: String): Boolean =
        currentId != null && links[currentId] == name

    fun withoutProfiles(links: Map<String, String>, ids: Collection<String>): Map<String, String> =
        links.filterKeys { it !in ids }

    /**
     * Whether the settings playing on an output came from its linked preset.
     * Those are never written into the output's own snapshot, so removing the
     * link, or losing the file, brings back what it had before it was linked.
     * [loadedFromLink] is what the last load did, or null when that is not
     * known (after the app restarted); the link decides then.
     */
    fun playingFromLink(loadedFromLink: Boolean?, link: Resolved): Boolean =
        loadedFromLink ?: (link is Resolved.Linked)

    /** Copying one output to others copies its link too, or clears theirs when it has none */
    fun copied(links: Map<String, String>, sourceId: String, destIds: Collection<String>): Map<String, String> {
        val source = links[sourceId]
        return links.toMutableMap().apply {
            destIds.forEach { if (source == null) remove(it) else put(it, source) }
        }
    }
}

/**
 * A saved preset per output.
 *
 * Without a link an output keeps whatever it was last set to, which is how
 * device profiles have always worked. With a link, switching to that output
 * loads the chosen preset every time, so a mistaken switch or an edit made
 * on the wrong output cannot change what it sounds like. Edits made while a
 * linked output plays are only kept by saving them into the preset.
 */
object ProfilePresets : KoinComponent {
    private val prefs: Preferences.App by inject()

    private fun links(): Map<String, String> =
        PresetLinks.decode(prefs.get<String>(R.string.key_profile_preset_links))

    private fun store(links: Map<String, String>) =
        prefs.set(R.string.key_profile_preset_links, PresetLinks.encode(links), async = false)

    private fun update(change: (Map<String, String>) -> Map<String, String>) {
        val old = links()
        val new = change(old)
        if (new != old)
            store(new)
    }

    fun exists(name: String): Boolean = runCatching { Preset(name).file().isFile }.getOrDefault(false)

    fun resolve(profileId: String): PresetLinks.Resolved =
        PresetLinks.resolve(links(), profileId, ::exists)

    fun setLink(profileId: String, name: String?) = update { PresetLinks.withLink(it, profileId, name) }
    fun renamed(oldName: String, newName: String) = update { PresetLinks.renamed(it, oldName, newName) }

    /**
     * Preset [name] was deleted. The output playing now goes back to its own
     * settings at once if it loaded that preset, so what plays matches what
     * the screens show.
     */
    fun removed(context: Context, name: String) {
        val app = context.applicationContext as? MainApplication
        val current = app?.profileManager?.currentProfileId()
        val hitsPlaying = PresetLinks.removalHitsPlaying(links(), current, name)
        update { PresetLinks.removed(it, name) }
        if (hitsPlaying && current != null)
            app?.profileManager?.onLinkChanged(current, wasLinked = true)
    }

    fun dropProfiles(ids: Collection<String>) = update { PresetLinks.withoutProfiles(it, ids) }
    fun copyLink(sourceId: String, destIds: Collection<String>) = update { PresetLinks.copied(it, sourceId, destIds) }

    fun displayName(name: String) = File(name).nameWithoutExtension

    private fun savedPresets(context: Context): List<String> =
        File(context.getExternalFilesDir(null), "Presets")
            .listFiles()
            ?.filter { it.isFile && FileLibraryPreference.matchesType("Presets", it.name) }
            ?.map { it.name }
            ?.sortedWith(String.CASE_INSENSITIVE_ORDER)
            ?: emptyList()

    /** The card's line for an output: its name, and the preset it loads if any */
    fun describe(context: Context, outputName: String, profileId: String): String =
        when (val r = resolve(profileId)) {
            PresetLinks.Resolved.Own -> outputName
            is PresetLinks.Resolved.Linked ->
                context.getString(R.string.device_profile_linked_preset, outputName, displayName(r.name))
            is PresetLinks.Resolved.Missing ->
                context.getString(R.string.device_profile_linked_preset, outputName,
                    context.getString(R.string.profile_presets_missing, displayName(r.name)))
        }

    private fun describeChoice(context: Context, r: PresetLinks.Resolved): String = when (r) {
        PresetLinks.Resolved.Own -> context.getString(R.string.profile_presets_own_short)
        is PresetLinks.Resolved.Linked -> displayName(r.name)
        is PresetLinks.Resolved.Missing -> context.getString(R.string.profile_presets_missing, displayName(r.name))
    }

    /** Every known output with what it loads; tap one to change it */
    fun showLinksDialog(context: Context, onDone: (() -> Unit)? = null) {
        val app = context.applicationContext as? MainApplication ?: return
        val profiles = app.profileManager.allProfiles
        if (profiles.isEmpty()) {
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.profile_presets_title)
                .setMessage(R.string.profile_power_outputs_none)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val current = app.profileManager.currentProfileId()
        val items = profiles.map { p ->
            val name = if (p.id == current) context.getString(R.string.profile_presets_now_playing, p.name) else p.name
            context.getString(R.string.profile_presets_item, name, describeChoice(context, resolve(p.id)))
        }.toTypedArray<CharSequence>()

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.profile_presets_title)
            .setItems(items) { _, which -> showChoiceDialog(context, profiles[which], onDone) }
            .setPositiveButton(android.R.string.ok) { _, _ -> onDone?.invoke() }
            .show()
    }

    private fun showChoiceDialog(context: Context, profile: ProfileManager.Profile, onDone: (() -> Unit)?) {
        val presets = savedPresets(context)
        val linked = links()[profile.id]
        if (presets.isEmpty() && linked == null) {
            MaterialAlertDialogBuilder(context)
                .setTitle(profile.name)
                .setMessage(R.string.profile_presets_none_saved)
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener { showLinksDialog(context, onDone) }
                .show()
            return
        }

        // A missing preset stays on the list, so it is clear what the output is still set to
        val choices: List<String?> = listOf<String?>(null) + presets +
            (if (linked != null && linked !in presets) listOf(linked) else emptyList())
        val labels = choices.map { name ->
            when {
                name == null -> context.getString(R.string.profile_presets_own)
                name in presets -> displayName(name)
                else -> context.getString(R.string.profile_presets_missing, displayName(name))
            }
        }.toTypedArray<CharSequence>()

        MaterialAlertDialogBuilder(context)
            .setTitle(profile.name)
            .setSingleChoiceItems(labels, choices.indexOf(linked).coerceAtLeast(0)) { dialog, which ->
                choose(context, profile, choices[which])
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            // Back to the list of outputs, however this one was closed
            .setOnDismissListener { showLinksDialog(context, onDone) }
            .show()
    }

    private fun choose(context: Context, profile: ProfileManager.Profile, name: String?) {
        if (links()[profile.id] == name)
            return
        val wasLinked = resolve(profile.id) is PresetLinks.Resolved.Linked
        setLink(profile.id, name)
        // Switching only happens when the output changes, so the output
        // playing now gets its new preset, or its own settings, straight away
        val app = context.applicationContext as? MainApplication ?: return
        if (app.profileManager.onLinkChanged(profile.id, wasLinked) && name != null)
            context.toast(context.getString(R.string.filelibrary_preset_loaded, displayName(name)))
    }

    /** Write the current settings into the preset the playing output loads */
    fun saveCurrentToLinked(context: Context) {
        val app = context.applicationContext as? MainApplication ?: return
        val id = app.profileManager.currentProfileId()
        val name = when (val r = id?.let(::resolve)) {
            is PresetLinks.Resolved.Linked -> r.name
            is PresetLinks.Resolved.Missing -> r.name
            else -> {
                context.toast(R.string.profile_presets_save_none)
                return
            }
        }
        if (Preset(name).save())
            context.toast(context.getString(R.string.filelibrary_preset_overwritten, displayName(name)))
        else
            context.toast(R.string.filelibrary_preset_save_failed)
    }
}
