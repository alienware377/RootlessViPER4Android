package me.timschneeberger.rootlessjamesdsp.backup

import java.io.File
import java.security.MessageDigest

/**
 * A short code that changes whenever anything an automatic backup would hold
 * changes, so a run with the same code as the last good one can be skipped.
 */
object BackupFingerprint {
    /** One thing that goes into a backup: its name in the archive and the file. */
    data class Source(val entryPath: String, val file: File)

    /**
     * Settings and profiles are small and are read in full, so an edit that
     * keeps the size and falls in the same clock tick is still seen. Library
     * files can be large audio, where size and modified time have to do.
     */
    private fun readsContent(entryPath: String) =
        entryPath.startsWith("shared_prefs/") || entryPath.startsWith("profiles/")

    /**
     * @param extra anything else that ends up in the archive, such as the
     *        app version written into its metadata
     */
    fun of(sources: List<Source>, extra: List<String> = emptyList()): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun put(line: String) = digest.update((line + "\n").toByteArray())

        extra.forEach { put("extra:$it") }
        sources
            .filter { it.file.isFile }
            .sortedBy { it.entryPath }
            .forEach { s ->
                if (readsContent(s.entryPath)) {
                    val inner = MessageDigest.getInstance("SHA-256")
                    s.file.inputStream().use { input ->
                        val buf = ByteArray(8192)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) inner.update(buf, 0, n)
                    }
                    put("${s.entryPath}|c|" + inner.digest().joinToString("") { "%02x".format(it) })
                } else {
                    put("${s.entryPath}|f|${s.file.length()}|${s.file.lastModified()}")
                }
            }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Backups to remove once the new one is safely written: everything past
     * the newest [keep], never the new one itself. Names carry the date, so
     * name order is age order.
     */
    fun expired(names: List<String>, keep: Int, justWritten: String?): List<String> =
        names.sortedDescending()
            .drop(keep.coerceAtLeast(1))
            .filter { it != justWritten }
}
