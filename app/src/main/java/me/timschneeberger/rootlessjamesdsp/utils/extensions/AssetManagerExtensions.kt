package me.timschneeberger.rootlessjamesdsp.utils.extensions

import android.content.Context
import android.content.Intent
import android.content.res.AssetManager
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

object AssetManagerExtensions {
    /**
     * An asset with this ending is stored gzipped (the APK would keep a .wav
     * uncompressed) and is written out without it. Not ".gz": the build's asset
     * merge unpacks those itself, which brings the full size straight back.
     */
    private const val PACKED_SUFFIX = ".packed"

    /** Where the copy of [assetPath] goes under [destRoot]. */
    internal fun destinationFor(assetPath: String, destRoot: File): File =
        File(destRoot, assetPath.removeSuffix(PACKED_SUFFIX))

    internal fun isPacked(assetPath: String) = assetPath.endsWith(PACKED_SUFFIX)

    internal fun InputStream.unpackedIf(packed: Boolean): InputStream =
        if (packed) GZIPInputStream(this, 64 * 1024) else this

    /** Folders of bundled files that get copied next to the user's own files. */
    val PRIVATE_ASSET_DIRS = listOf("Convolver", "DDC", "Liveprog")

    /** Only one copy at a time, whether it came from the start-up path or the repair button. */
    private val installLock = Any()

    /** Reads bundled files. Split out so the copy logic can be tested without a device. */
    interface AssetSource {
        fun list(path: String): Array<String>?
        fun open(path: String): InputStream
    }

    private fun AssetManager.asSource() = object : AssetSource {
        override fun list(path: String) = this@asSource.list(path)
        override fun open(path: String): InputStream = this@asSource.open(path)
    }

    /**
     * Copies the bundled files. Without [force] only files that are missing
     * are written, so edits survive; with it everything is overwritten.
     *
     * @return how it went, and how many files were written
     *
     * A bundled file the user deleted stays deleted: this runs once per app
     * version and from the repair button, not on every start.
     */
    fun AssetManager.installPrivateAssets(context: Context, force: Boolean): InstallResult {
        Timber.d("Installing private assets; force=$force")
        val root = context.getExternalFilesDir(null) ?: return InstallResult(false, 0)
        return synchronized(installLock) {
            try {
                installCounting(asSource(), root, force)
            }
            catch (ex: Exception) {
                Timber.e("Failed to extract assets")
                Timber.e(ex)
                InstallResult(false, 0)
            }
        }
    }

    /**
     * @param ok false if any file could not be copied
     * @param copied how many files were written
     */
    data class InstallResult(val ok: Boolean, val copied: Int)

    /**
     * The version the bundled files were last copied for. Zero makes the next
     * start copy again, which is what anything that empties the library
     * folders has to do, or the bundled files would stay gone until an update.
     */
    fun Context.setAssetsInstalledVersion(version: Int) {
        getSharedPreferences(Constants.PREF_VAR, Context.MODE_PRIVATE).edit()
            .putInt(getString(R.string.key_assets_installed_version), version)
            .apply()
    }

    /** Tells the open pickers and the engine that the library folders now hold new files. */
    fun Context.announceAssetsInstalled() {
        sendLocalBroadcast(Intent(Constants.ACTION_ASSETS_INSTALLED))
    }

    /** Whether the three library folders are all there, a cheap sign the copy did not get lost. */
    fun AssetManager.hasPrivateAssetDirs(context: Context): Boolean {
        val root = context.getExternalFilesDir(null) ?: return false
        return PRIVATE_ASSET_DIRS.all { File(root, it).isDirectory }
    }

    internal fun install(source: AssetSource, destRoot: File, force: Boolean): Boolean =
        installCounting(source, destRoot, force).ok

    internal fun installCounting(source: AssetSource, destRoot: File, force: Boolean): InstallResult {
        var ok = true
        val copied = IntArray(1)
        for (dir in PRIVATE_ASSET_DIRS)
            ok = copyDir(source, dir, destRoot, force, copied) && ok
        return InstallResult(ok, copied[0])
    }

    /**
     * The folders are flat, so the children of a folder are taken to be files
     * and the listing is read once per folder instead of once per file. A
     * child that turns out to be a folder (open fails) is walked instead.
     */
    private fun copyDir(source: AssetSource, assetDir: String, destRoot: File, force: Boolean, copied: IntArray): Boolean {
        val children = source.list(assetDir) ?: return true
        var ok = true
        for (child in children) {
            val assetPath = "$assetDir/$child"
            val dest = destinationFor(assetPath, destRoot)
            if (dest.isDirectory) {
                ok = copyDir(source, assetPath, destRoot, force, copied) && ok
                continue
            }
            if (dest.exists() && !force)
                continue
            try {
                if (copyFile(source, assetPath, dest))
                    copied[0]++
                else
                    ok = copyDir(source, assetPath, destRoot, force, copied) && ok
            }
            catch (ex: IOException) {
                Timber.e(ex, "Failed to copy asset $assetPath")
                ok = false
            }
        }
        return ok
    }

    /**
     * Returns false when the asset is a folder, not a file.
     *
     * Written under a temporary name and renamed, so a copy cut short by the
     * process dying never leaves a half file that a later run would take for
     * a finished one.
     */
    private fun copyFile(source: AssetSource, assetPath: String, dest: File): Boolean {
        val input = try {
            source.open(assetPath)
        }
        catch (_: FileNotFoundException) {
            return false
        }
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            input.unpackedIf(isPacked(assetPath)).use { src ->
                part.outputStream().use { out -> src.copyTo(out) }
            }
            if (!part.renameTo(dest)) {
                dest.delete()
                if (!part.renameTo(dest))
                    throw IOException("Cannot move ${part.name} into place")
            }
            return true
        }
        finally {
            part.delete()
        }
    }
}
