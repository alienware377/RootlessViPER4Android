package me.timschneeberger.rootlessjamesdsp.utils.extensions

import android.content.Context
import android.content.res.AssetManager
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

object AssetManagerExtensions {
    /**
     * An asset with this ending is stored gzipped (the APK would keep a .wav
     * uncompressed) and is written out without it. Not ".gz": the build's asset
     * merge unpacks those itself, which brings the full size straight back.
     */
    private const val GZIP_SUFFIX = ".packed"

    /** Where the copy of [assetPath] goes under [destDirPath]. */
    internal fun destinationFor(assetPath: String, destDirPath: String): String =
        "$destDirPath/${assetPath.removeSuffix(GZIP_SUFFIX)}"

    internal fun isGzipped(assetPath: String) = assetPath.endsWith(GZIP_SUFFIX)

    internal fun InputStream.unpackedIf(gzipped: Boolean): InputStream =
        if (gzipped) GZIPInputStream(this, 64 * 1024) else this

    fun AssetManager.installPrivateAssets(context: Context, force: Boolean) {
        Timber.d("Installing private assets; force=$force")
        context.getExternalFilesDir(null)?.absolutePath?.let {
            try {
                this.copyAssetDir("Convolver", it, force)
                this.copyAssetDir("DDC", it, force)
                this.copyAssetDir("Liveprog", it, force)
            }
            catch (ex: Exception) {
                Timber.e("Failed to extract assets")
                Timber.e(ex)
            }
        }
    }

    private fun AssetManager.copyAssetDir(assetPath: String, destDirPath: String, force: Boolean) {
        this.walkAssetDir(assetPath, force) {
            this.copyAssetFile(it, destinationFor(it, destDirPath), force)
        }
    }

    private fun AssetManager.walkAssetDir(assetPath: String, force: Boolean, callback: ((String) -> Unit)) {
        val children = this.list(assetPath) ?: return
        if (children.isEmpty()) {
            callback(assetPath)
        } else {
            for (child in children) {
                this.walkAssetDir("$assetPath/$child", force, callback)
            }
        }
    }

    private fun AssetManager.copyAssetFile(assetPath: String, destPath: String, force: Boolean): File? {
        val destFile = File(destPath)
        if(destFile.exists() && !force) {
            return null
        }

        File(destFile.parent!!).mkdirs()
        destFile.createNewFile()

        this.open(assetPath).use { raw ->
            raw.unpackedIf(isGzipped(assetPath)).use { src ->
                FileOutputStream(destFile).use { dest ->
                    src.copyTo(dest)
                }
            }
        }

        return destFile
    }
}