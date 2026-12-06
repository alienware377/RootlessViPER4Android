package me.timschneeberger.rootlessjamesdsp.model.preset

import android.content.Context
import android.content.Intent
import android.system.ErrnoException
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.backup.BackupManager
import me.timschneeberger.rootlessjamesdsp.liveprog.EelParser
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.EffectCards
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.github.LibrarySources
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.xml.sax.SAXException
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory

class Preset(val name: String, externalPath: File? = null): KoinComponent {
    private val ctx: Context by inject()
    private val externalPath = externalPath ?: File("${ctx.getExternalFilesDir(null)!!.path}/Presets")

    fun file(): File = File(externalPath, name)

    fun rename(newName: String): Boolean {
        return file().renameTo(File(externalPath, newName))
    }

    fun validate(): Boolean {
        return validate(FileInputStream(file()))
    }

    /**
     * @exception Exception if preset cannot be loaded
     */
    fun load(openFoldedGroups: Boolean = true): PresetMetadata {
        val file = file()
        Timber.d("Loading preset from ${file.path}")
        return load(
            ctx,
            FileInputStream(file),
            openFoldedGroups
        )
    }

    fun save(): Boolean {
        val targetFile = file()
        if (targetFile.exists())
            targetFile.delete()

        try {
            externalPath.mkdirs()
        } catch (_: Exception) {}

        Timber.d("Saving preset $name to ${targetFile.path}")


        // Create a TarOutputStream
        try {
            Tar.Composer(targetFile).use { c ->
                c.metadata = mutableMapOf(
                    META_VERSION to PRESET_VERSION,
                    META_APP_VERSION to BuildConfig.VERSION_NAME,
                    META_APP_FLAVOR to BuildConfig.FLAVOR,
                    META_LIVEPROG_INCLUDED to false.toString(),
                    META_MIN_VERSION_CODE to MIN_VERSION_CODE
                )

                currentPath(ctx)
                    .listFiles()
                    ?.filter { isKnownEntry(it.name) }
                    ?.filter { it.extension == "xml" }
                    ?.forEach(c::add)

                findLiveprogScriptPath(ctx)?.let { path ->
                    val liveprogFile = File(path)
                    if (liveprogFile.exists()) {
                        Timber.d("Saving included liveprog script state from '$path'")

                        c.metadata[META_LIVEPROG_INCLUDED] = true.toString()
                        // Straight from the script: a copy under a fixed name in
                        // the cache would be shared by every save at once.
                        c.add(liveprogFile, FILE_LIVEPROG)
                    }
                }
            }
        }
        catch (ex: ErrnoException) {
            Timber.d(ex)
            ex.localizedMessage?.let { ctx.toast(it) }
            return false
        }
        catch (ex: Exception) {
            Timber.d(ex)
            return false
        }

        return true
    }

    companion object {
        /* Update constants as needed */
        const val PRESET_VERSION = "3"
        const val MIN_VERSION_CODE = "26"

        const val FILE_LIVEPROG = "liveprog"

        // Owned by EffectLayoutManager; named here so a preset can clear a card
        // from the hidden set without depending on the view layer.
        private const val LAYOUT_PREFS = "effect_layout"
        private const val LAYOUT_KEY_HIDDEN = "hidden"
        private const val LAYOUT_KEY_FOLDED = "folded"
        // A file of its own, so the list never travels in a preset or backup
        private const val LAYOUT_PENDING_PREFS = "effect_layout_pending"
        private const val LAYOUT_KEY_UNFOLD_PENDING = "unfold_pending"

        const val META_VERSION = "version"
        const val META_APP_VERSION = "app_version"
        const val META_APP_FLAVOR = "app_flavor"
        const val META_LIVEPROG_INCLUDED = "liveprog_included" /* version 2+ */
        const val META_MIN_VERSION_CODE = "min_version_code" /* version 3+ */

        private fun currentPath(ctx: Context) = File(ctx.applicationInfo.dataDir + "/shared_prefs")
        // "dsp_*" covers every effect namespace and the processing chain order;
        // the visual layout (card order, hidden cards, custom groups) lives in
        // its own file and must be listed explicitly.
        private const val FILE_EFFECT_LAYOUT = "effect_layout.xml"
        private const val FILE_SMOOTH_VOLUME = Constants.PREF_SMOOTH_VOLUME + ".xml"

        /**
         * The dsp_ files that make up a sound. Smooth volume is a volume
         * control rather than part of one: a preset or device profile with it
         * off, or a reset of the effects, would let go of the held volume and
         * could make playback much louder. Presets, device profiles and the
         * reset leave it as it is; backups still carry it.
         */
        fun isSoundFile(name: String) =
            name.startsWith("dsp_") && name.endsWith("xml") && name != FILE_SMOOTH_VOLUME

        internal fun isKnownEntry(n: String) =
            isSoundFile(n) ||
                    n == FILE_EFFECT_LAYOUT ||
                    n == FILE_LIVEPROG

        fun validate(inputStream: InputStream) = Tar.Reader(inputStream, ::isKnownEntry).validate()

        /**
         * @param openFoldedGroups whether a folded group on the effects screen
         *        opens when the preset switches on a card inside it. Device
         *        profiles pass false: they load on their own whenever the
         *        output changes, and would keep opening groups the user folded.
         * @exception Exception if preset cannot be loaded
         */
        fun load(ctx: Context, stream: InputStream, openFoldedGroups: Boolean = true): PresetMetadata {
            Timber.d("Loading preset from stream")

            val targetFolder = File(ctx.cacheDir, "preset")
            val metadata = Tar.Reader(stream, ::isKnownEntry).extract(targetFolder)
            metadata ?: throw Exception(ctx.getString(R.string.filelibrary_corrupted))

            if(metadata[BackupManager.META_IS_BACKUP]?.toBoolean() == true) {
                Timber.e("This is a backup file, not a preset file")
                targetFolder.deleteRecursively()
                throw Exception(ctx.getString(R.string.filelibrary_is_backup_not_preset))
            }

            val version = metadata[META_VERSION]?.toIntOrNull() ?: 2
            Timber.d("Loaded preset file version $version")

            val minVersionCode = metadata[META_MIN_VERSION_CODE]?.toIntOrNull() ?: 0
            if(BuildConfig.VERSION_CODE < minVersionCode) {
                Timber.w("Preset too new. Version code $minVersionCode or later required")
                targetFolder.deleteRecursively()
                throw Exception(ctx.getString(R.string.filelibrary_file_too_new))
            }

            val files = targetFolder.listFiles()
            if(files == null || files.isEmpty()) {
                Timber.e("Preset archive did not contain any useful data")
                targetFolder.deleteRecursively()
                throw Exception(ctx.getString(R.string.filelibrary_corrupted))
            }

            // Sources an earlier version kept in dsp_filelibrary are still
            // there until "Download more..." is first opened. The copy below
            // overwrites that file, so move them out first or they are lost.
            LibrarySources.absorbLegacy(ctx)

            files.forEach next@ { f ->
                if(!isKnownEntry(f.name))
                    return@next

                // The card layout is the user's, not the preset's. A preset
                // carries one so it can still be a complete snapshot for backup
                // and sharing, but restoring it wholesale would replace the
                // user's own arrangement. The only thing it is allowed to do is
                // reveal a card it actually switches on, so a preset cannot turn
                // on an effect the user then cannot see.
                if(f.name == FILE_EFFECT_LAYOUT) {
                    Timber.d("Keeping the current card layout; preset layout not applied")
                    return@next
                }

                val target = File(currentPath(ctx), f.name)
                f.copyTo(target, overwrite = true)
                Timber.d("Copying to ${target.absolutePath}")
            }

            revealCardsUsedBy(ctx, files, openFoldedGroups)

            // A preset saved before the download sources moved out of
            // dsp_filelibrary still carries them; add them to the user's own
            // list instead of leaving them in the preset namespace.
            LibrarySources.absorbLegacy(ctx)

            if (files.any { it.name == FILE_LIVEPROG }) {
                findLiveprogScriptPath(ctx)?.let {
                    val originalFile = File(it)
                    val targetFile =
                        File("${ctx.getExternalFilesDir(null)!!.path}/Liveprog", originalFile.name)
                    val tempPath = File(currentPath(ctx), FILE_LIVEPROG)

                    if(metadata[META_LIVEPROG_INCLUDED].toBoolean()) {
                        if(!targetFile.exists()) {
                            Timber.d("Extracting embedded liveprog file to '${targetFile.absolutePath}'")
                            tempPath.copyTo(targetFile, overwrite = true)
                            tempPath.delete()
                        }
                        else {
                            Timber.d("Copying parameters of embedded liveprog file to '${targetFile.absolutePath}'")
                            val parser = EelParser()
                            val parserNew = EelParser()
                            parser.load(tempPath.absolutePath)
                            parserNew.load(targetFile.absolutePath)
                            parser.properties.forEach(parserNew::manipulateProperty)
                            parserNew.save()
                            tempPath.delete()
                        }
                        ctx.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_RELOAD_LIVEPROG))
                    }
                }
            }

            // clean up
            targetFolder.deleteRecursively()

            ctx.broadcastPresetLoadEvent(
                loudnessLoaded = files.any { it.name == "${Constants.PREF_LOUDNESS}.xml" })

            return metadata.toMutableMap()
        }

        /**
         * Unhide any card the preset switches on.
         *
         * A preset no longer replaces the card layout, which leaves one gap: it
         * can enable an effect whose card the user has hidden, and the setting
         * would then apply with nothing on screen to show for it. So the hidden
         * set, and only the hidden set, gives way to the preset. Order,
         * groups and group names are left exactly as they were.
         *
         * A folded group hides its cards the same way, so it is opened too
         * when the preset switches on a card inside it. Which group a card is
         * in depends on the card order, which only the layout screen knows
         * for certain, so the cards are left for it to act on the next time
         * it applies the layout (straight after the preset-loaded broadcast,
         * or at the next start).
         */
        private fun revealCardsUsedBy(ctx: Context, files: Array<File>, openFoldedGroups: Boolean) {
            val reveal = files.mapNotNull { f ->
                val key = EffectCards.cardKeyForPrefFile(f.name) ?: return@mapNotNull null
                val enabled = runCatching { EffectCards.declaresEffectEnabled(f.readText()) }
                    .getOrDefault(false)
                key.takeIf { enabled }
            }.toSet()
            if (reveal.isEmpty()) return

            @Suppress("DEPRECATION")
            val prefs = ctx.getSharedPreferences(LAYOUT_PREFS, Context.MODE_MULTI_PROCESS)
            if (openFoldedGroups && !prefs.getStringSet(LAYOUT_KEY_FOLDED, null).isNullOrEmpty()) {
                ctx.getSharedPreferences(LAYOUT_PENDING_PREFS, Context.MODE_PRIVATE)
                    .edit().putStringSet(LAYOUT_KEY_UNFOLD_PENDING, HashSet(reveal)).commit()
            }
            val hidden = HashSet(prefs.getStringSet(LAYOUT_KEY_HIDDEN, emptySet()) ?: emptySet())
            val revealed = hidden.intersect(reveal)
            if (revealed.isEmpty()) return

            hidden.removeAll(reveal)
            // commit, not apply: the layout is re-read immediately afterwards,
            // when the preset-loaded broadcast goes out.
            prefs.edit().putStringSet(LAYOUT_KEY_HIDDEN, hidden).commit()
            Timber.d("Preset revealed hidden cards: $revealed")
        }

        /**
         * Apply only the card layout an archive carries, and nothing else.
         *
         * The counterpart to [load] ignoring it. Loading a preset must not
         * rearrange the screen, but the arrangement is still worth carrying
         * between devices, so it is offered as its own deliberate action.
         *
         * @return false if the archive has no layout in it
         * @exception Exception if the archive cannot be read
         */
        fun loadLayoutOnly(ctx: Context, stream: InputStream): Boolean {
            val targetFolder = File(ctx.cacheDir, "preset_layout")
            val metadata = Tar.Reader(stream, ::isKnownEntry).extract(targetFolder)
            if (metadata == null) {
                targetFolder.deleteRecursively()
                throw Exception(ctx.getString(R.string.filelibrary_corrupted))
            }
            val layout = targetFolder.listFiles()?.firstOrNull { it.name == FILE_EFFECT_LAYOUT }
            if (layout == null) {
                targetFolder.deleteRecursively()
                return false
            }
            layout.copyTo(File(currentPath(ctx), FILE_EFFECT_LAYOUT), overwrite = true)
            targetFolder.deleteRecursively()
            ctx.broadcastPresetLoadEvent()
            return true
        }

        private fun findLiveprogScriptPath(ctx: Context): String? {
            val xmlFile = File(currentPath(ctx), "${Constants.PREF_LIVEPROG}.xml")
            if (!xmlFile.exists())
                return null
            try {
                val factory = DocumentBuilderFactory.newInstance()
                val builder = factory.newDocumentBuilder()
                val doc = builder.parse(FileInputStream(xmlFile))
                val nodes = doc.getElementsByTagName("string")

                for(i in 0 until nodes.length) {
                    val node = nodes.item(i)
                    if(node.attributes.getNamedItem("name").nodeValue ==
                        ctx.getString(R.string.key_liveprog_file)) {
                        return node.textContent.let {
                            ctx.getExternalFilesDir(null)!!.absolutePath + "/" + it
                        }.also {
                            Timber.d("Found liveprog file path: $it")
                        }
                    }
                }
            } catch (e: SAXException) {
                Timber.w(e)
            }
            catch (e: IOException) {
                Timber.w(e)
            }
            return null
        }
    }
}


typealias PresetMetadata = MutableMap<String, String>