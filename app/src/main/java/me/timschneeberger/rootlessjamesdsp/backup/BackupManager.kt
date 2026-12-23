package me.timschneeberger.rootlessjamesdsp.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hippo.unifile.UniFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.ProfileCarryOver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.setAssetsInstalledVersion
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.github.LibrarySources
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import okio.buffer
import okio.gzip
import okio.sink
import okio.source
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupManager(private val context: Context): KoinComponent {
    private val preferences: Preferences.App by inject()
    var job: Job? = null

    /**
     * Create backup file from database
     *
     * An automatic backup is skipped when nothing it would hold has changed
     * since the last one, and the older ones are only cleared out once the new
     * one is written.
     *
     * @param uri path of Uri
     * @param isAutoBackup backup called from scheduled backup job
     */
    fun createBackup(uri: Uri, isAutoBackup: Boolean): String {
        Timber.d("Creating backup (auto=$isAutoBackup) to $uri")

        var file: UniFile? = null
        try {
            val deviceProfiles = preferences.get<Boolean>(R.string.key_device_profiles_enable)
            val sources = backupSources(deviceProfiles)

            var autoDir: UniFile? = null
            var fingerprint: String? = null
            if (isAutoBackup) {
                fingerprint = BackupFingerprint.of(
                    sources,
                    listOf(BuildConfig.VERSION_CODE.toString(), BuildConfig.FLAVOR, deviceProfiles.toString())
                )
                // Get dir of file and create
                autoDir = UniFile.fromUri(context, uri).createDirectory("automatic")
                    ?: throw Exception("Couldn't create backup folder")

                runCatching { unchangedBackup(autoDir, uri, fingerprint) }.getOrNull()?.let { last ->
                    Timber.d("Automatic backup skipped: nothing changed since ${last.name}")
                    trimBackups(autoDir, last.name)
                    return last.uri.toString()
                }

                // Create new file to place backup
                file = autoDir.createFile(getBackupFilename())
            } else {
                file = UniFile.fromUri(context, uri)
            }
            file ?: throw Exception("Couldn't create backup file")

            if (!file.isFile) {
                throw IllegalStateException("Failed to get handle on file")
            }

            Tar.Composer(file.openOutputStream().sink().gzip().buffer().outputStream()).use { c ->
                c.metadata = mutableMapOf(
                    META_MIN_VERSION_CODE to BuildConfig.VERSION_CODE.toString(),
                    META_FLAVOR to BuildConfig.FLAVOR,
                    META_IS_BACKUP to true.toString(),
                    META_HAS_DEVICE_PROFILES to deviceProfiles.toString(),
                    META_HAS_APP_STATE to true.toString()
                )

                sources.forEach { c.add(it.file, it.entryPath) }
            }

            if (autoDir != null && fingerprint != null) {
                rememberBackup(uri, fingerprint, file)
                trimBackups(autoDir, file.name)
            }

            return file.uri.toString()
        } catch (e: Exception) {
            Timber.e(e)
            file?.delete()
            throw e
        } finally {
            appStateDir.deleteRecursively()
        }
    }

    private val appStateDir get() = File(context.cacheDir, "backup-app-state")

    private val blocklistDao get() =
        AppBlocklistDatabase.getDatabase(context, CoroutineScope(Dispatchers.IO)).appBlocklistDao()

    /**
     * The app settings and the excluded apps, written as files so they go into
     * the archive (and the unchanged check) like everything else.
     */
    private fun appStateSources(): List<BackupFingerprint.Source> {
        val dir = appStateDir.apply { deleteRecursively(); mkdirs() }
        val out = mutableListOf<BackupFingerprint.Source>()

        val settings = File(dir, "settings.json")
        settings.writeText(AppStateBackup.encodeSettings(
            context.getSharedPreferences(Constants.PREF_APP, Context.MODE_PRIVATE).all,
            AppStateBackup.localKeyNames(context)
        ))
        out.add(BackupFingerprint.Source(AppStateBackup.FILE_SETTINGS, settings))

        runCatching { runBlocking { blocklistDao.getAll().first() } }
            .onFailure { Timber.w(it, "Could not read the excluded apps") }
            .getOrNull()
            ?.let { apps ->
                val excluded = File(dir, "excluded_apps.json")
                excluded.writeText(AppStateBackup.encodeExcludedApps(apps))
                out.add(BackupFingerprint.Source(AppStateBackup.FILE_EXCLUDED_APPS, excluded))
            }
        return out
    }

    /** Every file a backup holds, with the name it has inside the archive. */
    private fun backupSources(deviceProfiles: Boolean): List<BackupFingerprint.Source> {
        val out = mutableListOf<BackupFingerprint.Source>()

        File(context.applicationInfo.dataDir + "/shared_prefs")
            .listFiles()
            ?.filter { it.name.startsWith("dsp_") || it.name == FILE_EFFECT_LAYOUT || it.name == FILE_LIBRARY_SOURCES }
            ?.filter { it.extension == "xml" }
            ?.forEach { out.add(BackupFingerprint.Source("shared_prefs/${it.name}", it)) }

        if (deviceProfiles) {
            File(context.applicationInfo.dataDir + "/files/profiles").let { root ->
                root
                    .walkTopDown()
                    .filter { it.isFile }
                    .forEach { out.add(BackupFingerprint.Source("profiles/${it.toRelativeString(root)}", it)) }
            }
        }

        FileLibraryPreference.types.entries.forEach { entry ->
            File(context.getExternalFilesDir(null), "/${entry.key}")
                .listFiles()
                ?.filter { FileLibraryPreference.matchesType(entry.key, it.name) }
                ?.forEach { out.add(BackupFingerprint.Source("${entry.key}/${it.name}", it)) }
        }

        out.addAll(appStateSources())
        return out
    }

    private val stateFile get() = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    /**
     * The newest automatic backup, when it is the one written for exactly
     * what is there now and is still whole; null if a new one is due.
     */
    private fun unchangedBackup(dir: UniFile, location: Uri, fingerprint: String): UniFile? {
        val state = stateFile
        if (state.getString(STATE_FINGERPRINT, null) != fingerprint) return null
        if (state.getString(STATE_LOCATION, null) != location.toString()) return null
        val name = state.getString(STATE_NAME, null) ?: return null
        val size = state.getLong(STATE_SIZE, -1L)
        if (size <= 0L) return null

        val newest = dir.listFiles { _, filename -> backupRegex.matches(filename) }
            .orEmpty()
            .maxByOrNull { it.name.orEmpty() }
        return newest?.takeIf { it.name == name && it.length() == size }
    }

    private fun rememberBackup(location: Uri, fingerprint: String, written: UniFile) {
        stateFile.edit()
            .putString(STATE_FINGERPRINT, fingerprint)
            .putString(STATE_LOCATION, location.toString())
            .putString(STATE_NAME, written.name)
            .putLong(STATE_SIZE, written.length())
            .apply()
    }

    /** Keeps as many of the newest backups as the setting allows; the one just written always stays. */
    private fun trimBackups(dir: UniFile, justWritten: String?) {
        try {
            val keep = preferences.get<String>(R.string.key_backup_maximum).toIntOrNull() ?: 2
            // 0 keeps every backup
            if (keep <= 0) return
            val backups = dir.listFiles { _, filename -> backupRegex.matches(filename) }.orEmpty()
            val remove = BackupFingerprint.expired(backups.mapNotNull { it.name }, keep, justWritten).toSet()
            backups.filter { it.name in remove }.forEach { it.delete() }
        } catch (e: Exception) {
            // The new backup is good; an old one left behind is the lesser problem
            Timber.w(e, "Could not clear older backups")
        }
    }

    fun restoreBackup(uri: Uri, dirty: Boolean) {
        Timber.d("Restoring backup from $uri")

        context.contentResolver.openInputStream(uri)!!.source().gzip().buffer().inputStream().use { stream ->
            Tar.withWorkFolder(context.cacheDir, "restore") { restoreFrom(stream, it, dirty) }
        }
    }

    private fun restoreFrom(stream: InputStream, targetFolder: File, dirty: Boolean) {
        val metadata = Tar.Reader(stream, ::isKnownFile).extract(targetFolder)
        if(metadata == null) {
            throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_format))
        }

        if(BuildConfig.VERSION_CODE < (metadata[META_MIN_VERSION_CODE]?.toIntOrNull() ?: 0)) {
            throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_version_too_new))
        }

        // Sources an earlier version kept in dsp_filelibrary would be
        // overwritten by the backup's copy of that file; move them out first
        LibrarySources.absorbLegacy(context)

        // Clean restore
        if(!dirty) {
            // Remove profiles
            File(context.applicationInfo.dataDir + "/files/profiles").deleteRecursively()

            // Remove shared dsp prefs
            File(context.applicationInfo.dataDir + "/shared_prefs").listFiles { file: File ->
                (file.name.startsWith("dsp_") && file.extension == "xml") ||
                    file.name == FILE_LIBRARY_SOURCES
            }?.forEach { it.delete() }
            // Remove external files
            context.getExternalFilesDir(null)
                ?.absoluteFile
                ?.listFiles()
                ?.forEach { it.deleteRecursively() }
            // The library folders are empty now, and only what the backup
            // holds comes back. Have the next start copy the bundled files
            // again; without this they stay gone until an app update.
            context.setAssetsInstalledVersion(0)
        }

        var enableDeviceProfiles = false
        targetFolder.listFiles()?.forEach { file ->
            if(file.isDirectory && file.name == "shared_prefs")
                file.copyRecursively(File(context.applicationInfo.dataDir + "/shared_prefs"), true)
            else if(file.isDirectory && file.name == "profiles") {
                enableDeviceProfiles = true
                val profiles = File(context.applicationInfo.dataDir + "/files/profiles")
                file.copyRecursively(profiles, true)
                if (!File(file, ProfileCarryOver.FILE_STATE).isFile)
                    markOldProfiles(profiles)
            }
            else if(file.isDirectory && FileLibraryPreference.types.any { file.name.startsWith(it.key) }) {
                file.copyRecursively(File(context.getExternalFilesDir(null)!!.absolutePath + "/" + file.name), true)
            }
        }

        restoreAppState(targetFolder, dirty)

        val loudnessLoaded = File(targetFolder, "shared_prefs/${Constants.PREF_LOUDNESS}.xml").isFile

        context.broadcastPresetLoadEvent(loudnessLoaded)
        context.sendLocalBroadcast(Intent(Constants.ACTION_BACKUP_RESTORED))

        if(enableDeviceProfiles)
            preferences.set(R.string.key_device_profiles_enable, true)
    }

    /**
     * The profiles came from a backup made before outputs carried over the
     * "Unknown" settings, so that is looked at again once the restore is done.
     */
    private fun markOldProfiles(profiles: File) {
        val file = File(profiles, ProfileCarryOver.FILE_STATE)
        runCatching {
            val state = ProfileCarryOver.afterOldBackup(ProfileCarryOver.decodeState(ProfileCarryOver.readStateFile(file)))
            if (state != null)
                ProfileCarryOver.writeStateFile(file, ProfileCarryOver.encodeState(state))
        }
    }

    /**
     * Puts back the app settings and the excluded apps, when the backup holds
     * them (backups from before they were included do not). A clean restore
     * replaces the excluded apps; a dirty one adds to them.
     */
    private fun restoreAppState(targetFolder: File, dirty: Boolean) {
        File(targetFolder, AppStateBackup.FILE_SETTINGS).takeIf { it.isFile }?.let { file ->
            runCatching {
                val values = AppStateBackup.decodeSettings(file.readText())
                val editor = context.getSharedPreferences(Constants.PREF_APP, Context.MODE_PRIVATE).edit()
                AppStateBackup.applySettings(editor, values, AppStateBackup.localKeyNames(context))
                editor.commit()
                // The schedule follows the restored frequency
                BackupCreatorJob.setupTask(context)
            }.onFailure { Timber.e(it, "Could not restore the app settings") }
        }

        File(targetFolder, AppStateBackup.FILE_EXCLUDED_APPS).takeIf { it.isFile }?.let { file ->
            runCatching {
                // A uid differs between phones; look each app up again and
                // leave out the ones that are not installed here.
                val apps = AppStateBackup.decodeExcludedApps(file.readText()).mapNotNull { app ->
                    val uid = runCatching {
                        context.packageManager.getApplicationInfo(app.packageName!!, 0).uid
                    }.getOrNull() ?: return@mapNotNull null
                    app.copy(uid = uid)
                }
                runBlocking {
                    if (!dirty) blocklistDao.deleteAll()
                    if (apps.isNotEmpty()) blocklistDao.insertAll(*apps.toTypedArray())
                }
            }.onFailure { Timber.e(it, "Could not restore the excluded apps") }
        }
    }

    companion object {
        private val backupRegex = Regex("""jamesdsp_backup_\d+-\d+-\d+_\d+-\d+.tar.gz""")
        private const val STATE_PREFS = "backup_state"
        private const val STATE_FINGERPRINT = "auto_fingerprint"
        private const val STATE_LOCATION = "auto_location"
        private const val STATE_NAME = "auto_name"
        private const val STATE_SIZE = "auto_size"

        private const val META_MIN_VERSION_CODE = "min_version_code"
        private const val META_FLAVOR = "flavor"
        private const val META_HAS_DEVICE_PROFILES = "has_device_profiles"
        private const val META_HAS_APP_STATE = "has_app_state"
        const val META_IS_BACKUP = "is_backup"

        // The card layout belongs in a backup even though a preset no longer
        // applies one: restoring a backup is meant to put everything back.
        private const val FILE_EFFECT_LAYOUT = "effect_layout.xml"
        // The download sources the user added: theirs, so restored with the rest
        private const val FILE_LIBRARY_SOURCES = Constants.PREF_FILELIBRARY_SOURCES + ".xml"

        internal fun isKnownFile(name: String): Boolean {
            return (name.contains("dsp_") && name.endsWith(".xml")) ||
                    name.endsWith(FILE_EFFECT_LAYOUT) ||
                    name.endsWith(FILE_LIBRARY_SOURCES) ||
                    name.startsWith("profiles/") ||
                    name == AppStateBackup.FILE_SETTINGS ||
                    name == AppStateBackup.FILE_EXCLUDED_APPS ||
                    FileLibraryPreference.types.keys.any { name.contains(it) && FileLibraryPreference.matchesType(it, name) }
        }

        fun getBackupFilename(): String {
            val date = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.getDefault()).format(Date())
            return "jamesdsp_backup_$date.tar.gz"
        }
    }
}
