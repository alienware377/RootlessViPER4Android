package me.timschneeberger.rootlessjamesdsp.receiver

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.getSystemService
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

/**
 * The "don't show again" action of the notice about an app that blocks
 * audio capture. Remembers the app, so it is not reported again, and takes
 * its notice down.
 */
class CaptureBlockedReceiver : BroadcastReceiver(), KoinComponent {
    private val preferences: Preferences.App by inject()

    override fun onReceive(context: Context?, intent: Intent?) {
        context ?: return
        if (intent?.action != ACTION_DISMISS) return
        val packageName = intent.getStringExtra(EXTRA_PACKAGE)?.takeIf { it.isNotBlank() } ?: return

        dismiss(context, preferences, packageName)
        context.getSystemService<NotificationManager>()
            ?.cancel(packageName, Notifications.ID_CAPTURE_BLOCKED)
        Timber.d("Capture block notice dismissed for $packageName")
    }

    companion object {
        const val ACTION_DISMISS = "me.timschneeberger.rootlessjamesdsp.action.CAPTURE_BLOCKED_DISMISS"
        const val EXTRA_PACKAGE = "package"

        /** The apps whose notice was turned off for good. Stored as an app setting, so backups carry it. */
        fun dismissed(context: Context, preferences: Preferences.App): Set<String> =
            preferences.preferences
                .getStringSet(context.getString(R.string.key_capture_blocked_dismissed), null)
                ?.toSet()
                .orEmpty()

        fun dismiss(context: Context, preferences: Preferences.App, packageName: String) {
            val key = context.getString(R.string.key_capture_blocked_dismissed)
            preferences.preferences.edit()
                .putStringSet(key, dismissed(context, preferences) + packageName)
                .apply()
        }

        /** Every app is reported again, as before any "don't show again". */
        fun clearDismissed(context: Context, preferences: Preferences.App) {
            preferences.preferences.edit()
                .remove(context.getString(R.string.key_capture_blocked_dismissed))
                .apply()
        }
    }
}
