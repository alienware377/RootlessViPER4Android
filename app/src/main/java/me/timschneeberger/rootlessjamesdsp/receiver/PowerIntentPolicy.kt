package me.timschneeberger.rootlessjamesdsp.receiver

/**
 * What a power broadcast from another app (Tasker, Key Mapper, adb) should
 * do, kept free of Android calls so it can be unit tested.
 *
 * Two actions are understood:
 *  - [ACTION_SET_POWER_STATE] with the [EXTRA_ENABLED] extra, inherited from
 *    RootlessJamesDSP so old automations keep working.
 *  - [ACTION_TOGGLE_POWER], which flips whatever the state is right now.
 *
 * The receiver is open to every app, as it always was, because automation
 * apps cannot hold a permission of ours. To keep a misbehaving app from
 * hammering it, commands closer together than [MIN_INTERVAL_MS] are dropped,
 * and while a rootless start is still on its way (consent prompt, Shizuku)
 * further starts are dropped rather than opening a second launcher.
 */
object PowerIntentPolicy {
    const val ACTION_SET_POWER_STATE = "me.timschneeberger.rootlessjamesdsp.SET_POWER_STATE"
    const val ACTION_TOGGLE_POWER = "me.timschneeberger.rootlessjamesdsp.TOGGLE_POWER"
    const val EXTRA_ENABLED = "rootlessjamesdsp.enabled"

    /** Commands closer together than this are dropped. */
    const val MIN_INTERVAL_MS = 500L

    /** How long a rootless start counts as still on its way. */
    const val START_GRACE_MS = 5_000L

    enum class Flavour { ROOTLESS, ROOTFUL, PLUGIN }

    data class State(
        val flavour: Flavour,
        /** At least one processing service exists (capture or global mode). */
        val serviceRunning: Boolean,
        /** The engine's own power switch, which the rooted and plugin builds use. */
        val rootPoweredOn: Boolean,
        val globalMode: Boolean = false,
        /** "Display over other apps", which allows a start from the background. */
        val overlayGranted: Boolean = false,
        /** Rooted only: the service has to be started by hand in this mode. */
        val enhancedProcessing: Boolean = false,
    )

    enum class IgnoreReason {
        UnknownAction,
        /** SET_POWER_STATE without the extra. */
        MissingValue,
        /** The extra is there but does not read as on or off. */
        BadValue,
        TooSoon,
        StillStarting,
        AlreadyThere,
    }

    sealed interface Decision {
        data class Ignore(val reason: IgnoreReason) : Decision
        /** Stop capture or global mode (GlobalPower.stopRootless). */
        data object StopRootless : Decision
        /** Global mode: mark it wanted and start its service, no activity needed. */
        data object StartGlobal : Decision
        /** Open the invisible launcher, which picks the capture method. */
        data object LaunchLauncher : Decision
        /** A background start is not allowed: leave a tap-to-start notification. */
        data object NotifyPermission : Decision
        /** Rooted and plugin: flip the engine's power switch, and start the service if it needs it. */
        data class SetRootPower(val on: Boolean, val startService: Boolean) : Decision
    }

    /** Whether processing counts as on, the same meaning the Quick Settings tile uses. */
    fun isOn(flavour: Flavour, serviceRunning: Boolean, rootPoweredOn: Boolean): Boolean =
        if (flavour == Flavour.ROOTLESS) serviceRunning else rootPoweredOn

    fun isOn(state: State): Boolean = isOn(state.flavour, state.serviceRunning, state.rootPoweredOn)

    /**
     * Reads the extra leniently. Automation apps make it easy to send a
     * string or a number by mistake, and Android's own getBooleanExtra would
     * quietly read those as false.
     */
    fun parseEnabled(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is Int, is Long, is Short, is Byte -> when ((value as Number).toLong()) {
            1L -> true
            0L -> false
            else -> null
        }
        is String -> when (value.trim().lowercase()) {
            "true", "1", "on", "yes" -> true
            "false", "0", "off", "no" -> false
            else -> null
        }
        else -> null
    }

    /**
     * @param hasExtra whether the broadcast carries [EXTRA_ENABLED] at all
     * @param extra its value, of whatever type the sender used
     * @param nowMs a monotonic clock
     * @param lastHandledMs when the last command was acted on, or null
     * @param startPendingUntilMs until when the last rootless start counts as on its way, or null
     */
    fun decide(
        action: String?,
        hasExtra: Boolean,
        extra: Any?,
        state: State,
        nowMs: Long,
        lastHandledMs: Long? = null,
        startPendingUntilMs: Long? = null,
    ): Decision {
        val on = isOn(state)
        val wanted = when (action) {
            ACTION_SET_POWER_STATE -> {
                if (!hasExtra) return Decision.Ignore(IgnoreReason.MissingValue)
                parseEnabled(extra) ?: return Decision.Ignore(IgnoreReason.BadValue)
            }
            ACTION_TOGGLE_POWER -> !on
            else -> return Decision.Ignore(IgnoreReason.UnknownAction)
        }

        if (lastHandledMs != null && nowMs >= lastHandledMs && nowMs - lastHandledMs < MIN_INTERVAL_MS)
            return Decision.Ignore(IgnoreReason.TooSoon)

        return when (state.flavour) {
            Flavour.PLUGIN ->
                if (wanted == on) Decision.Ignore(IgnoreReason.AlreadyThere)
                else Decision.SetRootPower(wanted, startService = false)

            Flavour.ROOTFUL -> {
                // With enhanced processing nothing else starts the service, so
                // an ON while it is gone has to start it even if the switch
                // already says on.
                val start = wanted && state.enhancedProcessing && !state.serviceRunning
                if (wanted == on && !start) Decision.Ignore(IgnoreReason.AlreadyThere)
                else Decision.SetRootPower(wanted, start)
            }

            Flavour.ROOTLESS -> decideRootless(wanted, on, state, nowMs, startPendingUntilMs)
        }
    }

    private fun decideRootless(
        wanted: Boolean,
        on: Boolean,
        state: State,
        nowMs: Long,
        startPendingUntilMs: Long?,
    ): Decision {
        val starting = !on && startPendingUntilMs != null && nowMs < startPendingUntilMs
        if (!wanted) {
            // Global mode keeps a "wanted" flag that players and boot obey,
            // so OFF clears it even when the service is not up (or still
            // starting), and stopping a service that is not there is harmless.
            if (state.globalMode) return Decision.StopRootless
            if (starting) return Decision.Ignore(IgnoreReason.StillStarting)
            return if (on) Decision.StopRootless else Decision.Ignore(IgnoreReason.AlreadyThere)
        }
        if (on) return Decision.Ignore(IgnoreReason.AlreadyThere)
        if (starting) return Decision.Ignore(IgnoreReason.StillStarting)
        return when {
            state.globalMode -> Decision.StartGlobal
            state.overlayGranted -> Decision.LaunchLauncher
            else -> Decision.NotifyPermission
        }
    }
}
