package me.timschneeberger.rootlessjamesdsp.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.globalfx.GlobalMode
import me.timschneeberger.rootlessjamesdsp.globalfx.GlobalPower
import me.timschneeberger.rootlessjamesdsp.receiver.PowerIntentPolicy.Decision
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.EngineUtils
import me.timschneeberger.rootlessjamesdsp.utils.EngineUtils.toggleEnginePower
import me.timschneeberger.rootlessjamesdsp.utils.notifications.ServiceNotificationHelper
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

/**
 * Lets automation apps (Tasker, Key Mapper, adb) switch processing on and
 * off. See [PowerIntentPolicy] for the actions and what each one does.
 */
class PowerStateReceiver : BroadcastReceiver(), KoinComponent {
    private val preferences: Preferences.App by inject()

    override fun onReceive(context: Context?, intent: Intent?) {
        intent ?: return
        context ?: return

        // The extras come from another app and can hold anything, including
        // classes this app cannot unpack. A broken bundle counts as a bad value.
        var hasExtra = false
        var value: Any? = null
        try {
            intent.extras?.let { extras ->
                hasExtra = extras.containsKey(EXTRA_ENABLED)
                @Suppress("DEPRECATION")
                value = extras.get(EXTRA_ENABLED)
            }
        } catch (ex: Exception) {
            Timber.w(ex, "Power broadcast with unreadable extras")
            hasExtra = true
            value = null
        }

        val state = PowerIntentPolicy.State(
            flavour = EngineUtils.flavour(),
            serviceRunning = BaseAudioProcessorService.activeServices > 0,
            rootPoweredOn = preferences.get<Boolean>(R.string.key_powered_on),
            globalMode = GlobalMode.isOn(context),
            overlayGranted = Settings.canDrawOverlays(context),
            enhancedProcessing = (context.applicationContext as? MainApplication)?.isEnhancedProcessing == true,
        )
        val now = SystemClock.elapsedRealtime()
        val decision = PowerIntentPolicy.decide(intent.action, hasExtra, value, state, now,
            lastHandledMs, startPendingUntilMs)
        Timber.i("Power broadcast ${intent.action} (value: $value): $decision")

        if (decision is Decision.Ignore) return
        lastHandledMs = now

        when (decision) {
            Decision.StopRootless -> GlobalPower.stopRootless(context)
            Decision.StartGlobal -> {
                // Refused starts leave their own "tap to turn it back on" notification
                GlobalPower.startIfGlobal(context)
                startPendingUntilMs = now + PowerIntentPolicy.START_GRACE_MS
            }
            Decision.LaunchLauncher -> {
                // No silent flag: someone pressing a button is usually there to
                // answer the consent prompt if capture needs one.
                try {
                    context.toggleEnginePower(true) { launch ->
                        context.startActivity(launch.addFlags(
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_NO_ANIMATION))
                    }
                    startPendingUntilMs = now + PowerIntentPolicy.START_GRACE_MS
                } catch (ex: Exception) {
                    Timber.w(ex, "Could not open the launcher from the background")
                    ServiceNotificationHelper.pushPermissionPromptNotification(context)
                }
            }
            Decision.NotifyPermission -> ServiceNotificationHelper.pushPermissionPromptNotification(context)
            is Decision.SetRootPower -> {
                preferences.set(R.string.key_powered_on, decision.on)
                // A foreground service start, which the battery optimization
                // exemption allows from here. An activity would be blocked.
                if (decision.startService)
                    RootAudioProcessorService.startServiceEnhanced(context)
            }
            is Decision.Ignore -> {}
        }
    }

    companion object {
        const val EXTRA_ENABLED = PowerIntentPolicy.EXTRA_ENABLED

        @Volatile private var lastHandledMs: Long? = null
        @Volatile private var startPendingUntilMs: Long? = null
    }
}
