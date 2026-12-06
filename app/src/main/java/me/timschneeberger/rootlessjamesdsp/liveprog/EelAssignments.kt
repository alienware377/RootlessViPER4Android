package me.timschneeberger.rootlessjamesdsp.liveprog

import java.util.concurrent.ConcurrentHashMap

/**
 * Finds the plain `key = number;` assignment that a slider edits.
 *
 * The match has to start a name (so `wetgain = 1;` is not `gain`, and neither is `this.gain`),
 * and it must not sit in a comment or a string.
 */
internal object EelAssignments {
    private val patterns = ConcurrentHashMap<String, Regex>()

    private fun pattern(key: String) = patterns.getOrPut(key) {
        """(?<![\w.])${Regex.escape(key)}\s*=\s*(-?\d+\.?\d*)\s*;""".toRegex()
    }

    fun find(key: String, contents: String): MatchResult? =
        pattern(key).findAll(contents).firstOrNull { !isInCommentOrString(contents, it.range.first) }

    /** True when the character at [pos] is inside a // or block comment, or a "string". */
    internal fun isInCommentOrString(text: String, pos: Int): Boolean {
        var i = 0
        while (i < pos) {
            val c = text[i]
            val next = if (i + 1 < text.length) text[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    val eol = text.indexOf('\n', i)
                    if (eol < 0 || eol >= pos) return true
                    i = eol + 1
                }
                c == '/' && next == '*' -> {
                    val end = text.indexOf("*/", i + 2)
                    if (end < 0 || end + 2 > pos) return true
                    i = end + 2
                }
                c == '"' -> {
                    var j = i + 1
                    while (j < text.length && text[j] != '"' && text[j] != '\n') {
                        if (text[j] == '\\') j++
                        j++
                    }
                    if (j >= pos) return true
                    i = j + 1
                }
                else -> i++
            }
        }
        return false
    }
}
