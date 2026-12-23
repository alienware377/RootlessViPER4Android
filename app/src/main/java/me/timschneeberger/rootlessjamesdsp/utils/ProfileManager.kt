package me.timschneeberger.rootlessjamesdsp.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.restoreDspSettings
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ensureIsDirectory
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ensureIsFile
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException

class ProfileManager : BroadcastReceiver(), RoutingObserver.RoutingChangedCallback, KoinComponent {
    private val context: Context by inject()
    private val prefs: Preferences.App by inject()
    private val routingObserver: RoutingObserver by inject()
    private val lock = Any()

    private var activeProfile: Profile? = null
    /** Whether the settings playing came from the active output's linked preset; null when not known */
    private var loadedFromLink: Boolean? = null

    val allProfiles: Array<Profile>
        get() = getProfileDirectory(null)
            .ensureIsDirectory()
            ?.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                // Transform directory list to parsed profile list
                File(dir.absoluteFile, FILE_PROFILE)
                    .ensureIsFile()?.let(Profile::from)
            }
            ?.toMutableList()
            ?.apply {
                // Active profile may not yet be stored; add if missing
                activeProfile?.let {
                    if(!contains(it))
                        add(it)
                }
            }
            ?.sortedBy { it.name }
            ?.toTypedArray() ?: arrayOf()

    init {
        resetState()
        context.registerLocalReceiver(this, IntentFilter(Constants.ACTION_BACKUP_RESTORED))
        routingObserver.registerOnRoutingChangeListener(this)
    }

    protected fun finalize() {
        context.unregisterLocalReceiver(this)
        routingObserver.unregisterOnRoutingChangeListener(this)
    }

    private fun resetState() {
        Timber.d("activeProfile reset")
        loadedFromLink = null
        activeProfile = getProfileDirectory(null).ensureIsDirectory()?.let {
            File(it, FILE_PROFILE).ensureIsFile()?.let { file -> Profile.from(file) }
        }
    }

    override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
        if(!prefs.get<Boolean>(R.string.key_device_profiles_enable))
            return

        Timber.d("onRoutingDeviceChanged: $device")
        rotate(device ?: return)
    }

    fun rotate(newDevice: RoutingObserver.Device) {
        rotate(Profile.from(newDevice), newDevice.legacyId)
    }

    /** [legacyId] is the id older versions saved this output under, if known */
    fun rotate(newProfile: Profile, legacyId: String? = null) {
        synchronized(lock) {
            Timber.d("Rotating profile from '${activeProfile?.id}' to '${newProfile.id}'")
            if(newProfile.id == activeProfile?.id) {
                Timber.w("Profile already loaded. No action taken.")
                return
            }

            // Stored first, so an old profile that is playing now is carried as it sounds
            storeClearCurrent()
            carryOver(newProfile, legacyId)
            activeProfile = newProfile.also(::load)
        }
        // Only on a real change of output, and after that output's settings
        // are in place, so processing comes back with the right ones. Doing it
        // on every routing event would undo the power button whenever Android
        // re-announced the same output.
        ProfilePower.apply(context, newProfile.id)
    }

    fun currentProfileId(): String? =
        activeProfile?.id ?: routingObserver.currentDevice?.let { Profile.from(it).id }

    /**
     * The link of [profileId] was just changed. If it is the output playing,
     * load its new preset now, or its own settings when it has no link any
     * more, instead of waiting for the next change of output. [wasLinked] says
     * whether its old link was in use. True when a linked preset was loaded.
     */
    fun onLinkChanged(profileId: String, wasLinked: Boolean): Boolean {
        if(!prefs.get<Boolean>(R.string.key_device_profiles_enable))
            return false
        synchronized(lock) {
            val profile = activeProfile ?: return false
            if (profile.id != profileId)
                return false

            // Keep the output's own settings before a preset replaces them
            if (!(loadedFromLink ?: wasLinked))
                store(profile)

            val linked = loadLinkedPreset(profile)
            if (!linked)
                loadOwn(profile)
            loadedFromLink = linked
            return linked
        }
    }

    fun copy(source: Profile, destinations: Array<Profile>) {
        synchronized(lock) {
            // The destinations load what the source loads: its preset, or its own settings
            ProfilePresets.copyLink(source.id, destinations.map { it.id })

            if (source == activeProfile && !playingFromLink(source)) {
                // If source is active, store current settings in destination
                destinations.forEach(::store)
            } else {
                // If source is inactive, or plays its linked preset, copy its
                // own settings from storage
                val srcDir = getProfileDirectory(source.id)
                destinations.forEach { dest ->
                    // Copy within storage
                    Timber.d("Copying '${source.id}' to '${dest.id}'")

                    val destDir = getProfileDirectory(dest.id).apply { mkdirs() }
                    val srcPreset = File(srcDir, FILE_PROFILE_PRESET)
                    val destPreset = File(destDir, FILE_PROFILE_PRESET)
                    // A linked output that never had settings of its own has
                    // nothing stored, and the copy starts blank as well
                    if (srcPreset.isFile)
                        srcPreset.copyTo(destPreset, true)
                    else
                        destPreset.delete()
                    dest.save(File(destDir, FILE_PROFILE))

                    if (dest == activeProfile) {
                        Timber.d("Destination is active")
                        val linked = loadLinkedPreset(dest)
                        if (!linked)
                            loadOwn(dest)
                        loadedFromLink = linked
                    }
                }
            }
        }
    }

    fun delete(profiles: Array<Profile>) {
        synchronized(lock) {
            ProfilePresets.dropProfiles(profiles.map { it.id })
            profiles.forEach { profile ->
                Timber.d("Deleting profile '${profile.id}'")

                // Remove profile directory
                getProfileDirectory(profile.id).ensureIsDirectory()?.deleteRecursively()

                if (profile.id == activeProfile?.id) {
                    // If profile is active, we need to reset current config to defaults
                    context.restoreDspSettings()
                    loadedFromLink = false
                }
            }
        }
    }

    private fun load(profile: Profile) {
        val linked = loadLinkedPreset(profile)
        if (!linked)
            loadOwn(profile)
        loadedFromLink = linked
        profile.save(File(getProfileDirectory(null), FILE_PROFILE))
    }

    /** Load the settings this output remembers for itself, or defaults when it has none yet */
    private fun loadOwn(profile: Profile) {
        val srcDir = getProfileDirectory(profile.id).apply { mkdirs() }
        clearCurrent()
        try {
            // A profile changes effect settings, not how the effects
            // screen is folded, so it leaves folded groups alone.
            Preset(FILE_PROFILE_PRESET, srcDir).load(openFoldedGroups = false)
        }
        catch (ex: FileNotFoundException) {
            Timber.w("load: preset does not exist yet")
            Timber.i(ex)
            context.restoreDspSettings()
        }
        catch (ex: Exception) {
            Timber.e("Profile is corrupted")
            Timber.i(ex)
            context.restoreDspSettings()
        }
    }

    /**
     * Load the preset this output is linked to. False when it has none, or it
     * is missing or unreadable; the output then gets its own settings, and the
     * link is kept for when the file is back.
     */
    private fun loadLinkedPreset(profile: Profile): Boolean {
        val name = when (val r = ProfilePresets.resolve(profile.id)) {
            is PresetLinks.Resolved.Linked -> r.name
            is PresetLinks.Resolved.Missing -> {
                Timber.w("Linked preset '${r.name}' of '${profile.id}' is missing")
                return false
            }
            PresetLinks.Resolved.Own -> return false
        }
        return try {
            // A preset only holds the effects it was saved with. Starting from
            // cleared settings makes it sound the same however it was reached.
            clearCurrent()
            Preset(name).load(openFoldedGroups = false)
            Timber.d("Loaded linked preset '$name' for '${profile.id}'")
            true
        } catch (ex: Exception) {
            Timber.e(ex, "Linked preset '$name' of '${profile.id}' could not be loaded")
            false
        }
    }

    private fun storeClearCurrent() {
        // Store current configuration
        val profile = activeProfile ?: routingObserver.currentDevice?.let { Profile.from(it) }
        profile ?: return

        if (playingFromLink(profile)) {
            // The settings playing are the linked preset, not this output's
            // own, so its own snapshot stays as it was
            val dir = getProfileDirectory(profile.id).also { it.mkdirs() }
            profile.save(File(dir, FILE_PROFILE))
        } else {
            store(profile)
        }

        clearCurrent()
    }

    /** Delete the current sound settings files */
    private fun clearCurrent() {
        // Download sources an older version kept in dsp_filelibrary would
        // otherwise survive only inside a saved profile once the dsp_* files
        // are deleted.
        me.timschneeberger.rootlessjamesdsp.utils.github.LibrarySources.absorbLegacy(context)

        getPrefsDirectory().listFiles()
            ?.filter { Preset.isSoundFile(it.name) }
            ?.filter { it.extension == "xml" }
            ?.forEach { it.delete() }
    }

    private fun playingFromLink(profile: Profile): Boolean = PresetLinks.playingFromLink(
        loadedFromLink.takeIf { profile.id == activeProfile?.id },
        ProfilePresets.resolve(profile.id)
    )

    /** Anything saved for this output: settings, a processing choice or a linked preset */
    private fun hasData(id: String): Boolean {
        val dir = getProfileDirectory(id)
        return File(dir, FILE_PROFILE).isFile || File(dir, FILE_PROFILE_PRESET).isFile ||
            !ProfilePower.isOn(id) || ProfilePresets.resolve(id) != PresetLinks.Resolved.Own
    }

    /**
     * Give an output what older versions saved for it under another id. See
     * [ProfileCarryOver]; the old profile is copied, never moved.
     */
    private fun carryOver(profile: Profile, legacyId: String?) {
        val doneFile = File(getProfileDirectory(null), ProfileCarryOver.FILE_DONE)
        val done = ProfileCarryOver.decodeDone(runCatching { doneFile.readText() }.getOrNull())
        val step = ProfileCarryOver.decide(
            profile.id, legacyId, done,
            newHasData = hasData(profile.id),
            legacyHasData = legacyId != null && hasData(legacyId)
        )
        try {
            when (step) {
                ProfileCarryOver.Step.None -> return
                ProfileCarryOver.Step.MarkDone -> {}
                is ProfileCarryOver.Step.Copy -> {
                    Timber.i("Carrying '${step.from}' over to '${profile.id}'")
                    val srcPreset = File(getProfileDirectory(step.from), FILE_PROFILE_PRESET)
                    val destDir = getProfileDirectory(profile.id).apply { mkdirs() }
                    if (srcPreset.isFile)
                        srcPreset.copyTo(File(destDir, FILE_PROFILE_PRESET), true)
                    profile.save(File(destDir, FILE_PROFILE))
                    ProfilePower.copyChoice(step.from, profile.id)
                    ProfilePresets.copyLink(step.from, listOf(profile.id))
                }
            }
            doneFile.parentFile?.mkdirs()
            doneFile.writeText(ProfileCarryOver.encodeDone(done + profile.id))
        } catch (ex: Exception) {
            // The output then starts blank, as it would have without this
            Timber.e(ex, "Could not carry '$legacyId' over to '${profile.id}'")
        }
    }

    private fun store(profile: Profile) {
        Timber.d("Storing current to profile: ${profile.id}")

        val targetDir = getProfileDirectory(profile.id).also { it.mkdirs() }
        Preset(FILE_PROFILE_PRESET, targetDir).save()
        profile.save(File(targetDir, FILE_PROFILE))
    }

    @Serializable
    data class Profile(val name: String, val id: String, val group: String) {
        fun save(json: File) = json.writeText(Json.encodeToString<Profile>(this))

        companion object {
            fun from(device: RoutingObserver.Device) = Profile(device.name, device.id, device.group.name)
            fun from(json: File): Profile? {
                return try {
                    Json.decodeFromString<Profile>(json.readText())
                } catch (ex: Exception) {
                    Timber.e(ex)
                    null
                }
            }
        }
    }

    private fun getProfileDirectory(id: String?): File {
        return File(context.applicationInfo.dataDir + "/files/profiles", (id ?: ""))
    }

    private fun getPrefsDirectory(): File {
        return File(context.applicationInfo.dataDir, "shared_prefs")
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        when(intent?.action) {
            Constants.ACTION_BACKUP_RESTORED -> {
                // Reset activeProfile state
                resetState()
                // Retrigger last device change event
                routingObserver.retrigger()
            }
        }
    }

    companion object {
        const val FILE_PROFILE = "profile.json"
        const val FILE_PROFILE_PRESET = "profile.tar"
    }
}