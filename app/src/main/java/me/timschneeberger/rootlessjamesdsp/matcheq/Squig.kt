package me.timschneeberger.rootlessjamesdsp.matcheq

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.Serializable
import java.net.URI
import java.util.PriorityQueue

/** One squig.link database: a reviewer's in-ear, headphone or earbud graphs. */
data class SquigDb(
    /** The reviewer's name as squig.link shows it. */
    val site: String,
    /** "IEMs", "Headphones", "Earbuds" or "5128". */
    val type: String,
    /** Address of the graph page, ending in "/". The data folder sits under it. */
    val baseUrl: String,
) : Serializable

/** One measured file of a headphone. Several mean several tips, fits or units. */
data class SquigVariant(val label: String, val file: String) : Serializable

data class SquigPhone(val brand: String, val name: String, val variants: List<SquigVariant>) {
    val fullName: String get() = if (brand.isBlank() || name.startsWith(brand, ignoreCase = true)) name else "$brand $name"

    // Worked out once: a search runs over some 27,000 of these on every key press.
    internal val searchName: String by lazy { Squig.normalize(fullName) }
    internal val searchText: String by lazy {
        val all = searchName + " " + Squig.normalize(brand) + " " + variants.joinToString(" ") { Squig.normalize(it.label) }
        all + " " + all.replace(" ", "")
    }
    internal val searchCompact: String by lazy { searchName.replace(" ", "") }
    internal val searchWords: List<String> by lazy { searchName.split(' ') }
    internal val sortKey: String by lazy { fullName.lowercase() }
}

data class SquigHit(val db: SquigDb, val phone: SquigPhone)

/** A site's target curves, in the groups its graph page shows them in. */
data class SquigTargets(val dataUrl: String, val groups: List<Pair<String, List<String>>>) {
    val names: List<String> get() = groups.flatMap { it.second }
}

/**
 * Reads squig.link: the list of reviewer sites, each site's phone book and
 * target list, and the measurement files.
 *
 * Nothing from squig.link is bundled. The site list, phone books and files
 * are fetched as the user searches and picks, the same way the graph pages
 * themselves load them, and the measurements stay their reviewers' own.
 *
 * Every site runs a copy of the same graph tool, but each is configured by
 * hand, so the parsing here is forgiving: phone books spell "suffix" three
 * ways, a name can be a list, and some entries keep their files under
 * "variants" instead of "file".
 */
object Squig {
    const val SITES_URL = "https://squig.link/squigsites.json"
    const val ROOT_URL = "https://squig.link/"

    /**
     * Sites whose files are not public. Crinacle's graphs at Hangout.Audio
     * refuse direct downloads (403), and his measurements are in AutoEQ already.
     */
    private val PRIVATE_HOSTS = setOf("graph.hangout.audio")

    // ------------------------------------------------------------ site list

    fun parseSites(json: String): List<SquigDb> {
        val out = ArrayList<SquigDb>()
        for (el in parseArray(json)) {
            val s = el as? JsonObject ?: continue
            val user = str(s, "username") ?: continue
            val name = str(s, "name") ?: user
            val urlType = str(s, "urlType") ?: continue
            val alt = str(s, "altDomain")
            val dbs = s.get("dbs") as? JsonArray ?: continue
            for (d in dbs) {
                val db = d as? JsonObject ?: continue
                val type = str(db, "type") ?: continue
                val folder = str(db, "folder") ?: "/"
                val base = baseUrl(urlType, user, alt, folder) ?: continue
                if (runCatching { URI(base).host }.getOrNull() in PRIVATE_HOSTS) continue
                out.add(SquigDb(name, type, base))
            }
        }
        return out
    }

    /** Where a site's graph page lives. The same rules the squig.link site list itself uses. */
    fun baseUrl(urlType: String, username: String, altDomain: String?, folder: String): String? {
        val f = "/" + folder.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val user = username.trim()
        if (!USER_RE.matches(user)) return null
        return when (urlType) {
            "subdomain" -> "https://$user.squig.link$f"
            "root" -> "https://squig.link$f"
            "labFolder" -> "https://squig.link/lab/$user$f"
            "altDomain" -> altDomain?.trim()?.trimEnd('/')?.takeIf { it.startsWith("https://") }?.let { it + f }
            else -> null
        }
    }

    // ------------------------------------------------------------ phone books

    fun parsePhoneBook(json: String): List<SquigPhone> {
        val out = ArrayList<SquigPhone>()
        for (b in parseArray(json)) {
            val brandObj = b as? JsonObject ?: continue
            val brand = textOf(brandObj.get("name")) ?: ""
            val phones = brandObj.get("phones") as? JsonArray ?: continue
            for (p in phones) {
                val o = p as? JsonObject ?: continue
                val name = textOf(o.get("name")) ?: continue
                val variants = variantsOf(o)
                if (variants.isNotEmpty()) out.add(SquigPhone(brand.trim(), name.trim(), variants))
            }
        }
        return out
    }

    private fun variantsOf(o: JsonObject): List<SquigVariant> {
        val files = stringsOf(o.get("file"))
        if (files.isNotEmpty()) {
            val suffixes = SUFFIX_KEYS.firstNotNullOfOrNull { k -> o.get(k)?.let { stringsOf(it) } } ?: emptyList()
            return files.mapIndexed { i, f ->
                // Suffix lists are hand written and sometimes a different length
                // from the file list, so a missing one falls back to the file name.
                val label = suffixes.getOrNull(i)?.takeIf { it.isNotBlank() && files.size == suffixes.size }
                    ?: if (files.size == 1) "" else f
                SquigVariant(label.trim(), f)
            }.distinctBy { it.file }
        }
        // Newer layout: { "variants": [ { "suffix": "...", "samples": { "files": [...], "labels": [...] } } ] }
        val out = ArrayList<SquigVariant>()
        (o.get("variants") as? JsonArray)?.forEach { v ->
            val vo = v as? JsonObject ?: return@forEach
            val suffix = textOf(vo.get("suffix")) ?: ""
            val samples = vo.get("samples") as? JsonObject
            val sFiles = stringsOf(samples?.get("files"))
            val sLabels = stringsOf(samples?.get("labels"))
            sFiles.forEachIndexed { i, f ->
                val parts = listOfNotNull(suffix.ifBlank { null }, sLabels.getOrNull(i)?.ifBlank { null })
                out.add(SquigVariant(parts.joinToString(", ").ifEmpty { f }, f))
            }
        }
        return out.distinctBy { it.file }
    }

    // ------------------------------------------------------------ targets

    /** The address of the config script a graph page loads, made absolute. */
    fun configScriptUrl(html: String, pageUrl: String): String? {
        val m = CONFIG_SRC_RE.find(html) ?: return null
        return resolve(pageUrl, m.groupValues[1])
    }

    /**
     * Reads the `targets = [ { type: "...", files: [ ... ] }, ... ]` list and
     * the data folder (`DIR`) out of a graph page's config script. Commented-out
     * entries are left out, as the page leaves them out.
     */
    fun parseTargets(js: String, pageUrl: String): SquigTargets? {
        val code = stripComments(js)
        val start = TARGETS_RE.find(code) ?: return null
        val open = start.range.last
        val close = matchingBracket(code, open) ?: return null
        val body = code.substring(open, close + 1)
        val groups = ArrayList<Pair<String, List<String>>>()
        for (g in GROUP_RE.findAll(body)) {
            val files = STRING_RE.findAll(g.groupValues[3]).map { unescape(it.groupValues[2]).trim() }
                .filter { it.isNotEmpty() }.distinct().toList()
            if (files.isNotEmpty()) groups.add(g.groupValues[2].trim() to files)
        }
        if (groups.isEmpty()) return null
        // The page fetches from DIR, so it is relative to the page, not to the
        // script (several sites keep the script in assets/js/).
        val dir = DIR_RE.find(code)?.groupValues?.get(2)?.trim()?.ifEmpty { null } ?: "data/"
        val dataUrl = resolve(pageUrl, if (dir.endsWith("/")) dir else "$dir/") ?: return null
        return SquigTargets(dataUrl, groups)
    }

    // ------------------------------------------------------------ files

    fun dataUrl(db: SquigDb) = db.baseUrl + "data/"

    /** Left channel, right channel, then a single file: sites keep them each of these ways. */
    fun measurementUrls(db: SquigDb, file: String): List<String> {
        val d = dataUrl(db)
        return listOf(" L.txt", " R.txt", ".txt").map { d + AutoEqIndex.encodeSegment(file + it) }
    }

    fun targetUrl(targets: SquigTargets, name: String) =
        targets.dataUrl + AutoEqIndex.encodeSegment("$name Target.txt")

    /** Averages channels in dB on the common grid, the way the graph tool's "AVG" does. */
    fun average(curves: List<FrequencyCurve>): FrequencyCurve {
        require(curves.isNotEmpty())
        if (curves.size == 1) return curves[0]
        val grid = Curves.grid
        val sum = DoubleArray(grid.size)
        for (c in curves) {
            val g = Curves.interpolate(c.freq, c.gain, grid)
            for (i in grid.indices) sum[i] += g[i]
        }
        return FrequencyCurve(grid, DoubleArray(grid.size) { sum[it] / curves.size })
    }

    /**
     * Rig for target suggestions. squig.link reviewers mostly measure in-ears
     * on IEC 711 couplers and over-ears on clones of the GRAS rigs, the same
     * kind of rig Super Review uses, so their AutoEq targets fit; "5128" pages
     * are measured on a B&K 5128. Only used to order and recommend targets.
     */
    fun rigFor(type: String): Rig? = when (type.trim().lowercase()) {
        "iems", "iem" -> Rig("Super Review", "in-ear", null)
        "earbuds", "earbud" -> Rig("Super Review", "earbud", null)
        "headphones", "headphone" -> Rig("Super Review", "over-ear", null)
        "5128" -> Rig("HypetheSonics", "in-ear", "Bruel & Kjaer 5128")
        else -> null
    }

    // ------------------------------------------------------------ search

    /**
     * Every word must appear, spacing aside ("hd600" finds "HD 600" and back);
     * names that start with the words come first. Ties go by name, then site,
     * then the order the phones were given in.
     *
     * Only the best [limit] hits are kept while scanning, so a one-letter query
     * that matches most of 27,000 phones does not sort them all. [checkCancelled]
     * is called every few hundred phones and may throw to stop a search that was
     * overtaken by the next key press.
     */
    fun search(
        books: List<Pair<SquigDb, List<SquigPhone>>>, query: String, limit: Int = 300,
        checkCancelled: () -> Unit = {},
    ): List<SquigHit> {
        require(limit >= 0)
        val words = normalize(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || limit == 0) return emptyList()
        val q = words.joinToString(" ")
        val qCompact = words.joinToString("")
        // The worst kept hit sits at the head, ready to be replaced by a better one.
        val kept = PriorityQueue<Scored>(limit + 1, BEST_FIRST.reversed())
        var scanned = 0
        var order = 0
        for ((db, phones) in books) {
            val siteKey = db.site.lowercase()
            for (p in phones) {
                if (++scanned % CHECK_EVERY == 0) checkCancelled()
                if (!words.all { p.searchText.contains(it) }) continue
                val full = p.searchName
                val compact = p.searchCompact
                val score = when {
                    full == q || compact == qCompact -> 0
                    full.startsWith(q) || compact.startsWith(qCompact) -> 1
                    words.all { w -> p.searchWords.any { it.startsWith(w) } } -> 2
                    else -> 3
                }
                val hit = Scored(score, p.sortKey, siteKey, order++, db, p)
                if (kept.size < limit) kept.add(hit)
                else if (BEST_FIRST.compare(hit, kept.peek()) < 0) { kept.poll(); kept.add(hit) }
            }
        }
        return kept.sortedWith(BEST_FIRST).map { SquigHit(it.db, it.phone) }
    }

    private class Scored(
        val score: Int, val name: String, val site: String, val order: Int,
        val db: SquigDb, val phone: SquigPhone,
    )

    private val BEST_FIRST = compareBy<Scored>({ it.score }, { it.name }, { it.site }, { it.order })
    private const val CHECK_EVERY = 256

    fun normalize(s: String): String =
        s.lowercase().replace(PUNCT_RE, " ").replace(SPACE_RE, " ").trim()

    // ------------------------------------------------------------ helpers

    private fun parseArray(json: String): JsonArray {
        val el = runCatching { JsonParser.parseString(json.trimStart(0xFEFF.toChar())) }.getOrNull()
        return el as? JsonArray ?: JsonArray()
    }

    private fun str(o: JsonObject, key: String): String? =
        o.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.ifEmpty { null }

    /** A string, or the first string of a list. */
    private fun textOf(el: JsonElement?): String? = stringsOf(el).firstOrNull()?.ifBlank { null }

    private fun stringsOf(el: JsonElement?): List<String> = when {
        el == null || el.isJsonNull -> emptyList()
        el.isJsonPrimitive -> listOf(el.asString)
        el.isJsonArray -> el.asJsonArray.mapNotNull { if (it.isJsonPrimitive) it.asString else null }
        else -> emptyList()
    }

    private fun resolve(base: String, ref: String): String? =
        runCatching { URI(base).resolve(ref.trim().replace(" ", "%20")).toString() }.getOrNull()
            ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }

    /** Drops line and block comments, leaving anything inside quotes alone. */
    fun stripComments(js: String): String {
        val out = StringBuilder(js.length)
        var i = 0
        var quote = 0.toChar()
        while (i < js.length) {
            val c = js[i]
            if (quote != 0.toChar()) {
                out.append(c)
                if (c == '\\' && i + 1 < js.length) { out.append(js[i + 1]); i += 2; continue }
                if (c == quote) quote = 0.toChar()
                i++
                continue
            }
            when {
                c == '"' || c == '\'' || c == '`' -> { quote = c; out.append(c); i++ }
                js.startsWith("//", i) -> { val j = js.indexOf('\n', i); i = if (j < 0) js.length else j }
                js.startsWith("/*", i) -> { val j = js.indexOf("*/", i + 2); i = if (j < 0) js.length else j + 2 }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    private fun matchingBracket(s: String, open: Int): Int? {
        var depth = 0
        var quote = 0.toChar()
        var i = open
        while (i < s.length) {
            val c = s[i]
            if (quote != 0.toChar()) {
                if (c == '\\') i++
                else if (c == quote) quote = 0.toChar()
            } else when (c) {
                '"', '\'', '`' -> quote = c
                '[' -> depth++
                ']' -> if (--depth == 0) return i
            }
            i++
        }
        return null
    }

    private val SUFFIX_KEYS = listOf("suffix", "sufix", "Sufix", "suffixes", "Suffix")
    private val USER_RE = Regex("[A-Za-z0-9._-]+")
    private val CONFIG_SRC_RE = Regex("<script[^>]+src\\s*=\\s*[\"']([^\"']*config[^\"'/]*\\.js)(?:\\?[^\"']*)?[\"']", RegexOption.IGNORE_CASE)
    private val TARGETS_RE = Regex("\\btargets\\s*=\\s*\\[")
    private val GROUP_RE = Regex("type\\s*:\\s*([\"'`])(.*?)\\1\\s*,\\s*files\\s*:\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL)
    private val STRING_RE = Regex("([\"'`])((?:\\\\.|(?!\\1)[^\\\\])*)\\1", RegexOption.DOT_MATCHES_ALL)

    private fun unescape(s: String): String = s.replace(ESCAPE_RE, "$1")
    private val ESCAPE_RE = Regex("\\\\(.)")
    private val DIR_RE = Regex("\\bDIR\\s*=\\s*([\"'`])(.*?)\\1")
    private val PUNCT_RE = Regex("[^\\p{L}\\p{N}]+")
    private val SPACE_RE = Regex("\\s+")
}
