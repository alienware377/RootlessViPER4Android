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
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads from squig.link: the site list, phone books, target lists and
 * measurement files. Everything is cached under the app's cache folder, so a
 * search works again offline (or where squig.link is blocked) once the sites
 * have been read, and a cached copy is used when a site cannot be reached.
 *
 * All calls block: run them off the main thread.
 */
class SquigClient(context: Context) {

    class NotFoundException : Exception("not found")

    private val cacheRoot = File(context.cacheDir, "squig")

    fun databases(): List<SquigDb> = Squig.parseSites(text(Squig.SITES_URL, DAY_MS))
        .also { if (it.isEmpty()) throw IllegalStateException("empty site list") }

    fun phoneBook(db: SquigDb): List<SquigPhone> =
        Squig.parsePhoneBook(text(Squig.dataUrl(db) + "phone_book.json", 3 * DAY_MS))

    /** True when this database's phone book is on the phone and fresh enough to use without asking. */
    fun hasPhoneBook(db: SquigDb): Boolean = fresh(Squig.dataUrl(db) + "phone_book.json", 3 * DAY_MS) != null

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
        val channels = listOf(left, right).mapNotNull { url ->
            try { parse(text(url, MONTH_MS)) } catch (e: NotFoundException) { null }
        }
        if (channels.isNotEmpty()) return Squig.average(channels)
        return parse(text(single, MONTH_MS))
    }

    private fun parse(text: String): FrequencyCurve =
        (CurveParser.parse(text, listOf("raw", "spl")) as? CurveParser.Result.Ok)?.takeIf { !it.isGraphicEq }?.curve
            ?: throw IllegalStateException("unreadable file")

    // ------------------------------------------------------------ cache

    private fun fileFor(url: String): File {
        val tail = url.substringAfterLast('/').replace(UNSAFE_RE, "_").take(60)
        return File(cacheRoot, tail + "_" + Integer.toHexString(url.hashCode()) + "_" + url.length)
    }

    private fun fresh(url: String, maxAge: Long): File? = fileFor(url).takeIf {
        it.isFile && it.length() > 0 && System.currentTimeMillis() - it.lastModified() < maxAge
    }

    /**
     * The text at [url]: from the cache while younger than [maxAge], downloaded
     * otherwise, and from an older cached copy when the download fails.
     */
    private fun text(url: String, maxAge: Long): String {
        fresh(url, maxAge)?.let { f -> runCatching { return f.readText() } }
        val local = fileFor(url)
        val body = try {
            get(url)
        } catch (e: NotFoundException) {
            throw e
        } catch (e: Exception) {
            if (local.isFile && local.length() > 0) {
                Timber.w(e, "squig: using cached copy of $url")
                return local.readText()
            }
            throw e
        }
        runCatching {
            cacheRoot.mkdirs()
            // Written aside and moved into place, so a half-written file is never read back.
            val tmp = File(cacheRoot, local.name + ".tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(local)) {
                local.delete()
                if (!tmp.renameTo(local)) tmp.delete()
            }
        }
        return body
    }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("User-Agent", "RootlessViPER4Android/${BuildConfig.VERSION_NAME}")
        try {
            val code = conn.responseCode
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
            return String(bytes, Charsets.UTF_8).trimStart(BOM)
        } catch (e: FileNotFoundException) {
            throw NotFoundException()
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val DAY_MS = 24L * 3600 * 1000
        private const val WEEK_MS = 7 * DAY_MS
        private const val MONTH_MS = 30 * DAY_MS
        // The biggest phone book (Hangout.Audio's) is about 200 KB; measurements are tens of KB.
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val BOM = 0xFEFF.toChar()
        private val UNSAFE_RE = Regex("[^A-Za-z0-9._-]")
    }
}
