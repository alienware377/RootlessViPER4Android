package me.timschneeberger.rootlessjamesdsp.globalfx

import android.content.Context
import androidx.annotation.StringRes
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.interop.PreferenceCache
import me.timschneeberger.rootlessjamesdsp.utils.Constants

/**
 * Reads the cards global mode can use, with the same keys, namespaces and
 * fallbacks as JamesDspBaseEngine.syncWithPreferences, so a never-touched card
 * means the same thing in both modes. Reads through PreferenceCache's
 * multi-process path because presets and device profiles copy the dsp_* files
 * on disk rather than editing them in memory.
 */
object GlobalSettingsReader {

    /** One namespace's file, opened once for all the keys read from it. */
    private class Namespace(private val ctx: Context, name: String) {
        private val prefs = PreferenceCache.getPreferences(ctx, name)

        inline fun <reified T : Any> read(@StringRes key: Int, default: T): T =
            PreferenceCache.uncachedGet(prefs, ctx.getString(key), default, T::class)
    }

    fun eqInputs(ctx: Context): EqInputs {
        val eq = Namespace(ctx, Constants.PREF_EQ)
        val geq = Namespace(ctx, Constants.PREF_GEQ)
        val peq = Namespace(ctx, Constants.PREF_PEQ)
        val bass = Namespace(ctx, Constants.PREF_BASS)
        return EqInputs(
            eqEnabled = eq.read(R.string.key_eq_enable, false),
            eqInterpolation = eq.read(R.string.key_eq_interpolation, "0").toIntOrNull() ?: 0,
            eqBands = eq.read(R.string.key_eq_bands, Constants.DEFAULT_EQ),
            geqEnabled = geq.read(R.string.key_geq_enable, false),
            geqNodes = geq.read(R.string.key_geq_nodes, Constants.DEFAULT_GEQ),
            peqEnabled = peq.read(R.string.key_peq_enable, false),
            peqBands = peq.read(R.string.key_peq_bands, Constants.DEFAULT_PEQ),
            peqPreamp = peq.read(R.string.key_peq_preamp, 0f).toDouble(),
            bassEnabled = bass.read(R.string.key_bass_enable, false),
            bassMaxGain = bass.read(R.string.key_bass_max_gain, 5f).toDouble(),
        )
    }

    fun dynamicsInputs(ctx: Context): DynamicsInputs {
        val output = Namespace(ctx, Constants.PREF_OUTPUT)
        val fet = Namespace(ctx, Constants.PREF_FETCOMP)
        val maxr = Namespace(ctx, Constants.PREF_MAXIMIZER)
        val balance = Namespace(ctx, Constants.PREF_BALANCE)
        return DynamicsInputs(
            outputPostGain = output.read(R.string.key_output_postgain, 0f).toDouble(),
            limiterThreshold = output.read(R.string.key_limiter_threshold, -0.1f).toDouble(),
            limiterRelease = output.read(R.string.key_limiter_release, 60f).toDouble(),
            limiterMode = output.read(R.string.key_limiter_mode, "0").toIntOrNull() ?: 0,
            fetEnabled = fet.read(R.string.key_fetcomp_enable, false),
            fetThreshold = fet.read(R.string.key_fetcomp_threshold, -18f).toDouble(),
            fetRatio = fet.read(R.string.key_fetcomp_ratio, 4f).toDouble(),
            fetAttack = fet.read(R.string.key_fetcomp_attack, 5f).toDouble(),
            fetRelease = fet.read(R.string.key_fetcomp_release, 120f).toDouble(),
            fetMakeup = fet.read(R.string.key_fetcomp_makeup, 0f).toDouble(),
            maxrEnabled = maxr.read(R.string.key_maxr_enable, false),
            maxrGain = maxr.read(R.string.key_maxr_gain, 6f).toDouble(),
            maxrCeiling = maxr.read(R.string.key_maxr_ceiling, -0.3f).toDouble(),
            maxrRelease = maxr.read(R.string.key_maxr_release, 200f).toDouble(),
            balanceEnabled = balance.read(R.string.key_balance_enable, false),
            balance = balance.read(R.string.key_balance_balance, 0f).toDouble(),
        )
    }

    /** Names of the cards that are on but cannot run in global mode, for the check screen. */
    fun ignoredEnabledCards(ctx: Context): List<String> =
        GlobalCards.support.filterValues { it == GlobalCards.Support.NONE }.keys.filter { ns ->
            val prefs = PreferenceCache.getPreferences(ctx, ns)
            prefs.all.any { (k, v) -> k.endsWith("_enable") && v == true && !k.endsWith("_band2_enable") }
        }.sorted()
}
