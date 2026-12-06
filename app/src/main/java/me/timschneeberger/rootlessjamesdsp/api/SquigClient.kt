package me.timschneeberger.rootlessjamesdsp.api

import android.content.Context
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.matcheq.CurveParser
import me.timschneeberger.rootlessjamesdsp.matcheq.FrequencyCurve
import me.timschneeberger.rootlessjamesdsp.matcheq.Squig
import me.timschneeberger.rootlessjamesdsp.matcheq.SquigDb
import me.timschneeberger.rootlessjamesdsp.matcheq.SquigPhone
import me.timschneeberger.rootlessjamesdsp.matcheq.SquigTargets
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.ref.SoftReference
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** What a server said to a request that may have carried the validators of a copy we already have. */
sealed interface SquigReply {
    class Body(val text: String, val etag: String?, val lastModified: String?) : SquigReply
    /** The copy we hold is still current. */
    object NotModified : SquigReply
}

/**
 * Opens GET requests for [SquigClient]. Tests swap in canned replies. An
 * implementation throws [SquigClient.NotFoundException] for 404 and 410, and
 * an [IOException] when the host cannot be reached.
 */
fun interface SquigHttp {
    fun get(url: String, etag: String?, lastModified: String?): SquigReply
}

/** Hosts that did not answer lately, so the other requests to them go straight to saved copies. */
class HostBackoff(private val holdMs: Long = 3 * 60 * 1000L) {
    private val until = ConcurrentHashMap<String, Long>()

    fun isDown(host: String?, now: Long) = host != null && (until[host] ?: 0L) > now
    fun markDown(host: String?, now: Long) { if (host != null) until[host] = now + holdMs }
    fun markUp(host: String?) { if (host != null) until.remove(host) }

    companion object {
        val shared = HostBackoff()
    }
}

/**
 * Downloads from squig.link: the site list, phone books, target lists and
 * measurement files. Everything is cached under the app's cache folder, so a
 * search works again offline (or where squig.link is blocked) once the sites
 * have been read, and a cached copy is used when a site cannot be reached.
 *
 * A saved copy that has outlived its age is asked about, not downloaded
 * again: the server is sent the copy's ETag or date and answers "not
 * modified" without a body when nothing changed. A host that does not answer
 * is left alone for a few minutes, so a blocked network costs one wait per
 * host rather than one per file.
 *
 * All calls block: run them off the main thread.
 */
class SquigClient(
    private val cacheRoot: File,
    private val http: SquigHttp = UrlSquigHttp,
    private val now: () -> Long = System::currentTimeMillis,
    private val backoff: HostBackoff = HostBackoff.shared,
) {

    constructor(context: Context) : this(File(context.cacheDir, "squig"))

    class NotFoundException : Exception("not found")

    fun databases(): List<SquigDb> = Squig.parseSites(text(Squig.SITES_URL, DAY_MS))
        .also { if (it.isEmpty()) throw IllegalStateException("empty site list") }

    /**
     * The parsed phone book. The parsed list is kept in memory (where the system
     * may reclaim it) for as long as the saved file it came from is unchanged
     * and still young enough to use, so opening the search again or turning the
     * screen does not read and parse some 200 files again. A file that was
     * downloaded again or confirmed as current has a new date and is read anew.
     */
    fun phoneBook(db: SquigDb): List<SquigPhone> {
        val url = Squig.dataUrl(db) + "phone_book.json"
        val file = fileFor(url)
        parsedBooks[file.path]
            ?.takeIf { it.stamp == file.lastModified() && it.length == file.length() && fresh(url, PHONE_BOOK_MS) != null }
            ?.phones?.get()?.let { return it }
        val phones = Squig.parsePhoneBook(text(url, PHONE_BOOK_MS))
        parsedBooks[file.path] = Parsed(file.lastModified(), file.length(), SoftReference(phones))
        return phones
    }

    private class Parsed(val stamp: Long, val length: Long, val phones: SoftReference<List<SquigPhone>>)

    /** True when this database's phone book is on the phone and fresh enough to use without asking. */
    fun hasPhoneBook(db: SquigDb): Boolean = fresh(Squig.dataUrl(db) + "phone_book.json", PHONE_BOOK_MS) != null

    /** The site's target list, or null when its page does not list any. */
    fun targets(db: SquigDb): SquigTargets? {
        val html = text(db.baseUrl, WEEK_MS)
        val script = Squig.configScriptUrl(html, db.baseUrl) ?: return null
        return Squig.parseTargets(text(script, WEEK_MS), db.baseUrl)
    }

    fun target(targets: SquigTargets, name: String): FrequencyCurve =
        parse(text(Squig.targetUrl(targets, name), MONTH_MS))

    /**
     * The measurement for [file], both channels averaged when both are there.
     * Throws [NotFoundException] when the site has none of the files.
     */
    fun measurement(db: SquigDb, file: String): FrequencyCurve {
        val (left, right, single) = Squig.measurementUrls(db, file)
        // The channels are separate files on the same host: ask for both at once.
        val rightTask = FutureTask { channel(right) }
        Thread(rightTask, "SquigChannel").apply { isDaemon = true }.start()
        val l = channel(left)
        val r = try {
            rightTask.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        val channels = listOfNotNull(l, r)
        if (channels.isNotEmpty()) return Squig.average(channels)
        return parse(text(single, MONTH_MS))
    }

    private fun channel(url: String): FrequencyCurve? =
        try { parse(text(url, MONTH_MS)) } catch (e: NotFoundException) { null }

    private fun parse(text: String): FrequencyCurve =
        (CurveParser.parse(text, listOf("raw", "spl")) as? CurveParser.Result.Ok)?.takeIf { !it.isGraphicEq }?.curve
            ?: throw IllegalStateException("unreadable file")

    // ------------------------------------------------------------ cache

    private fun fileFor(url: String): File {
        val tail = url.substringAfterLast('/').replace(UNSAFE_RE, "_").take(60)
        return File(cacheRoot, tail + "_" + Integer.toHexString(url.hashCode()) + "_" + url.length)
    }

    /** Where the ETag and date the server gave for [local] are kept. */
    private fun validatorsFor(local: File) = File(cacheRoot, local.name + ".v")

    private fun fresh(url: String, maxAge: Long): File? = fileFor(url).takeIf {
        it.isFile && it.length() > 0 && now() - it.lastModified() < maxAge
    }

    /**
     * The text at [url]: from the cache while younger than [maxAge], asked
     * about once older (and then either kept as it is or replaced), and from
     * the older cached copy when the server cannot be reached.
     */
    private fun text(url: String, maxAge: Long): String {
        fresh(url, maxAge)?.let { f -> runCatching { return f.readText() } }
        val local = fileFor(url)
        val have = local.isFile && local.length() > 0
        val host = runCatching { URI(url).host }.getOrNull()

        if (have && backoff.isDown(host, now())) {
            Timber.w("squig: $host is not answering, using cached copy of $url")
            return local.readText()
        }

        val known = if (have) readValidators(local) else null
        val reply = try {
            http.get(url, known?.first, known?.second).also { backoff.markUp(host) }
        } catch (e: NotFoundException) {
            throw e
        } catch (e: Exception) {
            if (e is IOException) backoff.markDown(host, now())
            if (have) {
                Timber.w(e, "squig: using cached copy of $url")
                return local.readText()
            }
            throw e
        }

        return when (reply) {
            is SquigReply.NotModified -> {
                if (!have) throw IllegalStateException("not modified, but nothing cached")
                // Still current: young again, so it is not asked about for another [maxAge].
                local.setLastModified(now())
                local.readText()
            }
            is SquigReply.Body -> {
                runCatching {
                    cacheRoot.mkdirs()
                    // Written aside and moved into place, so a half-written file is never read back.
                    val tmp = File(cacheRoot, local.name + ".tmp")
                    tmp.writeText(reply.text)
                    if (!tmp.renameTo(local)) {
                        local.delete()
                        if (!tmp.renameTo(local)) tmp.delete()
                    }
                    local.setLastModified(now())
                    writeValidators(local, reply.etag, reply.lastModified)
                }
                reply.text
            }
        }
    }

    private fun readValidators(local: File): Pair<String?, String?>? {
        val lines = runCatching { validatorsFor(local).readLines() }.getOrNull() ?: return null
        val etag = lines.getOrNull(0)?.ifEmpty { null }
        val modified = lines.getOrNull(1)?.ifEmpty { null }
        return if (etag == null && modified == null) null else etag to modified
    }

    private fun writeValidators(local: File, etag: String?, lastModified: String?) {
        val f = validatorsFor(local)
        if (etag == null && lastModified == null) {
            f.delete()
        } else {
            f.writeText((etag ?: "") + "\n" + (lastModified ?: "") + "\n")
        }
    }

    companion object {
        private const val DAY_MS = 24L * 3600 * 1000
        private const val PHONE_BOOK_MS = 3 * DAY_MS
        private const val WEEK_MS = 7 * DAY_MS
        private const val MONTH_MS = 30 * DAY_MS
        // The biggest phone book (Hangout.Audio's) is about 200 KB; measurements are tens of KB.
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val BOM = 0xFEFF.toChar()
        private val UNSAFE_RE = Regex("[^A-Za-z0-9._-]")

        // By saved file, shared by every screen that opens the search.
        private val parsedBooks = ConcurrentHashMap<String, Parsed>()
    }

    /** Opens real connections. */
    object UrlSquigHttp : SquigHttp {
        override fun get(url: String, etag: String?, lastModified: String?): SquigReply {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.setRequestProperty("User-Agent", "RootlessViPER4Android/${BuildConfig.VERSION_NAME}")
            etag?.let { conn.setRequestProperty("If-None-Match", it) }
            lastModified?.let { conn.setRequestProperty("If-Modified-Since", it) }
            try {
                val code = conn.responseCode
                if (code == 304) return SquigReply.NotModified
                if (code == 404 || code == 410) throw NotFoundException()
                if (code != 200) throw IllegalStateException("HTTP $code")
                val bytes = conn.inputStream.use { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(16384)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        buf.write(chunk, 0, n)
                        if (buf.size() > MAX_BYTES) throw IllegalStateException("file too large")
                    }
                    buf.toByteArray()
                }
                return SquigReply.Body(
                    String(bytes, Charsets.UTF_8).trimStart(BOM),
                    conn.getHeaderField("ETag")?.trim()?.ifEmpty { null },
                    conn.getHeaderField("Last-Modified")?.trim()?.ifEmpty { null },
                )
            } catch (e: FileNotFoundException) {
                throw NotFoundException()
            } finally {
                conn.disconnect()
            }
        }
    }
}
