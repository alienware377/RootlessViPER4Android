package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.R

/**
 * The names shown for each stage on the processing order screen.
 *
 * Keyed by JdspEffectId (jdsp_header.h). Most stages are one effect, but some
 * effects have no stage of their own: the parametric equalizer is folded into
 * the arbitrary response equalizer's filter, so it runs wherever that stage is
 * placed. Such a stage lists every effect it carries, so each one can be found
 * by the name its card uses.
 *
 * Only the labels live here. The saved order is still a plain list of ids.
 */
object ChainOrderLabels {
    const val ARBITRARY_EQ = 10

    /** Stage id to the string ids of the effects it runs, in id order. */
    val titles: Map<Int, List<Int>> = linkedMapOf(
        0 to listOf(R.string.v4a_tube_title),
        1 to listOf(R.string.compander_enable_v2),
        2 to listOf(R.string.pitchshift_enable),
        3 to listOf(R.string.fetcomp_enable),
        4 to listOf(R.string.diffsurround_enable),
        5 to listOf(R.string.bass_enable),
        6 to listOf(R.string.v4a_vdynbass_title),
        7 to listOf(R.string.viperbass_enable),
        8 to listOf(R.string.bassex_enable),
        9 to listOf(R.string.v4a_eq_title),
        ARBITRARY_EQ to listOf(R.string.geq_enable, R.string.peq_enable),
        11 to listOf(R.string.convolver_enable),
        12 to listOf(R.string.v4a_ddc_title),
        13 to listOf(R.string.liveprog_enable),
        14 to listOf(R.string.liveprog_slot_2),
        15 to listOf(R.string.liveprog_slot_3),
        16 to listOf(R.string.liveprog_slot_4),
        17 to listOf(R.string.crossfeed_enable),
        18 to listOf(R.string.cure_enable),
        19 to listOf(R.string.stereowide_enable),
        20 to listOf(R.string.fieldsurround_enable),
        21 to listOf(R.string.v4a_hpsurround_title),
        22 to listOf(R.string.spectrumext_enable),
        23 to listOf(R.string.clarity_enable),
        24 to listOf(R.string.v4a_agc_title),
        25 to listOf(R.string.speakeropt_enable),
        26 to listOf(R.string.reverb_enable),
        27 to listOf(R.string.vreverb_enable),
        28 to listOf(R.string.echo_enable),
        29 to listOf(R.string.mbd_enable),
        30 to listOf(R.string.maxr_enable),
        31 to listOf(R.string.dyneq_enable),
        32 to listOf(R.string.imaging_enable),
        33 to listOf(R.string.transient_enable),
        34 to listOf(R.string.lowend_enable),
        35 to listOf(R.string.exciter_enable),
        36 to listOf(R.string.tape_enable),
        37 to listOf(R.string.vinyl_enable),
        38 to listOf(R.string.balance_enable),
        39 to listOf(R.string.shaper_enable),
        40 to listOf(R.string.binaural_enable),
        41 to listOf(R.string.lufs_enable),
        42 to listOf(R.string.loudness_enable),
        43 to listOf(R.string.subharmonic_enable),
    )

    /** The row text for a stage: its effect names, joined when there is more than one. */
    fun label(id: Int, getString: (Int) -> String): String =
        titles[id].orEmpty().joinToString(" + ") { getString(it) }
}
