package me.timschneeberger.rootlessjamesdsp.utils

import android.content.Context
import android.content.Intent
import android.os.Build
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.EngineLauncherActivity
import me.timschneeberger.rootlessjamesdsp.globalfx.GlobalPower
import me.timschneeberger.rootlessjamesdsp.receiver.PowerIntentPolicy
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

object EngineUtils : KoinComponent {
    private val preferences: Preferences.App by inject()

    fun flavour(): PowerIntentPolicy.Flavour = when {
        isPlugin() -> PowerIntentPolicy.Flavour.PLUGIN
        isRootless() -> PowerIntentPolicy.Flavour.ROOTLESS
        else -> PowerIntentPolicy.Flavour.ROOTFUL
    }

    /**
     * Rootless: a processing service exists (capture or global mode).
     * Rooted and plugin: the engine's power switch.
     */
    fun isEnginePowered(): Boolean = PowerIntentPolicy.isOn(
        flavour(),
        BaseAudioProcessorService.activeServices > 0,
        preferences.get<Boolean>(R.string.key_powered_on),
    )

    private fun Context.launchService(activityStarter: (Intent) -> Unit) {
        Intent(this, EngineLauncherActivity::class.java)
            .apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
            .also(activityStarter)
    }

    fun Context.toggleEnginePower(isOn: Boolean, activityStarter: (Intent) -> Unit = { startActivity(it) }) {
        // Root/plugin
        if(!isRootless()) {
            if(isRoot() && BaseAudioProcessorService.activeServices <= 0) {
                launchService(activityStarter)
            }
            preferences.set(R.string.key_powered_on, isOn)
            return
        }

        sdkAbove(Build.VERSION_CODES.Q) {
            // Rootless
            if (!isOn)
                GlobalPower.stopRootless(this)
            else
                launchService(activityStarter)
        }
    }
}