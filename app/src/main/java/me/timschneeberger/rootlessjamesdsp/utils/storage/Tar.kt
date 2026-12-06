package me.timschneeberger.rootlessjamesdsp.utils.storage

import android.system.ErrnoException
import org.kamranzafar.jtar.TarEntry
import org.kamranzafar.jtar.TarHeader
import org.kamranzafar.jtar.TarInputStream
import org.kamranzafar.jtar.TarOutputStream
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

object Tar {
    private const val FILE_METADATA = "metadata"
    private const val METADATA_MODE = 420 // 0644
    private const val STALE_WORK_FOLDER_MS = 6L * 60 * 60 * 1000
    private val workFolderCounter = AtomicLong()

    /**
     * Runs [block] with a fresh, empty folder inside [parent] and removes it
     * afterwards, whatever happens. Every call gets its own folder, so two
     * loads at once cannot see each other's files and a failed one cannot
     * leave anything behind for the next.
     */
    fun <T> withWorkFolder(parent: File, prefix: String, block: (File) -> T): T {
        sweepStaleWorkFolders(parent, prefix)
        val folder = File(
            parent,
            "$prefix-${System.currentTimeMillis()}-${workFolderCounter.incrementAndGet()}"
        )
        folder.deleteRecursively()
        if (!folder.mkdirs() && !folder.isDirectory)
            throw IOException("Cannot create ${folder.absolutePath}")
        try {
            return block(folder)
        }
        finally {
            folder.deleteRecursively()
        }
    }

    // Left behind only when the process died in the middle of a load. The
    // plain folder name is what earlier versions used.
    private fun sweepStaleWorkFolders(parent: File, prefix: String) {
        File(parent, prefix).deleteRecursively()
        val limit = System.currentTimeMillis() - STALE_WORK_FOLDER_MS
        parent.listFiles { f ->
            // 0 is what a folder reports when it vanished a moment ago, for
            // instance one a load that is running has just cleared and made
            // again, so it says nothing about age
            val modified = f.lastModified()
            f.isDirectory && f.name.startsWith("$prefix-") && modified in 1 until limit
        }?.forEach { it.deleteRecursively() }
    }

    /**
     * Create tar composer
     * @throws FileNotFoundException if file already exists as a directory or cannot be created for other reasons
     * @throws SecurityException if write access is denied
     */
    class Composer: AutoCloseable {
        constructor(outputStream: OutputStream) {
            stream = TarOutputStream(outputStream)
        }

        constructor(file: File) {
            stream = TarOutputStream(file)
        }

        private val stream: TarOutputStream

        var metadata = mutableMapOf<String, String>()

        fun add(file: File, entryPath: String? = null): Boolean {
            if (!file.exists() || file.isDirectory) {
                Timber.e("addFile: ${file.absolutePath} is not valid")
                return false
            }

            stream.putNextEntry(TarEntry(file, (entryPath ?: file.name)))
            BufferedInputStream(FileInputStream(file)).use { origin ->
                var count: Int
                val data = ByteArray(2048)
                while (origin.read(data).also { count = it } != -1) {
                    stream.write(data, 0, count)
                }
                stream.flush()
            }
            return true
        }

        override fun close() {
            // Straight from memory: a file under a fixed name in the cache
            // would let two archives written at once swap their metadata.
            val bytes = metadata
                .map { "${it.key}=${it.value}" }
                .joinToString("\n")
                .toByteArray()
            stream.putNextEntry(
                TarEntry(
                    TarHeader.createHeader(
                        FILE_METADATA,
                        bytes.size.toLong(),
                        System.currentTimeMillis() / 1000,
                        false,
                        METADATA_MODE
                    )
                )
            )
            stream.write(bytes)
            stream.flush()
            stream.close()
        }
    }

    /** Create tar reader */
    class Reader(
        private val inStream: InputStream,
        private val shouldExtract: ((entryName: String) -> Boolean) = { true }
    ) {
        private fun process(onNextEntry: (tis: TarInputStream, entryName: String) -> Unit) {
            TarInputStream(BufferedInputStream(inStream)).use { tis ->
                var entry: TarEntry?
                while (tis.nextEntry.also { entry = it } != null) {
                    val entryName = entry?.name
                    entryName ?: break

                    if (!shouldExtract(entryName) && entryName != FILE_METADATA) {
                        Timber.w("Entry name ignored: $entryName")
                        continue
                    }

                    onNextEntry(tis, entryName)
                }
            }
        }

        fun validate(): Boolean {
            Timber.d("Validating preset")

            var knownCount = 0
            try {
                process { _, _ -> knownCount++ }
            }
            catch(ex: Exception) {
                Timber.e("Validation failed due to exception")
                Timber.w(ex)
                return false
            }

            if (knownCount < 1) {
                Timber.e("Archive did not contain any useful data")
                return false
            }

            return true
        }

        fun extract(targetFolder: File) : Map<String, String>? {
            // File.delete() leaves a folder that has files in it, which would
            // let an earlier, half-read archive leak into this one.
            // A folder that is already there and empty (the one a work folder
            // hands over) is left alone: clearing and making it again would
            // let a sweep of stale folders meet it half way.
            if(targetFolder.list()?.isEmpty() != true) {
                if(!targetFolder.deleteRecursively()) {
                    Timber.e("Could not clear ${targetFolder.absolutePath}")
                    return null
                }
                targetFolder.mkdirs()
            }

            val metadataBytes = ByteArrayOutputStream()
            var done = false
            try {
                val root = targetFolder.canonicalPath + File.separator
                process { stream, name ->
                    // An entry named like "../x" would land outside the folder
                    if (!File(targetFolder, name).canonicalPath.startsWith(root)) {
                        Timber.w("Entry outside the target folder ignored: $name")
                        return@process
                    }
                    var count: Int
                    val data = ByteArray(2048)
                    // create subdirectories in archive entry name
                    File(targetFolder.absolutePath + "/" + name).parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(
                        targetFolder.absolutePath + "/" + name
                    )).use { dest ->
                        while (stream.read(data).also { count = it } != -1) {
                            if (name == FILE_METADATA)
                                metadataBytes.write(data, 0, count)
                            else
                                dest.write(data, 0, count)
                        }
                        dest.flush()
                    }
                }
                metadataBytes.flush()
                done = true
            }
            catch(ex: ErrnoException) {
                Timber.e("Extraction failed; errno=${ex.errno}")
                Timber.w(ex)
                return null
            }
            catch(ex: IOException) {
                Timber.e("Extraction failed")
                Timber.w(ex)
                return null
            }
            finally {
                // Whatever got written before a failure is not a usable result
                if(!done)
                    targetFolder.deleteRecursively()
            }

            return mutableMapOf<String, String>().apply {
                metadataBytes.toString().lines().forEach {
                    val args = it.split("=")
                    if(args.size < 2)
                        return@forEach

                    this[args[0]] = args[1].trim()
                }
            }
        }
    }

}