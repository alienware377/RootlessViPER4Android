package me.timschneeberger.rootlessjamesdsp.recording

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object RecordingFileName {
    /** For example "ViPER4Android 2026-12-06 14-03-22.wav"; no colons, which some file systems refuse. */
    fun forTime(millis: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US)
        format.timeZone = zone
        return "ViPER4Android ${format.format(Date(millis))}.wav"
    }
}
