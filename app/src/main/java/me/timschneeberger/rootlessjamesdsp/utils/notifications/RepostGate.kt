package me.timschneeberger.rootlessjamesdsp.utils.notifications

/**
 * Skips a notification post that would show exactly what is already up.
 *
 * Every post makes a binder call and has SystemUI inflate the notification
 * again, and the status notification is rebuilt on every change of the
 * session list, which comes in bursts. The same text a few times in a row is
 * the usual case.
 *
 * An identical post is let through once it is [refreshAfterMs] old, so a
 * notification that the system or the user got rid of comes back.
 */
internal class RepostGate(private val refreshAfterMs: Long = 60_000L) {
    data class Content(
        val title: String,
        val text: String,
        val recording: Boolean = false,
        val shizuku: Boolean = false,
        /**
         * Language tags the notification is built in. The action labels and
         * the subtext are not part of the content above, and title and text
         * can read the same in two languages when neither has them translated.
         */
        val locales: String = "",
    )

    private var last: Content? = null
    private var postedAtMs = 0L

    /** True when [content] should be posted now. Counts it as posted. */
    @Synchronized
    fun shouldPost(content: Content, nowMs: Long): Boolean {
        val age = nowMs - postedAtMs
        if (content == last && age in 0 until refreshAfterMs) return false
        last = content
        postedAtMs = nowMs
        return true
    }

    /** The notification was posted some other way or taken down; the next post goes through. */
    @Synchronized
    fun forget() {
        last = null
    }
}
