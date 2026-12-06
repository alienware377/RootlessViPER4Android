package me.timschneeberger.rootlessjamesdsp.activity

/**
 * Tells the main screen why it is being created again. A saved state alone
 * does not say: it comes after a rotation or theme change, which changed
 * nothing in the settings, but also after the system took the screen away
 * in the background ("don't keep activities", memory pressure) while the
 * process lived on. In that case the equalizer editors may have written
 * settings in the meantime and the engine has to hear about them.
 *
 * The old screen leaves a note when it is destroyed, in this process only,
 * so a process restart always counts as "not a configuration change".
 */
internal object RecreationMemo {
    @Volatile private var configChange = false

    /** Called from the old screen's onDestroy. */
    fun destroyed(changingConfigurations: Boolean) {
        configChange = changingConfigurations
    }

    /**
     * Called once from the new screen's onCreate. True only for a restore
     * that follows a real configuration change, when nothing needs sending.
     */
    fun takeIsConfigChange(restored: Boolean): Boolean {
        val note = configChange
        configChange = false
        return restored && note
    }
}
