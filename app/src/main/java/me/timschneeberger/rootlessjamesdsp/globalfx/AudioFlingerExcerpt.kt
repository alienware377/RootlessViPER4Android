package me.timschneeberger.rootlessjamesdsp.globalfx

import java.util.Locale

/**
 * The parts of AudioFlinger's dump the check screen shows: every
 * DynamicsProcessing entry with the lines around it (which chain holds it,
 * its state, and the client table that says which process has control), the
 * effect chains of the sessions global mode cares about, the track lines of
 * those sessions, and one line each from the output threads' headers, so it
 * is clear which output a player went to and what kind of output it is.
 *
 * Phones name the effect differently: the older effect HAL lists it as
 * "Dynamics Processing", the AIDL one as "DynamicsProcessing". So it is found
 * by its type id and implementation id as well as by its name without spaces.
 *
 * Many dumps start with the effect libraries the audio server loaded, and
 * DynamicsProcessing is always among them. That list says nothing about
 * whether an effect was made, so matches only count from the first thread on,
 * where the effect chains are.
 *
 * Pure, so it can be tested.
 */
object AudioFlingerExcerpt {
    /** Android's type id for DynamicsProcessing, the same on every phone. */
    const val DP_TYPE_UUID = "7261676f-6d75-7369-6364-28e2fd3ac39e"

    data class Result(val text: String, val effectListed: Boolean)

    private val chainHeader = Regex("""(\d+)\s+effects?\s+for\s+session\s+(\d+)""", RegexOption.IGNORE_CASE)

    // One line each from an output thread's header. No lines around them:
    // a thread's section runs for a hundred lines or more.
    private val threadHeaderMarks = listOf(
        "output thread", "thread name:", "standby:", "output device", "audiostreamout", "tracks of which",
    )

    fun build(
        lines: List<String>,
        implUuid: String?,
        sessions: Set<Int>,
        typeUuid: String = DP_TYPE_UUID,
        before: Int = 6,
        after: Int = 14,
    ): Result {
        val impl = implUuid?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        val type = typeUuid.lowercase(Locale.ROOT)
        val targets = sessions.filter { it > 0 }.map { it.toString() }.toSet()
        val keep = sortedSetOf<Int>()
        var listed = false
        var inOutputThread = false
        var inThreads = false
        var lastTrackHeader = -1

        fun window(i: Int) {
            for (k in (i - before).coerceAtLeast(0)..(i + after).coerceAtMost(lines.size - 1)) keep.add(k)
        }

        lines.forEachIndexed { i, line ->
            val lower = line.lowercase(Locale.ROOT)
            if (lower.contains("input thread")) { inOutputThread = false; inThreads = true }
            else if (lower.contains("output thread")) { inOutputThread = true; inThreads = true }
            if (!inThreads) return@forEachIndexed

            if (isDynamicsProcessing(lower, type, impl)) {
                listed = true
                window(i)
                return@forEachIndexed
            }

            val chain = chainHeader.find(line)
            if (chain != null) {
                val sid = chain.groupValues[2].toIntOrNull()
                if (sid == 0 || sid.toString() in targets) window(i)
                return@forEachIndexed
            }

            val tokens = line.trim().split(Regex("""\s+"""))
            if ("Session" in tokens && tokens.any { it.startsWith("Client") }) {
                lastTrackHeader = i
                return@forEachIndexed
            }
            if (targets.isNotEmpty() && tokens.any { it in targets }) {
                keep.add(i)
                if (lastTrackHeader >= 0) keep.add(lastTrackHeader)
                return@forEachIndexed
            }

            if (inOutputThread && threadHeaderMarks.any { lower.contains(it) }) keep.add(i)
        }

        val out = StringBuilder()
        var last = -2
        for (k in keep) {
            if (k != last + 1) out.appendLine("  ...")
            out.appendLine("  " + lines[k].trimEnd())
            last = k
        }
        return Result(out.toString(), listed)
    }

    private fun isDynamicsProcessing(lower: String, type: String, impl: String?): Boolean =
        lower.contains(type) ||
            (impl != null && lower.contains(impl)) ||
            lower.filterNot { it.isWhitespace() }.contains("dynamicsprocessing")
}
