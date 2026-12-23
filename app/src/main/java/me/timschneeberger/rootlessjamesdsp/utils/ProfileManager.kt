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
        rotate(Profile.from(newDevice))
    }

    fun rotate(newProfile: Profile) {
        synchronized(lock) {
            Timber.d("Rotating profile from '${activeProfile?.id}' to '${newProfile.id}'")
            if(newProfile.id == activeProfile?.id) {
                Timber.w("Profile already loaded. No action taken.")
                return
            }

            storeClearCurrent()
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
     * Load the linked preset now if [profileId] is the output playing. A link
     * set for it would otherwise wait for the next change of output.
     */
    fun applyLinkNow(profileId: String): Boolean {
        if(!prefs.get<Boolean>(R.string.key_device_profiles_enable))
            return false
        synchronized(lock) {
            val profile = activeProfile ?: return false
            if (profile.id != profileId)
                return false
            return loadLinkedPreset(profile)
        }
    }

    fun copy(source: Profile, destinations: Array<Profile>) {
        synchronized(lock) {
            // The destinations load what the source loads: its preset, or its own settings
            ProfilePresets.copyLink(source.id, destinations.map { it.id })

            if (source == activeProfile) {
                // If source is active, store current settings in destination
                destinations.forEach(::store)
            } else {
                // If source is inactive, load from storage
                val srcDir = getProfileDirectory(source.id)
                destinations.forEach { dest ->
                    // Copy within storage
                    Timber.d("Copying '${source.id}' to '${dest.id}'")

                    val destDir = getProfileDirectory(dest.id).apply { mkdirs() }
                    File(srcDir, FILE_PROFILE_PRESET).copyTo(File(destDir, FILE_PROFILE_PRESET), true)
                    dest.save(File(destDir, FILE_PROFILE))

                    if (dest == activeProfile && !loadLinkedPreset(dest)) {
                        Timber.d("Destination is active")

                        // If destination is active, overwrite & load current settings
                        try {
                            Preset(
                                FILE_PROFILE_PRESET,
                                destDir
                            ).load(openFoldedGroups = false)
                        } catch (ex: FileNotFoundException) {
                            Timber.e("Illegal state: preset does not exist")
                            Timber.i(ex)
                        }
                        catch (ex: Exception) {
                            Timber.e("Preset is corrupted")
                            Timber.i(ex)
                        }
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
                }
            }
        }
    }

    private fun load(profile: Profile) {
        getProfileDirectory(profile.id).apply { mkdirs() }.let { srcDir ->
            if (loadLinkedPreset(profile)) {
                profile.save(File(getProfileDirectory(null), FILE_PROFILE))
                return
            }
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

            profile.save(File(getProfileDirectory(null), FILE_PROFILE))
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

        // Download sources an older version kept in dsp_filelibrary would
        // otherwise survive only inside this profile's preset once the dsp_*
        // files below are deleted.
        me.timschneeberger.rootlessjamesdsp.utils.github.LibrarySources.absorbLegacy(context)

        store(profile)

        // Clear old current files
        getPrefsDirectory().listFiles()
            ?.filter { Preset.isSoundFile(it.name) }
            ?.filter { it.extension == "xml" }
            ?.forEach { it.delete() }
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