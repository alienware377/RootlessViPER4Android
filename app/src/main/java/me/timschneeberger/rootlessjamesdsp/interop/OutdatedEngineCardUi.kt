package me.timschneeberger.rootlessjamesdsp.interop

import androidx.preference.PreferenceFragmentCompat
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspRemoteEngine.PluginState
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.isRoot

/**
 * Greys out, in root mode, the cards an older root module would accept and
 * then ignore, and says the module needs flashing again. Only the screen
 * changes: the card's settings stay as they are for when it is flashed.
 */
object OutdatedEngineCardUi {
    /** The cards an older module ignores, and the module version each needs. */
    val needsModuleVersion = mapOf(
        Constants.PREF_SHAPER to 5,
        Constants.PREF_BINAURAL to 5,
        Constants.PREF_BASSEX to 6,
        Constants.PREF_VDYNBASS to 6,
        Constants.PREF_DIFFSURROUND to 6,
        Constants.PREF_MULTIBANDDIST to 7,
        Constants.PREF_LUFS to 8,
        Constants.PREF_LOUDNESS to 8,
        Constants.PREF_SMOOTH_VOLUME to 8,
        Constants.PREF_SUBHARMONIC to 8,
        Constants.PREF_LIVEPROG2 to EngineName.LIVEPROG_SLOTS_VERSION,
        Constants.PREF_LIVEPROG3 to EngineName.LIVEPROG_SLOTS_VERSION,
        Constants.PREF_LIVEPROG4 to EngineName.LIVEPROG_SLOTS_VERSION,
    )

    /**
     * Whether the card for [namespace] does nothing on the installed module.
     *
     * Only this fork's engine is judged by its number. A module can be new
     * enough to count as available and still be older than a card: one at
     * version 9 runs everything but Liveprog cards 2 to 4, so the state alone
     * is not enough. Other engines get their own notice elsewhere.
     */
    fun isTooOld(namespace: String?, state: PluginState, installedVersion: Int): Boolean {
        val needs = needsModuleVersion[namespace] ?: return false
        return state.usable && installedVersion < needs
    }

    /** Greys the card out when the module is too old for it; returns whether it did. */
    fun apply(fragment: PreferenceFragmentCompat, namespace: String?): Boolean {
        if (!isRoot()) return false
        if (namespace !in needsModuleVersion) return false
        if (!isTooOld(namespace, JamesDspRemoteEngine.isPluginInstalled(),
                JamesDspRemoteEngine.installedEngineVersion())) return false
        val ctx = fragment.context ?: return false
        val screen = fragment.preferenceScreen ?: return false
        if (screen.preferenceCount == 0) return false
        // Disabling the header disables its rows with it, and its switch.
        val header = screen.getPreference(0)
        header.isEnabled = false
        header.summaryProvider = null
        header.summary = ctx.getString(R.string.outdated_engine_card)
        for (i in 1 until screen.preferenceCount) screen.getPreference(i).isEnabled = false
        return true
    }
}
