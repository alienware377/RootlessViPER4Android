package me.timschneeberger.rootlessjamesdsp.session.dump.provider

import android.content.Context
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.model.AudioSessionDumpEntry
import me.timschneeberger.rootlessjamesdsp.session.dump.data.AudioPolicyServiceDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.dump.utils.DumpUtils
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getPackageNameFromUid
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import timber.log.Timber
import java.util.Locale

class AudioPolicyServiceDumpProvider : ISessionDumpProvider {

    override fun dump(context: Context): ISessionInfoDump? {
        val dump = DumpUtils.dumpAll(context, TARGET_SERVICE)
        dump ?: return null

        return process(context, dump)
    }

    private fun process(context: Context, dump: String): ISessionInfoDump =
        parse(dump) { context.getPackageNameFromUid(it) }

    /** [packageOf] maps a uid to its package name, null when it has none. */
    internal fun parse(dump: String, packageOf: (Int) -> String?): AudioPolicyServiceDump {
        val sessions = hashMapOf<Int, AudioSessionDumpEntry>()

        // Each pattern is read through once; the newer one only when the first finds nothing.
        var matches = SESSION_REGEX.findAll(dump).toList()
        if (matches.isEmpty())
            matches = SESSION_REGEX_33.findAll(dump).toList()

        matches.forEach next@ {
            try {
                val sid = it.groups[1]?.value?.toInt()
                val uid = it.groups[2]?.value?.toInt()
                val content = it.groups[3]?.value ?: "CONTENT_TYPE_UNKNOWN"
                val usage = it.groups[4]?.value
                if(sid == null || uid == null || usage == null)
                {
                    Timber.e("Incomplete match at '${it.value}': uid=$uid; sid=$sid; content=$content; usage=$usage")
                    return@next
                }

                val source = it.groups[5]?.value
                if (isCaptureSource(source))
                {
                    // A recording client, listed in the same shape as the players. It is not a
                    // playback session, and an app that records and plays may use one id for both.
                    Timber.v("Skipped recording client $sid (uid $uid; source $source)")
                    return@next
                }
                val flags = it.groups[6]?.value?.toIntOrNull(16) ?: 0

                val pkg = packageOf(uid) ?: uid.toString()
                sessions[sid] = AudioSessionDumpEntry(uid, pkg, usage, content, flags)
                Timber.v("Found session id $sid (uid $uid; usage $usage; content $content; flags $flags; pkg $pkg)")

            } catch (ex: NumberFormatException) {
                Timber.e("Failed to parse match")
                Timber.e(ex)
            }
        }

        // Parse capture allow log
        val captureAllowLog = hashMapOf<String, Boolean>()
        CAPTURE_ALLOWED_REGEX.findAll(dump).forEach regexLoop@{ it2 ->
            val pkgName = it2.groups[2]?.value?.replace("shared:", "") ?: return@regexLoop
            val allowed = it2.groups[1]?.value?.trim()?.lowercase(Locale.ROOT) == "true"
            captureAllowLog[pkgName] = allowed
            if (!allowed && isRootless()) {
                Timber.v("Playback capture restricted by $pkgName")
            }
        }

        Timber.d("Dump processed")
        return AudioPolicyServiceDump(sessions, captureAllowLog)
    }

    override fun dumpString(context: Context): String {
        val dump = DumpUtils.dumpAll(context, TARGET_SERVICE)
        val sb = StringBuilder("=====> $TARGET_SERVICE raw dump\n")
        sb.append(dump)
        sb.append("\n\n")
        sb.append("=====> $TARGET_SERVICE processed dump\n")
        sb.append(process(context, dump ?: ""))

        return sb.toString()
    }

    companion object
    {
        const val TARGET_SERVICE = "media.audio_policy"

        // The source and flags that follow the usage, when listed: "Source: AUDIO_SOURCE_MIC Flags: 0x400"
        private const val SOURCE_AND_FLAGS = """(?:[ \t]*Source:[ \t]*(?!Flags)(\w*))?(?:[ \t]*Flags:[ \t]*0x([0-9a-fA-F]+))?"""
        // API 29+
        private val SESSION_REGEX = ("""Session Id:\s*(\d+)\s+UID:\s*(\d+)[\S\s]*?Attributes:[\S\s]*?Content type:\s*(\w+)\s*Usage:\s*(\w+)""" + SOURCE_AND_FLAGS).toRegex()
        // API 33+
        private val SESSION_REGEX_33 = ("""Session ID:\s*(\d+);\s*uid \s*(\d+);[\S\s]*?Attributes:[\S\s]*?Content type:\s*(\w+)\s*Usage:\s*(\w+)""" + SOURCE_AND_FLAGS).toRegex()

        // Sources only a recording client has. Players list DEFAULT, INVALID or nothing.
        private val CAPTURE_SOURCES = setOf(
            "MIC", "VOICE_UPLINK", "VOICE_DOWNLINK", "VOICE_CALL", "CAMCORDER", "VOICE_RECOGNITION",
            "VOICE_COMMUNICATION", "REMOTE_SUBMIX", "UNPROCESSED", "VOICE_PERFORMANCE",
            "ECHO_REFERENCE", "FM_TUNER", "HOTWORD", "ULTRASOUND"
        )

        internal fun isCaptureSource(source: String?): Boolean =
            source != null && source.uppercase().removePrefix("AUDIO_SOURCE_") in CAPTURE_SOURCES
        // General
        private val CAPTURE_ALLOWED_REGEX = """allowPlaybackCapture=(\S+)(?:\s*,).+packageName=(\S+)""".toRegex()
    }
}
