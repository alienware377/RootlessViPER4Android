package me.timschneeberger.rootlessjamesdsp.interop

import me.timschneeberger.rootlessjamesdsp.interop.JamesDspRemoteEngine.PluginState
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which cards grey out for the root module that is installed. */
class OutdatedEngineCardUiTest {
    private val extraLiveprog = listOf(Constants.PREF_LIVEPROG2, Constants.PREF_LIVEPROG3, Constants.PREF_LIVEPROG4)

    @Test
    fun `Liveprog cards 2 to 4 grey out on a v9 module, which counts as available`() {
        for (ns in extraLiveprog) {
            assertTrue(ns, OutdatedEngineCardUi.isTooOld(ns, PluginState.Available, 9))
            assertTrue(ns, OutdatedEngineCardUi.isTooOld(ns, PluginState.Available, 8))
            assertTrue(ns, OutdatedEngineCardUi.isTooOld(ns, PluginState.Outdated, 7))
        }
    }

    @Test
    fun `Liveprog cards 2 to 4 stay usable on a v10 module`() {
        for (ns in extraLiveprog) {
            assertFalse(ns, OutdatedEngineCardUi.isTooOld(ns, PluginState.Available, 10))
            assertFalse(ns, OutdatedEngineCardUi.isTooOld(ns, PluginState.Available, 11))
        }
    }

    @Test
    fun `the first Liveprog card works on every module`() {
        assertFalse(OutdatedEngineCardUi.isTooOld(Constants.PREF_LIVEPROG, PluginState.Available, 8))
        assertFalse(OutdatedEngineCardUi.isTooOld(Constants.PREF_LIVEPROG, PluginState.Outdated, 1))
    }

    @Test
    fun `cards from before v10 behave as before`() {
        // An available module is at least the required version, so these never grey out on it.
        for (ns in listOf(Constants.PREF_SMOOTH_VOLUME, Constants.PREF_LUFS, Constants.PREF_SHAPER)) {
            assertFalse(ns, OutdatedEngineCardUi.isTooOld(ns, PluginState.Available, EngineName.REQUIRED_VERSION))
            assertTrue(ns, OutdatedEngineCardUi.isTooOld(ns, PluginState.Outdated, 4))
        }
    }

    @Test
    fun `only this fork's engine is judged by its number`() {
        for (state in listOf(PluginState.Foreign, PluginState.Unsupported, PluginState.Unavailable))
            assertFalse(state.name, OutdatedEngineCardUi.isTooOld(Constants.PREF_LIVEPROG2, state, 0))
    }
}
