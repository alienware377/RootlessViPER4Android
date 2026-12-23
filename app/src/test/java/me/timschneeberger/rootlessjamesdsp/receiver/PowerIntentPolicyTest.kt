package me.timschneeberger.rootlessjamesdsp.receiver

import me.timschneeberger.rootlessjamesdsp.receiver.PowerIntentPolicy.ACTION_SET_POWER_STATE
import me.timschneeberger.rootlessjamesdsp.receiver.PowerIntentPolicy.ACTION_TOGGLE_POWER
import me.timschneeberger.rootlessjamesdsp.receiver.PowerIntentPolicy.Decision
import me.timschneeberger.rootlessjamesdsp.receiver.PowerIntentPolicy.Flavour
import me.timschneeberger.rootlessjamesdsp.receiver.PowerIntentPolicy.IgnoreReason
import me.timschneeberger.rootlessjamesdsp.receiver.PowerIntentPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerIntentPolicyTest {

    private val now = 100_000L

    private fun rootless(running: Boolean = false, global: Boolean = false, overlay: Boolean = true) =
        State(Flavour.ROOTLESS, serviceRunning = running, rootPoweredOn = false,
            globalMode = global, overlayGranted = overlay)

    private fun rootful(poweredOn: Boolean = false, running: Boolean = true, enhanced: Boolean = false) =
        State(Flavour.ROOTFUL, serviceRunning = running, rootPoweredOn = poweredOn,
            enhancedProcessing = enhanced)

    private fun set(value: Any?, state: State, last: Long? = null, pending: Long? = null) =
        PowerIntentPolicy.decide(ACTION_SET_POWER_STATE, true, value, state, now, last, pending)

    private fun toggle(state: State, last: Long? = null, pending: Long? = null) =
        PowerIntentPolicy.decide(ACTION_TOGGLE_POWER, false, null, state, now, last, pending)

    private fun ignored(reason: IgnoreReason) = Decision.Ignore(reason)

    @Test
    fun `the extra reads booleans, numbers and words`() {
        assertEquals(true, PowerIntentPolicy.parseEnabled(true))
        assertEquals(false, PowerIntentPolicy.parseEnabled(false))
        assertEquals(true, PowerIntentPolicy.parseEnabled(1))
        assertEquals(false, PowerIntentPolicy.parseEnabled(0L))
        for (word in listOf("true", "TRUE", " on ", "1", "yes"))
            assertEquals(word, true, PowerIntentPolicy.parseEnabled(word))
        for (word in listOf("false", "Off", "0", "no"))
            assertEquals(word, false, PowerIntentPolicy.parseEnabled(word))
    }

    @Test
    fun `anything else in the extra is not a value`() {
        assertNull(PowerIntentPolicy.parseEnabled(null))
        assertNull(PowerIntentPolicy.parseEnabled(2))
        assertNull(PowerIntentPolicy.parseEnabled(-1))
        assertNull(PowerIntentPolicy.parseEnabled(1.0f))
        assertNull(PowerIntentPolicy.parseEnabled(""))
        assertNull(PowerIntentPolicy.parseEnabled("maybe"))
        assertNull(PowerIntentPolicy.parseEnabled(listOf(true)))
    }

    @Test
    fun `unknown actions do nothing`() {
        assertEquals(ignored(IgnoreReason.UnknownAction),
            PowerIntentPolicy.decide(null, true, true, rootless(), now))
        assertEquals(ignored(IgnoreReason.UnknownAction),
            PowerIntentPolicy.decide("com.example.SOMETHING", true, true, rootless(), now))
    }

    @Test
    fun `set without the extra does nothing instead of switching off`() {
        val d = PowerIntentPolicy.decide(ACTION_SET_POWER_STATE, false, null, rootless(running = true), now)
        assertEquals(ignored(IgnoreReason.MissingValue), d)
        assertEquals(ignored(IgnoreReason.MissingValue),
            PowerIntentPolicy.decide(ACTION_SET_POWER_STATE, false, null, rootful(poweredOn = true), now))
    }

    @Test
    fun `set with a value that cannot be read does nothing`() {
        assertEquals(ignored(IgnoreReason.BadValue), set("maybe", rootless(running = true)))
        assertEquals(ignored(IgnoreReason.BadValue), set(null, rootful(poweredOn = true)))
    }

    @Test
    fun `a string extra works the same as a boolean`() {
        assertEquals(Decision.StopRootless, set("false", rootless(running = true)))
        assertEquals(Decision.LaunchLauncher, set("true", rootless()))
    }

    @Test
    fun `rootless set on and off`() {
        assertEquals(Decision.LaunchLauncher, set(true, rootless()))
        assertEquals(Decision.StopRootless, set(false, rootless(running = true)))
    }

    @Test
    fun `rootless already in the wanted state does nothing`() {
        assertEquals(ignored(IgnoreReason.AlreadyThere), set(true, rootless(running = true)))
        // Nothing to stop, so no stop request that would start a service just to end it
        assertEquals(ignored(IgnoreReason.AlreadyThere), set(false, rootless()))
    }

    @Test
    fun `toggle flips the rootless state both ways`() {
        assertEquals(Decision.LaunchLauncher, toggle(rootless()))
        assertEquals(Decision.StopRootless, toggle(rootless(running = true)))
    }

    @Test
    fun `toggle ignores the extra`() {
        val d = PowerIntentPolicy.decide(ACTION_TOGGLE_POWER, true, true, rootless(running = true), now)
        assertEquals(Decision.StopRootless, d)
    }

    @Test
    fun `rootless without the overlay permission leaves a notification`() {
        assertEquals(Decision.NotifyPermission, set(true, rootless(overlay = false)))
        assertEquals(Decision.NotifyPermission, toggle(rootless(overlay = false)))
        // Stopping needs no permission
        assertEquals(Decision.StopRootless, toggle(rootless(running = true, overlay = false)))
    }

    @Test
    fun `global mode starts its service whatever the overlay state`() {
        assertEquals(Decision.StartGlobal, set(true, rootless(global = true, overlay = false)))
        assertEquals(Decision.StartGlobal, toggle(rootless(global = true, overlay = true)))
    }

    @Test
    fun `global mode off always clears it, even with the service gone`() {
        assertEquals(Decision.StopRootless, set(false, rootless(global = true)))
        assertEquals(Decision.StopRootless, set(false, rootless(global = true, running = true)))
        assertEquals(Decision.StopRootless, toggle(rootless(global = true, running = true)))
        // Even while a start is on its way, so it can be called off
        assertEquals(Decision.StopRootless, set(false, rootless(global = true), pending = now + 1000))
    }

    @Test
    fun `global mode already on does nothing`() {
        assertEquals(ignored(IgnoreReason.AlreadyThere), set(true, rootless(global = true, running = true)))
    }

    @Test
    fun `commands too close together are dropped`() {
        val last = now - PowerIntentPolicy.MIN_INTERVAL_MS + 1
        assertEquals(ignored(IgnoreReason.TooSoon), toggle(rootless(), last = last))
        assertEquals(ignored(IgnoreReason.TooSoon), set(true, rootful(), last = last))
        assertEquals(Decision.LaunchLauncher, toggle(rootless(), last = now - PowerIntentPolicy.MIN_INTERVAL_MS))
    }

    @Test
    fun `a clock that went backwards does not block commands`() {
        assertEquals(Decision.LaunchLauncher, toggle(rootless(), last = now + 10_000))
    }

    @Test
    fun `a second start while the first is on its way is dropped`() {
        val pending = now + 1000
        assertEquals(ignored(IgnoreReason.StillStarting), toggle(rootless(), pending = pending))
        assertEquals(ignored(IgnoreReason.StillStarting), set(true, rootless(), pending = pending))
        assertEquals(ignored(IgnoreReason.StillStarting), set(false, rootless(), pending = pending))
        assertEquals(ignored(IgnoreReason.StillStarting), toggle(rootless(global = true), pending = pending))
        // Once the grace time is over it is tried again
        assertEquals(Decision.LaunchLauncher, toggle(rootless(), pending = now))
    }

    @Test
    fun `once the start has worked, toggle switches off again`() {
        assertEquals(Decision.StopRootless, toggle(rootless(running = true), pending = now + 1000))
    }

    @Test
    fun `rooted flips the power switch`() {
        assertEquals(Decision.SetRootPower(on = true, startService = false), set(true, rootful()))
        assertEquals(Decision.SetRootPower(on = false, startService = false), set(false, rootful(poweredOn = true)))
        assertEquals(Decision.SetRootPower(on = true, startService = false), toggle(rootful()))
        assertEquals(Decision.SetRootPower(on = false, startService = false), toggle(rootful(poweredOn = true)))
        assertEquals(ignored(IgnoreReason.AlreadyThere), set(true, rootful(poweredOn = true)))
        assertEquals(ignored(IgnoreReason.AlreadyThere), set(false, rootful()))
    }

    @Test
    fun `rooted enhanced processing starts the service when it is gone`() {
        assertEquals(Decision.SetRootPower(on = true, startService = true),
            set(true, rootful(running = false, enhanced = true)))
        // The switch already says on, but nothing is running
        assertEquals(Decision.SetRootPower(on = true, startService = true),
            set(true, rootful(poweredOn = true, running = false, enhanced = true)))
        // Running already, or switching off: no start
        assertEquals(Decision.SetRootPower(on = true, startService = false),
            set(true, rootful(running = true, enhanced = true)))
        assertEquals(Decision.SetRootPower(on = false, startService = false),
            set(false, rootful(poweredOn = true, running = false, enhanced = true)))
        // Without enhanced processing players start the service themselves
        assertEquals(Decision.SetRootPower(on = true, startService = false),
            set(true, rootful(running = false, enhanced = false)))
    }

    @Test
    fun `rooted never opens the launcher or a notification`() {
        val states = listOf(
            rootful(), rootful(poweredOn = true), rootful(running = false, enhanced = true),
            rootful(poweredOn = true, running = false, enhanced = true),
        )
        for (s in states) for (d in listOf(set(true, s), set(false, s), toggle(s)))
            assertTrue("$s -> $d", d is Decision.SetRootPower || d is Decision.Ignore)
    }

    @Test
    fun `rooted ignores the rootless start guard`() {
        assertEquals(Decision.SetRootPower(on = true, startService = false),
            toggle(rootful(), pending = now + 1000))
    }

    @Test
    fun `plugin only flips the switch`() {
        val off = State(Flavour.PLUGIN, serviceRunning = false, rootPoweredOn = false, enhancedProcessing = true)
        val on = off.copy(rootPoweredOn = true)
        assertEquals(Decision.SetRootPower(on = true, startService = false), set(true, off))
        assertEquals(Decision.SetRootPower(on = false, startService = false), toggle(on))
        assertEquals(ignored(IgnoreReason.AlreadyThere), set(true, on))
    }

    @Test
    fun `on means what the tile shows`() {
        assertTrue(PowerIntentPolicy.isOn(Flavour.ROOTLESS, serviceRunning = true, rootPoweredOn = false))
        assertFalse(PowerIntentPolicy.isOn(Flavour.ROOTLESS, serviceRunning = false, rootPoweredOn = true))
        assertTrue(PowerIntentPolicy.isOn(Flavour.ROOTFUL, serviceRunning = false, rootPoweredOn = true))
        assertFalse(PowerIntentPolicy.isOn(Flavour.ROOTFUL, serviceRunning = true, rootPoweredOn = false))
        assertTrue(PowerIntentPolicy.isOn(Flavour.PLUGIN, serviceRunning = false, rootPoweredOn = true))
    }
}
