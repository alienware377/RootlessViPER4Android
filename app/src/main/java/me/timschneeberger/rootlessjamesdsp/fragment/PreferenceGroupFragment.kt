package me.timschneeberger.rootlessjamesdsp.fragment

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.XmlRes
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.Preference.SummaryProvider
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import androidx.lifecycle.lifecycleScope
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.recyclerview.widget.RecyclerView
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.GraphicEqualizerActivity
import me.timschneeberger.rootlessjamesdsp.activity.LiveprogEditorActivity
import me.timschneeberger.rootlessjamesdsp.activity.ParametricEqualizerActivity
import me.timschneeberger.rootlessjamesdsp.activity.EchoPanelActivity
import me.timschneeberger.rootlessjamesdsp.hrtf.BinauralSets
import me.timschneeberger.rootlessjamesdsp.activity.MultibandDistActivity
import me.timschneeberger.rootlessjamesdsp.activity.LiveprogParamsActivity
import me.timschneeberger.rootlessjamesdsp.adapter.RoundedRipplePreferenceGroupAdapter
import me.timschneeberger.rootlessjamesdsp.liveprog.EelParser
import me.timschneeberger.rootlessjamesdsp.preference.CompanderPreference
import me.timschneeberger.rootlessjamesdsp.preference.EqualizerPreference
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSeekbarPreference
import me.timschneeberger.rootlessjamesdsp.preference.SwitchPreferenceGroup
import me.timschneeberger.rootlessjamesdsp.smoothvolume.SmoothVolumeCardUi
import me.timschneeberger.rootlessjamesdsp.utils.AudioSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.ConvolverSampleRateFiles
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.LoudnessReference
import me.timschneeberger.rootlessjamesdsp.utils.RubberBandInstaller
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.voiceisolation.VoiceAddon
import me.timschneeberger.rootlessjamesdsp.voiceisolation.VoiceAddonWatcher
import me.timschneeberger.rootlessjamesdsp.voiceisolation.VoiceIsolationPreset
import me.timschneeberger.rootlessjamesdsp.voiceisolation.VoiceIsolationStatus
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import kotlin.math.roundToInt


class PreferenceGroupFragment : PreferenceFragmentCompat(), KoinComponent {
    private val prefsApp: Preferences.App by inject()
    private val eelParser = EelParser()
    private var recyclerView: RecyclerView? = null
    private var reportedProcessingSampleRate: Int? = null
    private var convolverStatusUpdater: (() -> Unit)? = null
    private var binauralStatusUpdater: (() -> Unit)? = null
    private var smoothVolumeUi: SmoothVolumeCardUi? = null
    private var voiceIsolationStatusUpdater: (() -> Unit)? = null
    private var voiceIsolationChanged: ((String?) -> Unit)? = null
    private var voiceAddonUpdater: (() -> Unit)? = null
    private var voiceAddonWatcher: VoiceAddonWatcher? = null
    private var voiceAddonCheck: Job? = null
    /** Set when the root module is too old for this card, which is then greyed out. */
    private var moduleTooOld = false

    private val listener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            requireContext().sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
            convolverStatusUpdater?.invoke()
            binauralStatusUpdater?.invoke()
            voiceIsolationChanged?.invoke(key)
        }

    private val listenerApp =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when(key) {
                context?.resources?.getString(R.string.key_appearance_show_icons) -> updateIconState()
            }
        }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when(intent?.action) {
                Constants.ACTION_PRESET_LOADED -> {
                    val id = this@PreferenceGroupFragment.id
                    Timber.d("Reloading group fragment for ${this@PreferenceGroupFragment.preferenceManager.sharedPreferencesName}")
                    (requireParentFragment() as DspFragment).restartCard(id)
                }
                Constants.ACTION_GRAPHIC_EQ_SWITCHED_ON -> {
                    // Match EQ switched the graphic EQ on while this card was
                    // showing it off. Without this the switch keeps showing
                    // off, and the next tap would write off back.
                    if (arguments?.getInt(BUNDLE_XML_RES) == R.xml.dsp_graphiceq_preferences)
                        (preferenceScreen.getPreference(0) as? SwitchPreferenceGroup)?.setValue(true)
                }
                Constants.ACTION_EQ_SWITCHES_CHANGED -> {
                    // Converting the graphic EQ to the PEQ set both switches
                    // behind these cards; show what is stored now.
                    val xml = arguments?.getInt(BUNDLE_XML_RES)
                    if (xml == R.xml.dsp_graphiceq_preferences || xml == R.xml.dsp_parametriceq_preferences)
                        (preferenceScreen.getPreference(0) as? SwitchPreferenceGroup)?.let { sw ->
                            sw.setValue(preferenceManager.sharedPreferences?.getBoolean(sw.key, false) ?: false)
                        }
                }
                Constants.ACTION_BINAURAL_SET_READY,
                Constants.ACTION_BINAURAL_STATUS_CHANGED -> binauralStatusUpdater?.invoke()
                Constants.ACTION_VOICE_ISOLATION_STATUS_CHANGED -> voiceIsolationStatusUpdater?.invoke()
                Constants.ACTION_ASSETS_INSTALLED -> {
                    // The bundled files arrived after this card was built, so
                    // its list of files and the name it shows were empty.
                    refreshFileLibraries(preferenceScreen)
                    convolverStatusUpdater?.invoke()
                }
                Constants.ACTION_REPORT_SAMPLE_RATE -> {
                    reportedProcessingSampleRate = intent
                        .getFloatExtra(Constants.EXTRA_SAMPLE_RATE, 0f)
                        .roundToInt()
                    convolverStatusUpdater?.invoke()
                }
            }
        }
    }

    private fun refreshFileLibraries(group: androidx.preference.PreferenceGroup?) {
        group ?: return
        for (i in 0 until group.preferenceCount) {
            when (val child = group.getPreference(i)) {
                is FileLibraryPreference -> child.refreshAsync()
                is androidx.preference.PreferenceGroup -> refreshFileLibraries(child)
                else -> {}
            }
        }
    }

    private fun updateIconState() {
        if(preferenceScreen.preferenceCount > 0) {
            (preferenceScreen.getPreference(0) as? SwitchPreferenceGroup?)
                ?.setIsIconVisible(prefsApp.get<Boolean>(R.string.key_appearance_show_icons))
        }
    }

    /**
     * The power row is bound before the activity's view exists during restore,
     * so re-read the real state once we're resumed.
     */
    override fun onDestroyView() {
        super.onDestroyView()
        phaseSyncListener?.let {
            preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(it)
        }
        phaseSyncListener = null
    }

    override fun onResume() {
        super.onResume()
        smoothVolumeUi?.update()
        // Back from the browser or the installer: the add-on may have arrived meanwhile.
        voiceAddonUpdater?.invoke()
        if (arguments?.getInt(BUNDLE_XML_RES) != R.xml.dsp_output_control_preferences) return
        if (!me.timschneeberger.rootlessjamesdsp.utils.V4aIconColors.isClassicLayout(requireContext())) return
        val host = activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity ?: return
        val row = preferenceScreen.getPreference(0)
                as? me.timschneeberger.rootlessjamesdsp.preference.SwitchPreferenceGroup ?: return
        row.setValue(host.isPowerOn)
        // Keep following it: the service reports in after this point, so a
        // single read here would leave the switch showing the opposite.
        host.onPowerStateChanged = { on -> row.setValue(on) }
    }

    override fun onPause() {
        super.onPause()
        if (arguments?.getInt(BUNDLE_XML_RES) == R.xml.dsp_output_control_preferences)
            (activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity)
                ?.onPowerStateChanged = null
    }

    private var phaseSyncListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    /**
     * The optional Rubber Band download: one row that offers it, shows progress
     * while it arrives, and offers to remove it afterwards.
     *
     * Nothing here is remembered in preferences. The only thing that decides
     * whether the add-on is installed is whether the verified file is on disk,
     * and a stored flag would eventually disagree with that: after a reinstall,
     * after clearing app data, after a failed download.
     */
    private fun setupRubberBandAddon() {
        val row = findPreference<Preference>("rubberband_addon") ?: return
        val mode = findPreference<ListPreference>(getString(R.string.key_pitchshift_mode))
        var busy = false

        fun refresh() {
            row.isEnabled = !busy && RubberBandInstaller.isSupported
            row.summary = when {
                !RubberBandInstaller.isSupported -> getString(R.string.pitchshift_rubberband_unsupported)
                RubberBandInstaller.isInstalled(requireContext()) ->
                    getString(R.string.pitchshift_rubberband_installed, RubberBandInstaller.VERSION)
                else -> getString(R.string.pitchshift_rubberband_offer, RubberBandInstaller.approximateSizeKb)
            }
        }
        refresh()

        fun download() {
            busy = true
            row.summary = getString(R.string.pitchshift_rubberband_working, 0)
            row.isEnabled = false
            lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) {
                    RubberBandInstaller.install(requireContext().applicationContext) { percent ->
                        // Hopping back for every chunk would be wasteful; the
                        // installer only reports whole percentage points.
                        lifecycleScope.launch(Dispatchers.Main) {
                            if (busy) row.summary =
                                getString(R.string.pitchshift_rubberband_working, percent)
                        }
                    }
                }
                busy = false
                refresh()
                Toast.makeText(
                    requireContext(),
                    error ?: getString(R.string.pitchshift_rubberband_done),
                    if (error == null) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
                ).show()
            }
        }

        row.setOnPreferenceClickListener {
            if (busy) return@setOnPreferenceClickListener true
            if (!RubberBandInstaller.isInstalled(requireContext())) {
                download()
                return@setOnPreferenceClickListener true
            }
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.pitchshift_rubberband_remove_title)
                .setMessage(R.string.pitchshift_rubberband_remove_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.pitchshift_rubberband_remove_confirm) { _, _ ->
                    RubberBandInstaller.remove(requireContext().applicationContext)
                    // A method that can no longer work must not be left
                    // selected: the engine would fall back silently and the
                    // list would go on claiming Rubber Band was in use. Moved
                    // to what the engine falls back to anyway, built-in
                    // Signalsmith with the same voice choice.
                    val current = mode?.value?.toIntOrNull() ?: 0
                    if (RubberBandInstaller.isRubberBandMode(current))
                        mode?.value = RubberBandInstaller.builtInFallback(current).toString()
                    refresh()
                    Toast.makeText(
                        requireContext(),
                        R.string.pitchshift_rubberband_removed,
                        Toast.LENGTH_LONG
                    ).show()
                }
                .show()
            true
        }

        // Choosing a method that needs the add-on, without the add-on, would
        // quietly play as Signalsmith, so say so and leave the list alone.
        mode?.setOnPreferenceChangeListener { _, value ->
            val wanted = (value as? String)?.toIntOrNull() ?: 0
            if (!RubberBandInstaller.isRubberBandMode(wanted)) return@setOnPreferenceChangeListener true
            if (RubberBandInstaller.isInstalled(requireContext())) return@setOnPreferenceChangeListener true
            Toast.makeText(requireContext(), R.string.pitchshift_rubberband_needed, Toast.LENGTH_LONG).show()
            false
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val args = requireArguments()
        preferenceManager.sharedPreferencesName = args.getString(BUNDLE_PREF_NAME)
        @Suppress("DEPRECATION")
        preferenceManager.sharedPreferencesMode = Context.MODE_MULTI_PROCESS
        addPreferencesFromResource(args.getInt(BUNDLE_XML_RES))

        // Collapsible "What is this?" info rows (single line when collapsed)
        // V4A-only mode mirrors the original app, which had no explanations
        if (me.timschneeberger.rootlessjamesdsp.utils.V4aMode.isOn(requireContext()))
            findPreference<Preference>("section_info")?.isVisible = false
        findPreference<Preference>("section_info")?.let { p ->
            val full = p.summary
            var expanded = false
            p.title = null
            p.setIcon(R.drawable.ic_twotone_info_24dp)
            p.summary = getString(R.string.section_info_tap_hint)
            p.isSelectable = true
            p.setOnPreferenceClickListener {
                expanded = !expanded
                p.summary = if (expanded) full else getString(R.string.section_info_tap_hint)
                true
            }
        }

        setupRubberBandAddon()

        requireContext().registerLocalReceiver(receiver, IntentFilter().apply {
            addAction(Constants.ACTION_PRESET_LOADED)
            addAction(Constants.ACTION_REPORT_SAMPLE_RATE)
            addAction(Constants.ACTION_GRAPHIC_EQ_SWITCHED_ON)
            addAction(Constants.ACTION_EQ_SWITCHES_CHANGED)
            addAction(Constants.ACTION_BINAURAL_SET_READY)
            addAction(Constants.ACTION_BINAURAL_STATUS_CHANGED)
            addAction(Constants.ACTION_VOICE_ISOLATION_STATUS_CHANGED)
            addAction(Constants.ACTION_ASSETS_INSTALLED)
        })

        // The ViPER4Android classic theme tints every effect icon purple.
        // The mutated drawable must be assigned back: mutate() can hand back
        // a fresh instance, and tinting that without reassigning leaves the
        // icon untinted (and, for shared drawables, blank).
        if (me.timschneeberger.rootlessjamesdsp.utils.V4aIconColors.isEnabled(requireContext()) &&
            preferenceScreen.preferenceCount > 0) {
            val pref = preferenceScreen.getPreference(0)
            pref.icon?.let { icon ->
                val tinted = icon.mutate()
                tinted.setTint(me.timschneeberger.rootlessjamesdsp.utils.V4aIconColors.tint(requireContext()))
                pref.icon = tinted
            }
        }

        // Phase mode belongs to the combined FIR filter, so it appears on both
        // EQ cards. They live in different namespaces, so mirror the value to
        // keep them showing one truth.
        findPreference<androidx.preference.TwoStatePreference>(
            getString(R.string.key_geq_linear_phase))?.let { pref ->
            val phaseKey = getString(R.string.key_geq_linear_phase)
            val other = if (args.getInt(BUNDLE_XML_RES) == R.xml.dsp_graphiceq_preferences)
                Constants.PREF_PEQ else Constants.PREF_GEQ
            pref.setOnPreferenceChangeListener { _, v ->
                requireContext().getSharedPreferences(other, Context.MODE_MULTI_PROCESS)
                    .edit().putBoolean(phaseKey, v as Boolean).apply()
                true
            }
            // Both EQ cards can be on screen together, and a write behind a
            // live PreferenceScreen doesn't refresh it, so watch this card's
            // own namespace and move the switch when the other card mirrors in.
            phaseSyncListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                if (key == phaseKey) pref.isChecked = sp.getBoolean(phaseKey, false)
            }
            preferenceManager.sharedPreferences
                ?.registerOnSharedPreferenceChangeListener(phaseSyncListener)
        }

        when(args.getInt(BUNDLE_XML_RES)) {
            R.xml.dsp_loudness_preferences -> {
                // Each method shows only its own settings.
                val group = findPreference<SwitchPreferenceGroup>(getString(R.string.key_loudness_enable))
                val modePref = findPreference<ListPreference>(getString(R.string.key_loudness_mode))
                var iso = modePref?.value == "1"
                group?.childVisibilityFilter = { p ->
                    when (p.key) {
                        "loudness_classic_header" -> !iso
                        "loudness_iso_header" -> iso
                        else -> true
                    }
                }
                group?.refreshChildrenVisibility()
                modePref?.setOnPreferenceChangeListener { _, newValue ->
                    iso = newValue == "1"
                    group?.refreshChildrenVisibility()
                    true
                }
                val levelPref = findPreference<MaterialSeekbarPreference>(getString(R.string.key_loudness_reference_level))
                val offsetPref = findPreference<MaterialSeekbarPreference>(getString(R.string.key_loudness_reference_offset))
                // The first switch-on starts flat at the volume being listened
                // at. Stored before the switch, so the engine never has the
                // card on with the old reference.
                group?.onUserToggle = { on ->
                    if (on) LoudnessReference.captureOnSwitchOn(requireContext())?.let { level ->
                        offsetPref?.setValue(0f)
                        levelPref?.setValue(level)
                    }
                    group?.setValue(on)
                }
                findPreference<Preference>(getString(R.string.key_loudness_set_reference))?.setOnPreferenceClickListener {
                    // The volume being corrected for: the listening volume
                    // when the media volume is not followed, and smooth
                    // volume's level while it holds the media volume. Kept
                    // as it is, not rounded, so the sound is left exactly
                    // alone at this volume.
                    val db = LoudnessReference.listeningDb(requireContext()).coerceIn(-60.0, 0.0).toFloat()
                    // The offset goes back to 0, or the sound would not be
                    // left alone at this volume after all. Stored directly:
                    // a slider does not write a value it already shows, and
                    // at 0 dB nothing would be stored to say a reference
                    // was set.
                    LoudnessReference.store(requireContext(), db)
                    offsetPref?.setValue(0f)
                    levelPref?.setValue(db)
                    Toast.makeText(requireContext(), getString(R.string.loudness_set_reference_done, db.roundToInt().toString()),
                        Toast.LENGTH_SHORT).show()
                    true
                }
            }
            R.xml.dsp_vdynbass_preferences -> {
                val customKeys = arrayOf(
                    R.string.key_vdynbass_x1, R.string.key_vdynbass_x2,
                    R.string.key_vdynbass_y1, R.string.key_vdynbass_y2,
                    R.string.key_vdynbass_sgx, R.string.key_vdynbass_sgy)
                    .map { getString(it) }.toSet()
                val group = findPreference<SwitchPreferenceGroup>(getString(R.string.key_vdynbass_enable))
                val modePref = findPreference<androidx.preference.ListPreference>(getString(R.string.key_vdynbass_mode))
                var isCustom = modePref?.value == "19"
                group?.childVisibilityFilter = { p -> p.key !in customKeys || isCustom }
                group?.refreshChildrenVisibility()
                modePref?.setOnPreferenceChangeListener { _, newValue ->
                    isCustom = newValue == "19"
                    group?.refreshChildrenVisibility()
                    true
                }
            }
            R.xml.dsp_bassex_preferences -> {
                val band2Keys = arrayOf(
                    R.string.key_bassex_cutoff2, R.string.key_bassex_intensity2, R.string.key_bassex_mix2)
                    .map { getString(it) }.toSet()
                val group = findPreference<SwitchPreferenceGroup>(getString(R.string.key_bassex_enable))
                val band2Pref = findPreference<androidx.preference.TwoStatePreference>(getString(R.string.key_bassex_band2_enable))
                var band2On = band2Pref?.isChecked == true
                group?.childVisibilityFilter = { p -> p.key !in band2Keys || band2On }
                group?.refreshChildrenVisibility()
                band2Pref?.setOnPreferenceChangeListener { _, newValue ->
                    band2On = newValue == true
                    group?.refreshChildrenVisibility()
                    true
                }
            }
            R.xml.dsp_convolver_preferences -> setupConvolverSampleRateFiles()
            R.xml.dsp_binaural_preferences -> setupBinaural()
            R.xml.dsp_smooth_volume_preferences ->
                smoothVolumeUi = SmoothVolumeCardUi(this).also { it.attach() }
            R.xml.dsp_voice_isolation_preferences -> setupVoiceIsolation()
            R.xml.dsp_compander_preferences -> {
                findPreference<MaterialSeekbarPreference>(getString(R.string.key_compander_granularity))?.valueLabelOverride =
                    fun(it: Float): String {
                        return when(it.roundToInt()) {
                            0 -> getString(R.string.compander_granularity_very_low)
                            1 -> getString(R.string.compander_granularity_low)
                            2 -> getString(R.string.compander_granularity_medium)
                            3 -> getString(R.string.compander_granularity_high)
                            4 -> getString(R.string.compander_granularity_extreme)
                            else -> it.roundToInt().toString()
                        }
                    }
            }
            R.xml.dsp_stereowide_preferences -> {
                findPreference<MaterialSeekbarPreference>(getString(R.string.key_stereowide_mode))?.valueLabelOverride =
                    fun(it: Float): String {
                        return if (it in 49.0..51.0)
                            getString(R.string.stereowide_level_none)
                        else if(it >= 60)
                            getString(R.string.stereowide_level_very_wide)
                        else if(it >= 51)
                            getString(R.string.stereowide_level_wide)
                        else if(it <= 40)
                            getString(R.string.stereowide_level_very_narrow)
                        else if(it <= 49)
                            getString(R.string.stereowide_level_narrow)
                        else
                            it.toString()
                    }
            }
            R.xml.dsp_echo_preferences -> {
                findPreference<Preference>(getString(R.string.key_echo_open_panel))
                    ?.setOnPreferenceClickListener {
                        startActivity(Intent(requireContext(), EchoPanelActivity::class.java))
                        true
                    }
            }
            R.xml.dsp_multibanddist_preferences -> {
                findPreference<Preference>(getString(R.string.key_mbd_open_panel))
                    ?.setOnPreferenceClickListener {
                        startActivity(Intent(requireContext(), MultibandDistActivity::class.java))
                        true
                    }
            }
            R.xml.dsp_output_control_preferences -> {
                val v4a = me.timschneeberger.rootlessjamesdsp.utils.V4aMode.isOn(requireContext())
                // Classic layout: this card's header switch is the master power
                // control, exactly as V4A's Master limiter row was.
                if (me.timschneeberger.rootlessjamesdsp.utils.V4aIconColors.isClassicLayout(requireContext())) {
                    (preferenceScreen.getPreference(0) as? me.timschneeberger.rootlessjamesdsp.preference.SwitchPreferenceGroup)?.apply {
                        isEnabled = true
                        isSelectable = true
                        val host = activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity
                        // Safe even during restore: isPowerOn reports false
                        // until the activity's view exists, and onResume syncs.
                        setValue(host?.isPowerOn ?: false)
                        // The service (and permission flow) decide the real
                        // state, so route the tap rather than setting it here.
                        onUserToggle = {
                            val a = activity as? me.timschneeberger.rootlessjamesdsp.activity.MainActivity
                            a?.requestPowerToggle()
                            // No optimistic state here: onPowerStateChanged
                            // reports the real result back to this switch.
                        }
                    }
                }
                val modePref = findPreference<ListPreference>(getString(R.string.key_limiter_mode))
                if (v4a) {
                    // Original V4A master limiter: output gain, limit threshold,
                    // limit release, and no mode selector (V4A is a peak limiter).
                    (preferenceScreen.getPreference(0) as? Preference)
                        ?.setTitle(R.string.v4a_master_limiter)
                    findPreference<Preference>(getString(R.string.key_output_postgain))
                        ?.setTitle(R.string.v4a_output_gain)
                    findPreference<Preference>(getString(R.string.key_limiter_threshold))
                        ?.setTitle(R.string.v4a_limit_threshold)
                    findPreference<Preference>(getString(R.string.key_limiter_release))
                        ?.setTitle(R.string.v4a_limit_release)
                    modePref?.isVisible = false
                } else {
                    // Hide limiter params the selected mode ignores: Off uses
                    // neither, soft saturation shapes by threshold only.
                    fun apply(mode: String) {
                        findPreference<Preference>(getString(R.string.key_limiter_threshold))?.isVisible = mode != "2"
                        findPreference<Preference>(getString(R.string.key_limiter_release))?.isVisible = mode == "0" || mode == "3"
                    }
                    apply(modePref?.value ?: "0")
                    modePref?.setOnPreferenceChangeListener { _, v ->
                        apply(v as? String ?: "0"); true
                    }
                }
            }
            R.xml.dsp_equalizer_preferences -> {
                if (me.timschneeberger.rootlessjamesdsp.utils.V4aMode.isOn(requireContext()))
                    findPreference<Preference>(getString(R.string.key_eq_enable))
                        ?.setTitle(R.string.v4a_fir_equalizer)
            }
            R.xml.dsp_vreverb_preferences -> {
                // Each room type shows only the controls it actually uses, so
                // the card never shows a slider that does nothing.
                //
                // This has to go through the card's visibility filter: the card
                // re-shows every child when it is switched on, expanded or
                // redrawn, so setting isVisible directly does not stick.
                val group = findPreference<SwitchPreferenceGroup>(getString(R.string.key_vreverb_enable))
                val modelPref = findPreference<ListPreference>(getString(R.string.key_vreverb_model))
                val v4a = me.timschneeberger.rootlessjamesdsp.utils.V4aMode.isOn(requireContext())
                fun k(id: Int) = getString(id)
                var model = modelPref?.value ?: "0"
                group?.childVisibilityFilter = { p ->
                    val plate = model == "1"
                    val hall = model == "2"
                    val room = model == "3"
                    // The smooth hall and room read diffusion and modulation,
                    // which the old two never did
                    val smoothRoom = model == "5"
                    val smooth = model == "4" || smoothRoom
                    val advanced = plate || hall || room || smooth
                    when (p.key) {
                        // V4A-only mode pins the classic room, so neither the
                        // choice nor anything the classic room ignores belongs
                        k(R.string.key_vreverb_model) -> !v4a
                        k(R.string.key_vreverb_predelay),
                        k(R.string.key_vreverb_decay) -> !v4a && advanced
                        k(R.string.key_vreverb_diffusion),
                        k(R.string.key_vreverb_mod) -> !v4a && (plate || smooth)
                        k(R.string.key_vreverb_bass) -> !v4a && (hall || room || smooth)
                        k(R.string.key_vreverb_er) -> !v4a && (room || smoothRoom)
                        else -> true
                    }
                }
                group?.refreshChildrenVisibility()
                modelPref?.setOnPreferenceChangeListener { _, newValue ->
                    model = newValue as? String ?: "0"
                    group?.refreshChildrenVisibility()
                    true
                }
                // No early return here: icon visibility is applied after this
                // block, so returning early would skip it.
            }
            R.xml.dsp_liveprog_preferences,
            R.xml.dsp_liveprog2_preferences,
            R.xml.dsp_liveprog3_preferences,
            R.xml.dsp_liveprog4_preferences -> {
                // Each chained slot has its own file/params/edit keys but shares
                // all of the behaviour below.
                val slotKeys = when (args.getInt(BUNDLE_XML_RES)) {
                    R.xml.dsp_liveprog2_preferences -> Triple(
                        R.string.key_liveprog2_file, R.string.key_liveprog2_params, R.string.key_liveprog2_edit)
                    R.xml.dsp_liveprog3_preferences -> Triple(
                        R.string.key_liveprog3_file, R.string.key_liveprog3_params, R.string.key_liveprog3_edit)
                    R.xml.dsp_liveprog4_preferences -> Triple(
                        R.string.key_liveprog4_file, R.string.key_liveprog4_params, R.string.key_liveprog4_edit)
                    else -> Triple(
                        R.string.key_liveprog_file, R.string.key_liveprog_params, R.string.key_liveprog_edit)
                }
                val liveprogParams = findPreference<Preference>(getString(slotKeys.second))
                val liveprogEdit = findPreference<Preference>(getString(slotKeys.third))
                val liveprogFile = findPreference<FileLibraryPreference>(getString(slotKeys.first))

                // Slots 2-4 are driven by the multi-selection made in the first
                // card, so they display their script but don't open a picker.
                if (args.getInt(BUNDLE_XML_RES) != R.xml.dsp_liveprog_preferences) {
                    liveprogFile?.isSelectable = false
                    liveprogFile?.setTitle(R.string.liveprog_file)
                }

                // What the card currently shows: script path, modified time and
                // size. The summary below is asked for on every bind, and
                // reading and hashing the script each time (up to 84 KB, on
                // the main thread, four cards) is only worth it when the file
                // or the choice changed.
                var shownScript: Triple<String, Long, Long>? = null

                fun updateLiveprog(newValue: String) {
                    val fullPath = FileLibraryPreference.createFullPathCompat(requireContext(), newValue)
                    val file = File(fullPath)
                    val stamp = Triple(fullPath, file.lastModified(), file.length())
                    if (stamp == shownScript) return
                    shownScript = stamp
                    eelParser.load(fullPath)
                    val count = eelParser.properties.size
                    val filePresent = eelParser.contents != null
                    val uiUpdate = {
                        liveprogEdit?.isEnabled = filePresent && !moduleTooOld

                        liveprogParams?.isEnabled = count > 0 && !moduleTooOld

                        try {
                            liveprogParams?.summary = if (count > 0)
                                resources.getQuantityString(R.plurals.custom_parameters, count, count)
                            else
                                getString(R.string.liveprog_additional_params_not_supported)
                        }
                        catch(ex: IllegalStateException) {
                            /* Because this lambda is executed async, it is possible that it is called
                               while the fragment is destroyed, leading to accessing a detached context */
                            Timber.d(ex)
                        }
                    }

                    if (recyclerView == null)
                        // Recycler view doesn't exist yet, directly setup the preference
                        uiUpdate()
                    else
                        // Recycler view does exist, queue on UI thread
                        recyclerView!!.post(uiUpdate)
                }

                liveprogFile?.summaryProvider = SummaryProvider<FileLibraryPreference> {
                    updateLiveprog(it.value)
                    if(it.value == null || it.value.isBlank() || !eelParser.isFileLoaded) {
                        getString(R.string.liveprog_no_script_selected)
                    }
                    else
                        eelParser.description
                }

                FileLibraryPreference.createFullPathNullCompat(requireContext(), liveprogFile?.value)?.let {
                    updateLiveprog(it)
                }

                liveprogFile?.setOnPreferenceChangeListener { _, newValue ->
                    updateLiveprog(newValue as String)
                    true
                }

                liveprogParams?.setOnPreferenceClickListener {
                    val intent = Intent(requireContext(), LiveprogParamsActivity::class.java)
                    intent.putExtra(LiveprogParamsActivity.EXTRA_TARGET_FILE, FileLibraryPreference.createFullPathNullCompat(requireContext(), liveprogFile?.value))
                    startActivity(intent)
                    true
                }

                liveprogEdit?.setOnPreferenceClickListener {
                    val intent = Intent(requireContext(), LiveprogEditorActivity::class.java)
                    intent.putExtra(LiveprogEditorActivity.EXTRA_TARGET_FILE, FileLibraryPreference.createFullPathNullCompat(requireContext(), liveprogFile?.value))
                    startActivity(intent)
                    true
                }
            }
            R.xml.dsp_graphiceq_preferences -> {
                findPreference<Preference>(getString(R.string.key_geq_nodes))?.setOnPreferenceClickListener {
                    val intent = Intent(requireContext(), GraphicEqualizerActivity::class.java)
                    startActivity(intent)
                    true
                }
            }
            R.xml.dsp_parametriceq_preferences -> {
                findPreference<Preference>(getString(R.string.key_peq_bands))?.setOnPreferenceClickListener {
                    val intent = Intent(requireContext(), ParametricEqualizerActivity::class.java)
                    startActivity(intent)
                    true
                }
            }
        }

        updateIconState()
        me.timschneeberger.rootlessjamesdsp.globalfx.GlobalCardUi.apply(this, args.getString(BUNDLE_PREF_NAME))
        moduleTooOld = me.timschneeberger.rootlessjamesdsp.interop.OutdatedEngineCardUi.apply(this, args.getString(BUNDLE_PREF_NAME))

        preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(listener)
        prefsApp.registerOnSharedPreferenceChangeListener(listenerApp)
    }

    private fun setupConvolverSampleRateFiles() {
        val assignmentPreference = findPreference<Preference>(
            getString(R.string.key_convolver_sample_rate_files)
        ) ?: return
        val filePreference = findPreference<FileLibraryPreference>(
            getString(R.string.key_convolver_file)
        ) ?: return
        val processingPreference = findPreference<Preference>(
            getString(R.string.key_convolver_processing_rate)
        ) ?: return
        val sharedPreferences = preferenceManager.sharedPreferences ?: return
        val assignmentKey = getString(R.string.key_convolver_sample_rate_files)

        fun assignments() = ConvolverSampleRateFiles.decode(
            sharedPreferences.getString(assignmentKey, "").orEmpty()
        )

        fun processingRate(): Int = reportedProcessingSampleRate
            ?: (requireActivity().application as MainApplication).engineSampleRate.roundToInt()

        fun selectedImpulseResponse(rate: Int): String {
            if (!sharedPreferences.getBoolean(getString(R.string.key_convolver_enable), false)) {
                return getString(R.string.convolver_sample_rate_disabled)
            }

            val fallbackFile = filePreference.value.orEmpty()
            val mappedFile = ConvolverSampleRateFiles.resolve(
                sharedPreferences.getString(assignmentKey, "").orEmpty(),
                rate,
                fallbackFile,
            )
            val selectedFile = mappedFile.takeIf {
                File(FileLibraryPreference.createFullPathCompat(requireContext(), it)).isFile
            } ?: fallbackFile
            return selectedFile.takeIf(String::isNotBlank)
                ?.let { File(it).nameWithoutExtension }
                ?: getString(R.string.convolver_sample_rate_no_file)
        }

        fun updateSummary() {
            val count = assignments().size
            val rate = processingRate()
            processingPreference.summary = if (rate > 0) {
                getString(
                    R.string.convolver_processing_rate_status,
                    ConvolverSampleRateFiles.formatKilohertz(rate),
                    selectedImpulseResponse(rate),
                )
            } else {
                getString(R.string.convolver_sample_rate_processing_inactive)
            }
            val assignmentsSummary = if (count == 0)
                getString(R.string.convolver_sample_rate_files_summary)
            else
                getString(R.string.convolver_sample_rate_files_count, count)
            assignmentPreference.summary = assignmentsSummary
        }

        convolverStatusUpdater = ::updateSummary

        assignmentPreference.setOnPreferenceClickListener {
            filePreference.refresh()
            val assignedFiles = assignments()
            val detectedRates = AudioSampleRateDetector.getOutputSampleRates(
                requireContext(),
            )
            val sampleRates = (detectedRates + assignedFiles.keys)
                .filter(ConvolverSampleRateFiles::isSupportedSampleRate)
                .distinct()
                .sorted()
            val rateLabels = sampleRates.map { rate ->
                val fileName = assignedFiles[rate]
                    ?.let { File(it).nameWithoutExtension }
                    ?: getString(R.string.convolver_sample_rate_unassigned)
                getString(
                    R.string.convolver_sample_rate_label,
                    ConvolverSampleRateFiles.formatKilohertz(rate),
                    fileName,
                )
            }.toTypedArray()

            AlertDialog.Builder(requireContext())
                .setTitle(R.string.convolver_sample_rate_files)
                .setItems(rateLabels) { _, rateIndex ->
                    val rate = sampleRates[rateIndex]
                    val choices = arrayOf(getString(R.string.convolver_sample_rate_use_default)) +
                        filePreference.entries.map(CharSequence::toString)

                    AlertDialog.Builder(requireContext())
                        .setTitle(
                            getString(
                                R.string.convolver_sample_rate_select_file,
                                ConvolverSampleRateFiles.formatKilohertz(rate),
                            )
                        )
                        .setItems(choices) { _, fileIndex ->
                            val updatedAssignments = assignments().toMutableMap()
                            if (fileIndex == 0) {
                                updatedAssignments.remove(rate)
                            } else {
                                updatedAssignments[rate] =
                                    filePreference.entryValues[fileIndex - 1].toString()
                            }
                            sharedPreferences.edit()
                                .putString(
                                    assignmentKey,
                                    ConvolverSampleRateFiles.encode(updatedAssignments),
                                )
                                .apply()
                            updateSummary()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }

        updateSummary()
    }

    /**
     * The Binaural upmix card: the file picker only while a file is the
     * source, and a line saying which head is in use, with its citation or
     * licence, or why it could not be loaded.
     */
    private fun setupBinaural() {
        val sp = preferenceManager.sharedPreferences ?: return
        val status = findPreference<Preference>("binaural_set_status") ?: return
        val file = findPreference<FileLibraryPreference>(getString(R.string.key_binaural_file))
        val kSource = getString(R.string.key_binaural_source)
        val kFile = getString(R.string.key_binaural_file)
        val kEnable = getString(R.string.key_binaural_enable)
        val kEven = getString(R.string.key_binaural_even_out)
        var lastChoice: String? = null

        fun update() {
            val ctx = context ?: return
            val source = sp.getString(kSource, BinauralSets.SOURCE_BUILTIN) ?: BinauralSets.SOURCE_BUILTIN
            val path = sp.getString(kFile, "").orEmpty()
            val enabled = sp.getBoolean(kEnable, false)
            val evenOut = sp.getBoolean(kEven, true)
            file?.isVisible = source == BinauralSets.SOURCE_FILE
            // A new choice of file or source gets a fresh try even if an
            // earlier one failed, and so does switching the card off and on
            // again, which is how a helper that did not answer is retried.
            val choice = "$source|$path|$enabled"
            if (lastChoice != null && lastChoice != choice) BinauralSets.forgetFailures()
            lastChoice = choice
            val src = BinauralSets.source(ctx, source, path)
            val rateProblem = src?.takeIf { enabled }?.let { BinauralSets.rateProblem(it, evenOut) }
            status.summary = when {
                src == null -> getString(R.string.binaural_status_no_file)
                BinauralSets.failure(src, evenOut) != null -> BinauralSets.failure(src, evenOut)
                rateProblem != null -> rateProblemText(rateProblem)
                src.builtIn -> getString(R.string.binaural_status_builtin)
                BinauralSets.isWorking(src, evenOut) -> getString(R.string.binaural_status_working)
                else -> BinauralSets.cached(ctx, src, evenOut)?.let { set ->
                    val title = listOf(set.database, set.title).filter { it.isNotBlank() }
                        .joinToString(", ").ifBlank { getString(R.string.binaural_status_untitled) }
                    if (set.license.isBlank()) getString(R.string.binaural_status_file_no_licence, title)
                    else getString(R.string.binaural_status_file, title, set.license)
                } ?: getString(if (enabled) R.string.binaural_status_working else R.string.binaural_status_off)
            }
        }
        binauralStatusUpdater = ::update
        update()
    }

    /**
     * A preset writes the three mix sliders; moving any of them afterwards shows Custom, or the
     * preset the sliders happen to land on. The line at the bottom says what the stage is doing.
     */
    private fun setupVoiceIsolation() {
        if (!isRootless()) {
            // The rooted engine runs inside Android's audio effect framework, which has no way to
            // host the model. Say so on the card instead of leaving a switch that does nothing.
            val header = preferenceScreen.getPreference(0)
            header.isEnabled = false
            header.summaryProvider = null
            header.summary = getString(R.string.voice_isolation_unavailable_root)
            return
        }
        val sp = preferenceManager.sharedPreferences ?: return
        setupVoiceAddon()
        val kEnable = getString(R.string.key_voice_isolation_enable)
        val kPreset = getString(R.string.key_voice_isolation_preset)
        val kReduction = getString(R.string.key_voice_isolation_reduction)
        val kVoice = getString(R.string.key_voice_isolation_voice_reduction)
        val kBoost = getString(R.string.key_voice_isolation_boost)
        val presetPref = findPreference<ListPreference>(kPreset)
        var applyingPreset = false

        presetPref?.setOnPreferenceChangeListener { _, newValue ->
            val preset = VoiceIsolationPreset.fromStorageValue(newValue as? String)
            if (preset != VoiceIsolationPreset.Custom) {
                applyingPreset = true
                findPreference<MaterialSeekbarPreference>(kReduction)?.setValue(preset.reductionPct)
                findPreference<MaterialSeekbarPreference>(kVoice)?.setValue(0f)
                findPreference<MaterialSeekbarPreference>(kBoost)?.setValue(preset.boostDb)
                applyingPreset = false
            }
            true
        }
        voiceIsolationChanged = { key ->
            // The Off line depends on the switch, and no status is broadcast while processing is off.
            if (key == kEnable) voiceIsolationStatusUpdater?.invoke()
            if (!applyingPreset && (key == kReduction || key == kVoice || key == kBoost)) {
                val matching = if (sp.getFloat(kVoice, 0f) > 0f) VoiceIsolationPreset.Custom
                    else VoiceIsolationPreset.matching(sp.getFloat(kReduction, 65f), sp.getFloat(kBoost, 1.5f))
                if (presetPref != null && presetPref.value != matching.storageValue)
                    presetPref.value = matching.storageValue
            }
        }

        val status = findPreference<Preference>("voice_isolation_status") ?: return
        fun update() {
            if (context == null) return
            status.summary = when (val state = VoiceIsolationStatus.state) {
                VoiceIsolationStatus.State.Off -> getString(
                    if (sp.getBoolean(kEnable, false)) R.string.voice_isolation_status_off
                    else R.string.voice_isolation_status_card_off)
                VoiceIsolationStatus.State.Waiting -> getString(R.string.voice_isolation_status_waiting)
                VoiceIsolationStatus.State.Loading -> getString(R.string.voice_isolation_status_loading)
                is VoiceIsolationStatus.State.Running ->
                    getString(R.string.voice_isolation_status_running, state.latencyMs.roundToInt())
                is VoiceIsolationStatus.State.Failed -> getString(
                    when (state.reason) {
                        // The engine tries again by itself when the add-on changes.
                        in VoiceIsolationStatus.RETRIED_WHEN_ADDON_CHANGES -> R.string.voice_isolation_status_failed_addon
                        // Nothing to try again: this phone, or this build of the app, cannot run it.
                        VoiceIsolationStatus.Reason.Device,
                        VoiceIsolationStatus.Reason.App32Bit -> R.string.voice_isolation_status_failed_final
                        else -> R.string.voice_isolation_status_failed
                    },
                    voiceIsolationFailureText(state))
            }
        }
        voiceIsolationStatusUpdater = ::update
        update()
    }

    /**
     * The add-on row: whether the voice isolation add-on is there and usable, and the way to get
     * it when it is not. Checked again on resume and whenever the package changes.
     */
    private fun setupVoiceAddon() {
        val row = findPreference<Preference>("voice_isolation_addon") ?: return
        fun show(check: VoiceAddon.Check) {
            row.summary = when (check) {
                VoiceAddon.Check.Unsupported -> getString(R.string.voice_isolation_addon_device)
                VoiceAddon.Check.Needs64BitApp -> getString(R.string.voice_isolation_addon_app_32bit)
                VoiceAddon.Check.NotInstalled -> getString(R.string.voice_isolation_addon_missing)
                VoiceAddon.Check.WrongSignature -> getString(R.string.voice_isolation_addon_signature)
                is VoiceAddon.Check.AddonTooOld ->
                    getString(R.string.voice_isolation_addon_too_old, check.versionName.orEmpty())
                is VoiceAddon.Check.AppTooOld ->
                    getString(R.string.voice_isolation_addon_app_too_old, check.versionName.orEmpty())
                is VoiceAddon.Check.Ready ->
                    getString(R.string.voice_isolation_addon_ready, check.versionName.orEmpty())
            }
            // A tap leads to the release page wherever getting a file from it is the fix.
            val offer = check != VoiceAddon.Check.Unsupported && check !is VoiceAddon.Check.Ready
            row.isSelectable = offer
            row.onPreferenceClickListener = if (!offer) null else Preference.OnPreferenceClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(VoiceAddon.DOWNLOAD_PAGE)))
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(requireContext(),
                        getString(R.string.voice_isolation_addon_no_browser, VoiceAddon.DOWNLOAD_PAGE),
                        Toast.LENGTH_LONG).show()
                }
                true
            }
        }

        // The package manager and the certificate hashing are binder calls, so they stay off the
        // main thread. A newer check replaces one still running, so the last answer is the one shown.
        fun update() {
            val context = context?.applicationContext ?: return
            voiceAddonCheck?.cancel()
            voiceAddonCheck = lifecycleScope.launch {
                val check = withContext(Dispatchers.IO) { VoiceAddon.check(context) }
                if (isAdded) show(check)
            }
        }
        voiceAddonUpdater = ::update
        voiceAddonWatcher = VoiceAddonWatcher(requireContext().applicationContext) { update() }.apply { start() }
        update()
    }

    private fun voiceIsolationFailureText(state: VoiceIsolationStatus.State.Failed): String {
        // Runtime messages can run to a paragraph; the card only needs the gist.
        val detail = (state.detail ?: "").take(120)
        return when (state.reason) {
            VoiceIsolationStatus.Reason.NotInThisBuild -> getString(R.string.voice_isolation_failed_build)
            VoiceIsolationStatus.Reason.Device -> getString(R.string.voice_isolation_failed_device)
            VoiceIsolationStatus.Reason.App32Bit -> getString(R.string.voice_isolation_failed_app_32bit)
            VoiceIsolationStatus.Reason.AddonMissing -> getString(R.string.voice_isolation_failed_addon_missing)
            VoiceIsolationStatus.Reason.AddonSignature -> getString(R.string.voice_isolation_failed_addon_signature)
            VoiceIsolationStatus.Reason.AddonTooOld -> getString(R.string.voice_isolation_failed_addon_too_old)
            VoiceIsolationStatus.Reason.AppTooOld -> getString(R.string.voice_isolation_failed_app_too_old)
            VoiceIsolationStatus.Reason.ModelMissing -> getString(R.string.voice_isolation_failed_model_missing)
            VoiceIsolationStatus.Reason.ModelDamaged -> getString(R.string.voice_isolation_failed_model_damaged)
            VoiceIsolationStatus.Reason.Runtime -> getString(R.string.voice_isolation_failed_runtime, detail)
            VoiceIsolationStatus.Reason.Rate -> getString(R.string.voice_isolation_failed_rate, detail)
            VoiceIsolationStatus.Reason.Stopped -> getString(R.string.voice_isolation_failed_stopped, detail)
        }
    }

    /** Why the effect is off at the engine's current rate, in plain words. */
    private fun rateProblemText(p: BinauralSets.RateProblem): String {
        fun khz(hz: Int) = String.format(java.util.Locale.ROOT, if (hz % 1000 == 0) "%.0f" else "%.1f", hz / 1000.0)
        return if (p.rate > p.maxRate)
            getString(R.string.binaural_status_rate_too_high, khz(p.rate), khz(p.maxRate / 1000 * 1000))
        else
            getString(R.string.binaural_status_rate_failed, khz(p.rate))
    }

    override fun onCreateRecyclerView(
        inflater: LayoutInflater,
        parent: ViewGroup,
        savedInstanceState: Bundle?,
    ): RecyclerView {
        return super.onCreateRecyclerView(inflater, parent, savedInstanceState).apply {
            itemAnimator = null // Fix to prevent RecyclerView crash if group is toggled rapidly
            isNestedScrollingEnabled = false

            this@PreferenceGroupFragment.recyclerView = this
        }
    }

    override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> {
        return RoundedRipplePreferenceGroupAdapter(preferenceScreen)
    }

    override fun onDestroy() {
        convolverStatusUpdater = null
        binauralStatusUpdater = null
        smoothVolumeUi?.detach()
        smoothVolumeUi = null
        voiceIsolationStatusUpdater = null
        voiceIsolationChanged = null
        voiceAddonWatcher?.stop()
        voiceAddonWatcher = null
        voiceAddonCheck?.cancel()
        voiceAddonCheck = null
        voiceAddonUpdater = null
        super.onDestroy()
        requireContext().unregisterLocalReceiver(receiver)
        prefsApp.unregisterOnSharedPreferenceChangeListener(listenerApp)
        preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @Suppress("DEPRECATION")
    override fun onDisplayPreferenceDialog(preference: Preference) {
        when (preference) {
            is EqualizerPreference -> {
                val dialogFragment = EqualizerDialogFragment.newInstance(preference.key)
                dialogFragment.setTargetFragment(this, 0)
                dialogFragment.show(parentFragmentManager, null)
            }
            is CompanderPreference -> {
                val dialogFragment = CompanderDialogFragment.newInstance(preference.key)
                dialogFragment.setTargetFragment(this, 0)
                dialogFragment.show(parentFragmentManager, null)
            }
            is FileLibraryPreference -> {
                val dialogFragment = FileLibraryDialogFragment.newInstance(preference.key)
                dialogFragment.setTargetFragment(this, 0)
                dialogFragment.show(parentFragmentManager, null)
            }
            else -> super.onDisplayPreferenceDialog(preference)
        }
    }

    companion object {
        private const val BUNDLE_PREF_NAME = "preferencesName"
        private const val BUNDLE_XML_RES = "preferencesXmlRes"

        fun newInstance(preferencesName: String?, @XmlRes preferencesXmlRes: Int): PreferenceGroupFragment {
            return PreferenceGroupFragment().apply {
                arguments = Bundle().apply {
                    putString(BUNDLE_PREF_NAME, preferencesName)
                    putInt(BUNDLE_XML_RES, preferencesXmlRes)
                }
            }
        }

        fun cloneInstance(fragment: PreferenceGroupFragment): PreferenceGroupFragment {
            return fragment.requireArguments().let { args ->
                 newInstance(args.getString(BUNDLE_PREF_NAME), args.getInt(BUNDLE_XML_RES))
            }
        }
    }
}
