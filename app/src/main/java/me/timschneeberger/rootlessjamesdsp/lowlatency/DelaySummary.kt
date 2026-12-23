package me.timschneeberger.rootlessjamesdsp.lowlatency

import me.timschneeberger.rootlessjamesdsp.R
import kotlin.math.roundToInt

/** The text of the measured delay line on the audio format screen. */
object DelaySummary {
    fun interface Strings {
        fun get(id: Int, vararg args: Any): String
    }

    /**
     * The figures as shown, in whole milliseconds. The output side is split
     * into the cushion and the rest (track, mixer and driver) when there is a
     * cushion, and the shown parts always add up to the shown total.
     */
    class Parts(
        val captureMs: Int?,
        val outputMs: Int,
        val cushionMs: Int?,
    ) {
        val pathMs: Int? get() = cushionMs?.let { outputMs - it }
        val totalMs: Int? get() = captureMs?.let { it + outputMs }
    }

    /** Null while the output side has not been measured. */
    fun parts(report: LatencyReport.Snapshot): Parts? {
        val outputMs = report.outputMs?.roundToInt() ?: return null
        val cushionMs = if (report.lowLatency && report.cushionFrames > 0 && report.sampleRate > 0)
            (report.cushionFrames * 1000.0 / report.sampleRate).roundToInt().coerceAtMost(outputMs)
        else null
        return Parts(report.captureMs?.roundToInt(), outputMs, cushionMs)
    }

    fun text(report: LatencyReport.Snapshot?, strings: Strings): String {
        val parts = report?.let { parts(it) } ?: return strings.get(R.string.audio_format_delay_idle)
        val total = parts.totalMs
        val cushion = parts.cushionMs
        val delay = when {
            total != null && cushion != null -> strings.get(
                R.string.audio_format_delay_total_split, total, parts.captureMs!!, cushion, parts.pathMs!!)
            total != null -> strings.get(
                R.string.audio_format_delay_total, total, parts.captureMs!!, parts.outputMs)
            cushion != null -> strings.get(
                R.string.audio_format_delay_output_only_split, parts.outputMs, cushion, parts.pathMs!!)
            else -> strings.get(R.string.audio_format_delay_output_only, parts.outputMs)
        }
        // The fast path is only asked for in low latency mode, so only then is a refusal news.
        val fastPath = when {
            !report.lowLatency -> null
            report.fastTrack -> strings.get(R.string.audio_format_delay_fast_path_yes)
            else -> strings.get(R.string.audio_format_delay_fast_path_no)
        }
        val buffer = strings.get(R.string.audio_format_delay_buffer, report.outputBufferFrames, report.dropouts)
        return listOfNotNull(delay, fastPath, buffer).joinToString(" ")
    }
}
