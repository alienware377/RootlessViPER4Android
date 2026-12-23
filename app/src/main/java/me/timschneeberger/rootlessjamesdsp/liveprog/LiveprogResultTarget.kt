package me.timschneeberger.rootlessjamesdsp.liveprog

import java.io.File

/**
 * Whether a Liveprog compile result belongs to a given script.
 *
 * Both engines name the script in a result by its file name. With four
 * cards, a result can come from a card that runs a different script than
 * the one on screen, and showing it there would mark the wrong file.
 */
object LiveprogResultTarget {
    /**
     * True when [fileId] names the script at [path]. A result that names no
     * script is shown everywhere, as before results carried a name.
     */
    fun concerns(fileId: String?, path: String?): Boolean {
        if (fileId.isNullOrBlank()) return true
        if (path.isNullOrBlank()) return false
        return File(path).name == fileId
    }
}
