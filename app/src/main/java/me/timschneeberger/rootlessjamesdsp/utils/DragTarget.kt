package me.timschneeberger.rootlessjamesdsp.utils

object DragTarget {
    /**
     * The first child that is [visible] and has [y] between its top and bottom
     * and that [eligible] accepts, or -1. [eligible] is the costly question,
     * so it is only asked about a child the finger is actually over.
     */
    inline fun indexUnder(
        y: Float,
        count: Int,
        top: (Int) -> Int,
        bottom: (Int) -> Int,
        visible: (Int) -> Boolean,
        eligible: (Int) -> Boolean
    ): Int {
        for (i in 0 until count) {
            if (!visible(i)) continue
            if (y < top(i) || y > bottom(i)) continue
            if (eligible(i)) return i
        }
        return -1
    }
}
