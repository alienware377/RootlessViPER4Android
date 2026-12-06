package me.timschneeberger.rootlessjamesdsp.utils.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getPackageInfoCompat
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import timber.log.Timber
import java.io.File
import java.util.*
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

// Based on https://github.com/Iamlooker/Droid-ify/blob/main/core/common/src/main/java/com/looker/core/common/cache/Cache.kt

object Cache {

    private const val RELEASE_DIR = "releases"
    private const val TEMP_DIR = "temporary"

    private fun ensureCacheDir(context: Context, name: String): File {
        return File(
            context.cacheDir,
            name
        ).apply { isDirectory || mkdirs() }
    }

    private fun applyOrMode(file: File, mode: Int) {
        val oldMode = Os.stat(file.path).st_mode and 0b111111111111
        val newMode = oldMode or mode
        if (newMode != oldMode) {
            Os.chmod(file.path, newMode)
        }
    }

    private fun subPath(dir: File, file: File): String {
        val dirPath = "${dir.path}/"
        val filePath = file.path
        filePath.startsWith(dirPath) || throw RuntimeException()
        return filePath.substring(dirPath.length)
    }
    fun getReleaseFile(context: Context, cacheFileName: String): File {
        return File(ensureCacheDir(context, RELEASE_DIR), cacheFileName).apply {
            sdkAbove(Build.VERSION_CODES.N) {
                // Make readable for package installer
                val cacheDir = context.cacheDir.parentFile!!.parentFile!!
                generateSequence(this) { it.parentFile!! }.takeWhile { it != cacheDir }.forEach {
                    when {
                        it.isDirectory -> applyOrMode(it, 0b001001001)
                        it.isFile -> applyOrMode(it, 0b100100100)
                    }
                }
            }
        }
    }

    fun getReleaseUri(context: Context, cacheFileName: String): Uri {
        val file = getReleaseFile(context, cacheFileName)
        val packageInfo =
            try {
                context.packageManager.getPackageInfoCompat(
                    context.packageName,
                    PackageManager.GET_PROVIDERS
                )
            } catch (e: Exception) {
                null
            }
        val authority =
            packageInfo?.providers?.find { it.name == Provider::class.java.name }!!.authority
        return Uri.Builder()
            .scheme("content")
            .authority(authority)
            .encodedPath(file.path.drop(context.cacheDir.path.length))
            .build()
    }

    fun getTemporaryFile(context: Context): File {
        return File(ensureCacheDir(context, TEMP_DIR), UUID.randomUUID().toString())
    }

    fun cleanupNow(context: Context) {
        thread {
            cleanup(
                context.cacheDir,
                aged = listOf(Pair(RELEASE_DIR, Duration.ZERO), Pair(TEMP_DIR, Duration.ZERO)),
            )
        }
    }

    /**
     * Call once from the application's onCreate. The leftovers are moved aside
     * right here, before any preset load, restore or save can start, so none
     * can mix into one. That is one rename each, however big the folder is.
     * A thread then deletes what was moved aside and ages the other folders;
     * deleting on that thread directly could remove the folder a load had just
     * extracted into.
     */
    fun cleanup(context: Context) {
        removeLeftovers(context.cacheDir)
        thread {
            cleanup(
                context.cacheDir,
                aged = listOf(Pair(RELEASE_DIR, 24.hours), Pair(TEMP_DIR, 1.hours)),
            )
        }
    }

    /**
     * Folders and files that preset loads, backup restores and preset saves
     * extract into and delete again when they finish. Only a crashed run leaves
     * one behind, and the extraction does not clear a folder that has files in
     * it, so a stale one would mix into the next load.
     *
     * Every other entry in the cache folder is left alone: the squig, matcheq
     * and github caches are meant to survive restarts, and the log is written
     * from the moment the app starts.
     */
    internal val LEFTOVERS = listOf("preset", "preset_layout", "restore", "liveprog", "metadata")

    private const val STALE_PREFIX = ".stale-"

    internal fun removeLeftovers(cacheDir: File) {
        LEFTOVERS.forEach { name ->
            val file = File(cacheDir, name)
            if (file.exists() && !file.renameTo(File(cacheDir, STALE_PREFIX + UUID.randomUUID()))) {
                file.deleteRecursively()
            }
        }
    }

    /** Deletes what [removeLeftovers] moved aside, including by an earlier run that stopped before it got here. */
    internal fun deleteStale(cacheDir: File) {
        cacheDir.listFiles()?.forEach { if (it.name.startsWith(STALE_PREFIX)) it.deleteRecursively() }
    }

    /** Ages out the [aged] folders by last use. */
    internal fun cleanup(
        cacheDir: File,
        aged: List<Pair<String, Duration>>,
        lastUsed: (File) -> Long? = ::accessedSeconds,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        Timber.i("cleaning up")

        deleteStale(cacheDir)
        aged.forEach { (name, duration) ->
            val file = File(cacheDir, name)
            if (file.exists()) {
                if (file.isDirectory) {
                    cleanupDir(file, duration, lastUsed, nowMs)
                } else {
                    file.delete()
                }
            }
        }
    }

    private fun accessedSeconds(file: File): Long? = try {
        Os.lstat(file.path).st_atime
    } catch (e: Exception) {
        null
    }

    private fun cleanupDir(dir: File, duration: Duration, lastUsed: (File) -> Long?, nowMs: Long) {
        dir.listFiles()?.forEach {
            val older = duration <= Duration.ZERO || run {
                val olderThan = nowMs / 1000L - duration.inWholeSeconds
                val used = lastUsed(it)
                used != null && used < olderThan
            }
            if (older) {
                if (it.isDirectory) {
                    cleanupDir(it, duration, lastUsed, nowMs)
                    if (it.isDirectory) {
                        it.delete()
                    }
                } else {
                    it.delete()
                }
            }
        }
    }

    class Provider : ContentProvider() {
        companion object {
            private val defaultColumns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        }

        private fun getFileAndTypeForUri(uri: Uri): Pair<File, String> {
            return when (uri.pathSegments?.firstOrNull()) {
                RELEASE_DIR -> Pair(
                    File(context!!.cacheDir, uri.encodedPath!!),
                    "application/vnd.android.package-archive"
                )
                else -> throw SecurityException()
            }
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri, projection: Array<String>?,
            selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
        ): Cursor {
            val file = getFileAndTypeForUri(uri).first
            val columns = (projection ?: defaultColumns).mapNotNull {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> Pair(it, file.name)
                    OpenableColumns.SIZE -> Pair(it, file.length())
                    else -> null
                }
            }.unzip()
            return MatrixCursor(columns.first.toTypedArray()).apply { addRow(columns.second.toTypedArray()) }
        }

        override fun getType(uri: Uri): String = getFileAndTypeForUri(uri).second

        private val unsupported: Nothing
            get() = throw UnsupportedOperationException()

        override fun insert(uri: Uri, contentValues: ContentValues?): Uri = unsupported
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            unsupported

        override fun update(
            uri: Uri, contentValues: ContentValues?,
            selection: String?, selectionArgs: Array<out String>?,
        ): Int = unsupported

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val openMode = when (mode) {
                "r" -> ParcelFileDescriptor.MODE_READ_ONLY
                "w", "wt" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE
                "wa" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_APPEND
                "rw" -> ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
                "rwt" -> ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE
                else -> throw IllegalArgumentException()
            }
            val file = getFileAndTypeForUri(uri).first
            return ParcelFileDescriptor.open(file, openMode)
        }
    }
}

