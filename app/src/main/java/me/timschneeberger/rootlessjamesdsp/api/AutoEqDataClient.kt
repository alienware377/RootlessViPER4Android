package me.timschneeberger.rootlessjamesdsp.api

import android.content.Context
import me.timschneeberger.rootlessjamesdsp.matcheq.AutoEqIndex
import org.json.JSONArray
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Downloads the few AutoEq repository files Match EQ needs: the results index,
 * one headphone's result CSV, and target curves.
 *
 * Nothing from AutoEq is bundled with the app. The measurements belong to the
 * people who made them and come with no licence of their own, so the app
 * fetches only the file the user picks, straight from the AutoEq repository,
 * the same way the AutoEQ profile search already fetches profiles.
 *
 * Files are read at the AutoEq commit the AutoEQ search service is built from
 * (AutoEqPackages' version.json), so a name and source picked in the search are
 * guaranteed to be in the index. If that cannot be found, the main branch is
 * used. Everything is cached under the app's cache folder per commit, and the
 * folders of older commits are removed when a new commit is found.
 *
 * All calls block: run them off the main thread.
 */
class AutoEqDataClient(
    private val cacheRoot: File,
    private val download: (String) -> String = { url -> httpGet(url) },
    private val now: () -> Long = System::currentTimeMillis,
) {

    constructor(context: Context) : this(File(context.cacheDir, "matcheq"))

    class NotFoundException : Exception("not found")

    private class Known(val commit: String, val until: Long)

    /**
     * The AutoEq commit to read from. Remembered for a week on disk. The answer
     * is also kept in memory, for the same time when it is fresh and for an hour
     * after a failed lookup (30 seconds when there is no commit saved to fall back on): a pick asks for it up to three times, and on a
     * network that does not answer each ask would wait out its own timeout
     * although everything needed is cached under the older commit.
     */
    fun commit(): String {
        val key = cacheRoot.path
        val t = now()
        known[key]?.takeIf { t < it.until }?.let { return it.commit }

        val f = File(cacheRoot, "commit.txt")
        val cached = runCatching { f.readText().trim() }.getOrNull()?.takeIf { COMMIT_RE.matches(it) }
        if (cached != null) {
            val age = t - f.lastModified()
            if (age in 0 until WEEK_MS) {
                known[key] = Known(cached, t + WEEK_MS - age)
                return cached
            }
        }
        val found = runCatching {
            val json = JSONArray(download(VERSION_URL))
            json.getJSONObject(0).getString("commit").also { require(COMMIT_RE.matches(it)) }
        }.onFailure { Timber.w(it, "AutoEq version lookup failed") }.getOrNull()

        if (found == null) {
            // With a commit on hand the failure is remembered for an hour. With none, the main
            // branch stands in only for a moment, so one pick still asks once but the next
            // one after reconnecting gets the commit the search service is built from.
            val use = cached ?: FALLBACK_REF
            known[key] = Known(use, t + if (cached != null) RETRY_MS else SHORT_RETRY_MS)
            return use
        }
        cacheRoot.mkdirs()
        runCatching { f.writeText(found) }
        if (found != cached) removeOtherCommits(found)
        known[key] = Known(found, t + WEEK_MS)
        return found
    }

    /** Older commits are never read again and each holds an index of about a megabyte. */
    private fun removeOtherCommits(keep: String) {
        cacheRoot.listFiles()?.forEach { if (it.isDirectory && it.name != keep) it.deleteRecursively() }
    }

    fun index(commit: String): List<AutoEqIndex.Entry> =
        AutoEqIndex.parse(cached(commit, "results/INDEX.md"))

    /** The same as finding [name] and [source] in [index], without parsing every line of it. */
    fun find(commit: String, name: String, source: String?): AutoEqIndex.Entry? =
        AutoEqIndex.find(cached(commit, "results/INDEX.md"), name, source)

    /** A headphone's result CSV. Throws [NotFoundException] when none was published. */
    fun resultCsv(commit: String, entry: AutoEqIndex.Entry): String =
        cached(commit, entry.csvPath())

    /** A target curve CSV from targets/. */
    fun targetCsv(commit: String, file: String): String =
        cached(commit, "targets/" + AutoEqIndex.encodeSegment(file))

    private fun cached(commit: String, path: String): String {
        val dir = File(cacheRoot, commit)
        // Readable but short, with a hash so two long names cannot collide.
        val safe = path.substringAfterLast('/').replace(UNSAFE_RE, "_").take(100)
        val local = File(dir, safe + "_" + Integer.toHexString(path.hashCode()))
        if (local.isFile && local.length() > 0) return local.readText()
        val text = download("$RAW_BASE/$commit/$path")
        dir.mkdirs()
        // Written aside and moved into place, so a half-written file is never read back.
        runCatching {
            val tmp = File(dir, local.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(local)) tmp.delete()
        }
        return text
    }

    companion object {
        private const val RAW_BASE = "https://raw.githubusercontent.com/jaakkopasanen/AutoEq"
        internal const val VERSION_URL = "https://raw.githubusercontent.com/timschneeb/AutoEqPackages/main/version.json"
        private const val FALLBACK_REF = "master"
        private const val WEEK_MS = 7L * 24 * 3600 * 1000
        private const val RETRY_MS = 3600L * 1000
        private const val SHORT_RETRY_MS = 30L * 1000
        private val COMMIT_RE = Regex("[0-9a-f]{40}")
        private val UNSAFE_RE = Regex("[^A-Za-z0-9._-]")

        // Per cache folder and for the life of the process, so reopening the
        // screen does not ask again right after a failed lookup.
        private val known = ConcurrentHashMap<String, Known>()

        internal fun httpGet(url: String): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            try {
                val code = conn.responseCode
                if (code == 404) throw NotFoundException()
                if (code != 200) throw IllegalStateException("HTTP $code")
                return conn.inputStream.bufferedReader().readText()
            } catch (e: FileNotFoundException) {
                throw NotFoundException()
            } finally {
                conn.disconnect()
            }
        }
    }
}
