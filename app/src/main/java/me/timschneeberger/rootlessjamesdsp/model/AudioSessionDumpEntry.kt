package me.timschneeberger.rootlessjamesdsp.model

/**
 * [flags] are the audio attribute flags, when the dump lists them (the audio policy dump does);
 * 0 otherwise.
 */
data class AudioSessionDumpEntry(
    val uid: Int,
    val packageName: String,
    val usage: String,
    val content: String,
    val flags: Int = 0
)
{
    override fun toString(): String {
        return "uid=$uid; package=$packageName; usage=$usage; content=$content; isUsageRecordable=${isUsageRecordable(usage)}"
    }

    fun isUsageRecordable(): Boolean
    {
        return isUsageRecordable(usage)
    }

    /** Whether the stream asked not to be captured by a media projection (AUDIO_FLAG_NO_MEDIA_PROJECTION). */
    fun isProjectionCaptureBlocked(): Boolean = (flags and FLAG_NO_MEDIA_PROJECTION) != 0

    /** Whether [other] names the same usage, written either way ("USAGE_MEDIA", "AUDIO_USAGE_MEDIA"). */
    fun hasSameUsage(other: AudioSessionDumpEntry): Boolean =
        normalizeUsage(usage) == normalizeUsage(other.usage)

    companion object
    {
        private const val USAGE_UNKNOWN = "USAGE_UNKNOWN"
        private const val USAGE_MEDIA = "USAGE_MEDIA"
        private const val USAGE_GAME = "USAGE_GAME"

        const val FLAG_NO_MEDIA_PROJECTION = 0x400

        fun isUsageRecordable(usage: String): Boolean
        {
            val u = usage.uppercase().trim()
            return u.contains(USAGE_UNKNOWN) || u.contains(USAGE_MEDIA) || u.contains(USAGE_GAME)
        }

        private fun normalizeUsage(usage: String) =
            usage.uppercase().trim().removePrefix("AUDIO_").removePrefix("USAGE_")
    }
}
