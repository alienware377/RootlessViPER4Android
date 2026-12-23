package me.timschneeberger.rootlessjamesdsp.interop

import me.timschneeberger.rootlessjamesdsp.interop.JamesDspRemoteEngine.PluginState

/**
 * What the root module's effect descriptor name says about it.
 *
 * Stock JamesDSP answers to the same uuid, and an older build of this fork's
 * module answers to it too, so the name is the only way to tell them apart.
 * The module is flashed separately from the app, so after an app update it is
 * often the previous build for a while.
 */
object EngineName {
    /**
     * The module version this app needs for everything it sends. Raise it,
     * together with the name in hal/JamesDspHalEffect.cpp (the AIDL plugin
     * takes its name from there), whenever the module learns ids an older one
     * would accept and then ignore.
     * 5: the spectral shaper (26023/26123) and the binaural upmix (26024/26124
     * and its head set, 9997/12002/10011/25004/30004).
     * 6: the bass exciter (26025/26125), dynamic system (26026/26126) and
     * differential surround (26027/26127).
     * 7: the multiband distortion (26028/26128).
     * 8: the loudness correction (26029/26129 and the volume, 26030), the LUFS
     * normalizer (26031/26131), smooth volume (26032/26132) and the
     * sub-harmonic expander (26033/26133).
     */
    const val REQUIRED_VERSION = 8

    /**
     * The newest module this tree builds. Versions above [REQUIRED_VERSION]
     * only add things the app can do without, by falling back for an older
     * module, so they do not make the older one Outdated.
     * 9: text payloads (graphic EQ, DDC, Liveprog) in parts of up to 16 KB
     * under id 12003; older modules take 256-byte parts under 12001.
     * 10: Liveprog cards 2 to 4 (commits 10012-10014, switches 1214-1216,
     * hashes 25005-25007 read on 30005-30007) and the parser's result per
     * card on 30010-30013. Older modules run the first card only.
     */
    const val LATEST_VERSION = 10

    /** First module that takes text payloads in large parts. */
    const val LARGE_TEXT_SLICES_VERSION = 9

    /** First module that runs Liveprog cards 2 to 4 and reports why a script was refused. */
    const val LIVEPROG_SLOTS_VERSION = 10

    /**
     * The module only works with the rooted app, so it calls itself
     * Rootful; builds up to 4.5.0 said Rootless, and a module is often a
     * build behind the app.
     */
    private val OURS = listOf("RootfulViPER4Android", "RootlessViPER4Android")
    private val VERSION = Regex("""engine v(\d+)""")

    /** The version in a name of this fork's engine, 0 when it carries none (the first builds). */
    fun version(name: String): Int =
        VERSION.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Whether the engine named takes text payloads in large parts. */
    fun takesLargeTextSlices(name: String?): Boolean = isOursFrom(name, LARGE_TEXT_SLICES_VERSION)

    /** Whether the engine named runs Liveprog cards 2 to 4 and reports each card's parse result. */
    fun takesLiveprogSlots(name: String?): Boolean = isOursFrom(name, LIVEPROG_SLOTS_VERSION)

    private fun isOursFrom(name: String?, minVersion: Int): Boolean =
        name != null && OURS.any { name.contains(it) } && version(name) >= minVersion

    fun state(name: String): PluginState = when {
        // Our own engine says so in its descriptor. Stock JamesDSP answers to
        // the same uuid, so without this the app reported Available, showed
        // every fork card, and sent parameter ids the stock engine has never
        // heard of. Unhandled ids are dropped silently at that end and the app
        // has no way to notice, so the user moved sliders that could not do
        // anything and nothing said why.
        OURS.any { name.contains(it) } ->
            if (version(name) >= REQUIRED_VERSION) PluginState.Available else PluginState.Outdated
        name.contains("v3") -> PluginState.Unsupported
        else -> PluginState.Foreign
    }
}
