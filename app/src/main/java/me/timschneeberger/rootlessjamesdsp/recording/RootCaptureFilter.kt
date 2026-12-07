package me.timschneeberger.rootlessjamesdsp.recording

import kotlin.math.max
import kotlin.math.min

/**
 * Which apps' sound a rooted recording takes, chosen the way the audio server's
 * effect chooses which apps it processes, so the file and the speaker agree.
 *
 * Android refuses a capture that both matches and excludes apps, so the answer
 * is one list or the other: [allowed] when only some apps are wanted, otherwise
 * [excluded] (possibly just this app).
 */
internal object RootCaptureFilter {
    class Filter(val allowed: List<Int>, val excluded: List<Int>)

    /**
     * [enhanced]: per app processing is on, which is the only mode that has an app
     * list at all (the other mode processes everything). [listed] is the list's
     * uids, an allow list when [allowlistMode] is set. [ownUid] is never captured:
     * this app plays nothing the effect would be applied to.
     */
    fun create(enhanced: Boolean, allowlistMode: Boolean, listed: List<Int>, ownUid: Int): Filter {
        if (!enhanced) return Filter(emptyList(), listOf(ownUid))
        if (allowlistMode) {
            // An empty list means "not set up yet", not "record nothing"
            val allowed = listed.filter { it != ownUid }.distinct()
            if (allowed.isNotEmpty()) return Filter(allowed, emptyList())
            return Filter(emptyList(), listOf(ownUid))
        }
        return Filter(emptyList(), (listed + ownUid).distinct())
    }
}

/** The rate a rooted recording runs at. */
internal object RootCaptureRate {
    const val MIN = 44100
    const val MAX = 48000

    /**
     * The audio server's output rate, within what the engine is built for. A
     * higher output rate (a USB DAC) is captured at 48 kHz, which Android
     * converts to; an unknown rate counts as 48 kHz.
     */
    fun pick(outputRate: Int?): Int {
        val rate = outputRate?.takeIf { it > 0 } ?: MAX
        return min(MAX, max(MIN, rate))
    }
}
