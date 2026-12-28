package me.timschneeberger.rootlessjamesdsp.utils.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.graphics.drawable.IconCompat
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.AppCompatibilityActivity
import me.timschneeberger.rootlessjamesdsp.activity.EngineLauncherActivity
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.activity.SettingsActivity
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.receiver.CaptureBlockedReceiver
import me.timschneeberger.rootlessjamesdsp.recording.RecordingState
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.session.rootless.CaptureBlockNotice
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppName
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppNameFromUid
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber


object ServiceNotificationHelper: KoinComponent {
    private val preferences: Preferences.App by inject()

    // What the status notification shows right now, to skip posts that change nothing
    private val statusGate = RepostGate()

    fun pushPermissionPromptNotification(context: Context) {
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STARTUP)
            .setContentTitle(context.getString(R.string.notification_request_permission_title))
            .setContentText(context.getString(R.string.notification_request_permission))
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, EngineLauncherActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_STARTUP, it)
            }
    }

    /**
     * [blocked] are playing apps that block audio capture; they are left out
     * of the "Active apps" line. The text names those of them in [named].
     */
    fun pushServiceNotification(
        context: Context,
        sessions: Array<IEffectSession>,
        blocked: List<CaptureBlockNotice.App> = emptyList(),
        named: List<CaptureBlockNotice.App> = blocked
    ) {
        postStatus(context, statusContent(context, sessions, blocked, named))
    }

    fun pushServiceNotificationLegacy(context: Context) {
        postStatus(context, legacyContent(context))
    }

    private fun postStatus(context: Context, content: RepostGate.Content) {
        if (!statusGate.shouldPost(content, SystemClock.elapsedRealtime())) return
        context.getSystemService<NotificationManager>()
            ?.notify(Notifications.ID_SERVICE_STATUS, buildServiceNotification(context, content.title, content.text))
    }

    private fun legacyContent(context: Context) = RepostGate.Content(
        context.getString(
            if(preferences.get<Boolean>(R.string.key_powered_on)) R.string.notification_processing_title
            else R.string.notification_processing_disabled_title
        ),
        context.getString(R.string.notification_processing_legacy),
        locales = context.resources.configuration.locales.toLanguageTags(),
    )

    /** For startForeground and the like: what this builds is shown, so the next push is not skipped as a repeat. */
    fun createServiceNotificationLegacy(context: Context): Notification {
        statusGate.forget()
        val content = legacyContent(context)
        return buildServiceNotification(context, content.title, content.text)
    }

    /** For startForeground and the like: what this builds is shown, so the next push is not skipped as a repeat. */
    fun createServiceNotification(context: Context, sessions: Array<IEffectSession>): Notification {
        statusGate.forget()
        val content = statusContent(context, sessions)
        return buildServiceNotification(context, content.title, content.text)
    }

    private fun statusContent(
        context: Context,
        allSessions: Array<IEffectSession>,
        blocked: List<CaptureBlockNotice.App> = emptyList(),
        named: List<CaptureBlockNotice.App> = blocked
    ): RepostGate.Content {
        // An app that blocks capture is not processed, even when it is taken
        // in because unsupported apps are not excluded; it gets its own line.
        val sessions = allSessions.filterNot {
            CaptureBlockNotice.isBlockedSession(it.uid, it.packageName, blocked)
        }

        // A player can hold several audio sessions at once, so each app is
        // named only once.
        val apps = sessions.map {
            // Rootless uses UIDs primarily internally, while Root has a guaranteed package name
            if(isRootless()) {
                context.getAppNameFromUid(it.uid)
                    ?: it.packageName
            }
            else {
                context.getAppName(it.packageName)
                    ?: context.getAppNameFromUid(it.uid)
                    ?: it.packageName as CharSequence
            }
        }.map { it.toString() }.distinct().joinToString(", ")

        // Rootless: if service active it is always processing audio
        val enabled = isRootless() || preferences.get<Boolean>(R.string.key_powered_on)

        // Without other apps the block is the reason for the idle state, so it
        // replaces that line; with them it goes on a line of its own.
        val blockedLine = named.takeIf { it.isNotEmpty() }?.let { list ->
            val names = list.map { context.getAppName(it.packageName)?.toString() ?: it.packageName }.distinct()
            context.resources.getQuantityString(
                R.plurals.notification_capture_blocked,
                names.size,
                names.joinToString(", ")
            )
        }

        return RepostGate.Content(
            title = context.getString(
                when {
                    isRootless() && RecordingState.isActive -> R.string.notification_recording_title
                    enabled -> R.string.notification_processing_title
                    else -> R.string.notification_processing_disabled_title
                }
            ),
            text = when {
                sessions.isNotEmpty() && blockedLine != null ->
                    context.getString(R.string.notification_processing, apps) + "\n" + blockedLine
                sessions.isNotEmpty() -> context.getString(R.string.notification_processing, apps)
                blockedLine != null -> blockedLine
                else -> context.getString(R.string.notification_idle)
            },
            recording = isRootless() && RecordingState.isActive,
            shizuku = isRootless() && SdkCheck.isQ && RootlessAudioProcessorService.shizukuCaptureActive,
            locales = context.resources.configuration.locales.toLanguageTags(),
        )
    }

    private fun buildServiceNotification(
        context: Context,
        title: String,
        message: String
    ) = NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STATUS)
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setContentTitle(title)
        .setContentText(message)
        .apply {
            // A second line only shows when the notification is expanded
            if (message.contains('\n'))
                setStyle(NotificationCompat.BigTextStyle().bigText(message))
        }
        .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
        .setContentIntent(
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_CLEAR_TASK
                                or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                or Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .setOngoing(true)
        .apply {
            if(isRootless()) {
                if (RecordingState.isActive)
                    addAction(createStopRecordingAction(context))
                addAction(createStopAction(context))
            }
            if(isRootless() && SdkCheck.isQ && RootlessAudioProcessorService.shizukuCaptureActive)
                setSubText(context.getString(R.string.capture_shizuku_notification_subtext))
        }
        .build()

    /**
     * Shizuku capture stopped while it was running, or could not start with
     * nobody there to see it. Tapping goes through the launcher, which tries
     * Shizuku again and falls back to screen capture if allowed.
     */
    fun pushShizukuCaptureLostNotification(context: Context, reason: String) =
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_SESSION_LOSS)
            .setContentTitle(context.getString(R.string.capture_shizuku_lost_title))
            .setContentText(context.getString(R.string.capture_shizuku_lost_text, reason))
            .setStyle(NotificationCompat.BigTextStyle()
                .bigText(context.getString(R.string.capture_shizuku_lost_text, reason)))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    Notifications.ID_SHIZUKU_CAPTURE_LOST,
                    Intent(context, EngineLauncherActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SHIZUKU_CAPTURE_LOST, it)
            }

    /**
     * Tells once that [packageName] is playing but blocks audio capture, so
     * screen capture cannot process it. [hint] says what to tell about
     * Capture with Shizuku, which can; [muted] that the app is taken in
     * anyway and so not heard at all. Low importance: no sound, and it never
     * stops processing.
     */
    fun pushCaptureBlockedNotification(
        context: Context,
        packageName: String,
        hint: CaptureBlockNotice.ShizukuHint,
        muted: Boolean
    ) {
        val name = context.getAppName(packageName)?.toString() ?: packageName
        val text = CaptureBlockNotice.messageParts(hint, muted)
            .mapIndexed { i, id -> if (i == 0) context.getString(id, name) else context.getString(id) }
            .joinToString(" ")
        val opensSettings = CaptureBlockNotice.opensSettings(hint, muted)
        // Each app has its own notice, so the request codes must differ as well
        val requestCode = packageName.hashCode()
        val dismiss = PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, CaptureBlockedReceiver::class.java).apply {
                action = CaptureBlockedReceiver.ACTION_DISMISS
                putExtra(CaptureBlockedReceiver.EXTRA_PACKAGE, packageName)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, if (opensSettings) SettingsActivity::class.java else MainActivity::class.java).apply {
                addFlags(CaptureBlockNotice.openFlags(opensSettings))
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_CAPTURE_BLOCKED)
            .setContentTitle(context.getString(R.string.capture_blocked_title, name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(
                NotificationCompat.Action(
                    IconCompat.createWithResource(context, R.drawable.ic_close_24dp),
                    context.getString(R.string.action_capture_blocked_dismiss),
                    dismiss
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(packageName, Notifications.ID_CAPTURE_BLOCKED, it)
            }
    }

    /** The packages whose notice about blocking audio capture is still showing. */
    fun showingCaptureBlockedNotices(context: Context): Set<String> {
        val manager = context.getSystemService<NotificationManager>() ?: return emptySet()
        return try {
            manager.activeNotifications
                .filter { it.id == Notifications.ID_CAPTURE_BLOCKED }
                .mapNotNull { it.tag }
                .toSet()
        }
        catch (ex: Exception) {
            Timber.w(ex, "Could not list the posted notifications")
            emptySet()
        }
    }

    /** Takes down every notice about an app that blocks audio capture. */
    fun cancelCaptureBlockedNotifications(context: Context) {
        val manager = context.getSystemService<NotificationManager>() ?: return
        try {
            manager.activeNotifications
                .filter { it.id == Notifications.ID_CAPTURE_BLOCKED }
                .forEach { manager.cancel(it.tag, it.id) }
        }
        catch (ex: Exception) {
            Timber.w(ex, "Could not list the posted notifications")
        }
    }

    fun pushSessionLossNotification(context: Context, mediaProjectionStartIntent: Intent?) =
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_SESSION_LOSS)
            .setContentTitle(context.getString(R.string.session_control_loss_notification_title))
            .setContentText(context.getString(R.string.session_control_loss_notification))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .addAction(createRetryAction(context, mediaProjectionStartIntent))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK
                                or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                or Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_SESSION_LOSS, it)
            }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun pushAppIssueNotification(context: Context, projectionIntent: Intent?, appUid: Int) {
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_APP_COMPAT)
            .setContentTitle(context.getString(R.string.session_app_compat_notification_title))
            .setContentText(context.getString(R.string.session_app_compat_notification))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .addAction(createAppTroubleshootAction(context, projectionIntent, appUid))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    createAppTroubleshootIntent(context, projectionIntent, appUid, false),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_APPCOMPAT, it)
            }
    }

    private fun createAction(
        context: Context,
        @StringRes textRes: Int,
        @DrawableRes iconRes: Int,
        intent: Intent
    ): NotificationCompat.Action {
        return NotificationCompat.Action(
            IconCompat.createWithResource(context, iconRes),
            context.getString(textRes),
            PendingIntent.getService(
                context,
                0,
                intent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
        )
    }

    private fun createStopAction(context: Context) =
        createAction(
            context,
            R.string.action_stop,
            R.drawable.ic_close_24dp,
            if (SdkCheck.isQ && isRootless()) {
                with(Intent(context, RootlessAudioProcessorService::class.java)) {
                    action = RootlessAudioProcessorService.ACTION_STOP
                    this
                }
            }
            else throw IllegalStateException()
        )

    private fun createStopRecordingAction(context: Context) =
        createAction(
            context,
            R.string.action_stop_recording,
            R.drawable.ic_close_24dp,
            Intent(context, RootlessAudioProcessorService::class.java).apply {
                action = RecordingState.ACTION_NOTIFICATION_STOP
            }
        )

    private fun createRetryAction(context: Context, mediaProjectionStartIntent: Intent?) =
        mediaProjectionStartIntent?.let {
            createAction(
                context,
                R.string.action_retry,
                R.drawable.ic_baseline_refresh_24dp,
                it
            )
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createAppTroubleshootAction(context: Context, projectionIntent: Intent?, uid: Int) =
        projectionIntent?.let {
            createAction(
                context,
                R.string.action_fix,
                R.drawable.ic_twotone_chevron_right_24dp,
                createAppTroubleshootIntent(context, it, uid, directLaunch = false)
            )
        }


    @RequiresApi(Build.VERSION_CODES.Q)
    fun createAppTroubleshootIntent(
        ctx: Context,
        mediaProjectionData: Intent?,
        appUid: Int,
        directLaunch: Boolean
    ): Intent {
        return Intent(ctx, AppCompatibilityActivity::class.java).apply {
            action = RootlessAudioProcessorService.ACTION_START
            putExtra(RootlessAudioProcessorService.EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
            putExtra(RootlessAudioProcessorService.EXTRA_APP_UID, appUid)
            putExtra(RootlessAudioProcessorService.EXTRA_APP_COMPAT_INTERNAL_CALL, directLaunch)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK
                    or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }


    fun createStopIntent(ctx: Context) =
        if (SdkCheck.isQ && isRootless()) {
            with(Intent(ctx, RootlessAudioProcessorService::class.java)) {
                action = RootlessAudioProcessorService.ACTION_STOP
                this
            }
        }
        else throw IllegalStateException()

    fun createStartIntent(ctx: Context, mediaProjectionData: Intent? = null) =
        if (SdkCheck.isQ && isRootless()) {
            with(Intent(ctx, RootlessAudioProcessorService::class.java)) {
                action = RootlessAudioProcessorService.ACTION_START
                putExtra(RootlessAudioProcessorService.EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
                this
            }
        }
        else throw IllegalStateException()
}