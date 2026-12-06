package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.preference.ListPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.preference.Preference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.OnboardingActivity
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapture
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapturePolicy
import me.timschneeberger.rootlessjamesdsp.interop.BenchmarkManager
import me.timschneeberger.rootlessjamesdsp.lowlatency.LatencyReport
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSeekbarPreference
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSwitchPreference
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.ShizukuCompat
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.requestIgnoreBatteryOptimizations
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasDumpPermission
import me.timschneeberger.rootlessjamesdsp.utils.isRoot
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import org.koin.android.ext.android.inject
import rikka.shizuku.Shizuku
import timber.log.Timber

class SettingsAudioFormatFragment : SettingsBaseFragment() {

    private val encoding by lazy { findPreference<ListPreference>(getString(R.string.key_audioformat_encoding)) }
    private val bufferSize by lazy { findPreference<MaterialSeekbarPreference>(getString(R.string.key_audioformat_buffersize)) }
    private val lowLatency by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_low_latency)) }
    private val delayStatus by lazy { findPreference<Preference>(getString(R.string.key_audioformat_low_latency_status)) }
    private val legacyMode by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_processing)) }
    private val enhancedMode by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_enhanced_processing)) }
    private val enhancedModeInfo by lazy { findPreference<Preference>(getString(R.string.key_audioformat_enhanced_processing_info)) }
    private val benchmark by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_audioformat_optimization_benchmark)) }
    private val benchmarkRefresh by lazy { findPreference<Preference>(getString(R.string.key_audioformat_optimization_refresh)) }

    private val captureShizuku by lazy { findPreference<MaterialSwitchPreference>(getString(R.string.key_capture_shizuku)) }
    private val captureShizukuInfo by lazy { findPreference<Preference>(getString(R.string.key_capture_shizuku_info)) }

    private val preferences: Preferences.App by inject()

    private val handler = Handler(Looper.getMainLooper())
    private val refreshDelay = object : Runnable {
        override fun run() {
            showDelay()
            handler.postDelayed(this, 1000)
        }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        activity?.runOnUiThread { explainShizukuState() }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_audio_format_preferences, rootKey)

        // Root: Hide audio format & benchmark category
        encoding?.parent?.isVisible = isRootless()
        benchmark?.parent?.isVisible = !isRoot()

        // Rootless only: the capture method. Shizuku capture needs Android 13.
        captureShizuku?.parent?.isVisible = isRootless()
        if (isRootless() && Build.VERSION.SDK_INT < ShizukuCapturePolicy.MIN_SDK) {
            captureShizuku?.isEnabled = false
            captureShizuku?.summaryOff = getString(R.string.capture_shizuku_summary_unsupported)
        }
        captureShizuku?.setOnPreferenceChangeListener { _, newValue ->
            if (BaseAudioProcessorService.activeServices > 0)
                requireContext().toast(R.string.capture_shizuku_restart_toast)
            if (newValue as Boolean) {
                // Ask for Shizuku's permission right away rather than at the
                // next start, where a dialog would be out of place.
                if (ShizukuCapture.state(selected = true) == ShizukuCapturePolicy.State.NoPermission) {
                    try {
                        Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST)
                    } catch (ex: Exception) {
                        Timber.w(ex)
                    }
                } else {
                    view?.post { explainShizukuState() }
                }
            }
            true
        }
        captureShizukuInfo?.isVisible = isRootless()
        captureShizukuInfo?.setOnPreferenceClickListener {
            context?.showAlert(R.string.capture_shizuku_info_title, R.string.capture_shizuku_info_content)
            true
        }
        if (isRootless()) {
            try { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
            catch (ex: Exception) { Timber.w(ex) }
        }

        // Rootless: Hide audio processing category
        legacyMode?.parent?.isVisible = isRoot()
        legacyMode?.setOnPreferenceChangeListener { _, newValue ->
            if (!(newValue as Boolean))
                requireContext().requestIgnoreBatteryOptimizations()
            else
                enhancedMode?.isChecked = false

            RootAudioProcessorService.updateLegacyMode(requireContext(), newValue)
            true
        }
        enhancedMode?.setOnPreferenceChangeListener { _, newValue ->
            if (newValue as Boolean) {
                // Check DUMP permissions
                if(!requireContext().hasDumpPermission()) {
                    Timber.i("Launching enhanced processing onboarding")

                    Intent(requireContext(), OnboardingActivity::class.java).let {
                        it.putExtra(OnboardingActivity.EXTRA_ROOT_SETUP_DUMP_PERM, true)
                        startActivity(it)
                    }
                    return@setOnPreferenceChangeListener false
                }

                RootAudioProcessorService.startServiceEnhanced(requireContext())
            }
            else {
                requireContext().toast(R.string.audio_format_media_apps_need_restart)
                RootAudioProcessorService.stopService(requireContext())
            }
            true
        }
        enhancedModeInfo?.setOnPreferenceClickListener {
            context?.showAlert(
                R.string.audio_format_enhanced_processing_info_title,
                R.string.audio_format_enhanced_processing_info_content
            )
            true
        }

        fun runBenchmark() = context?.let { ctx ->
            BenchmarkManager.runBenchmarks(ctx) {
                CoroutineScope(Dispatchers.Main).launch {
                    benchmark?.isChecked = BenchmarkManager.hasBenchmarksCached()
                }
            }
        }

        benchmark?.isChecked = BenchmarkManager.hasBenchmarksCached()
        benchmark?.setOnPreferenceChangeListener { _, newValue ->
            if(newValue as Boolean)
                runBenchmark()
            else
                BenchmarkManager.clearBenchmarks()
            true
        }
        benchmarkRefresh?.setOnPreferenceClickListener {
            runBenchmark()
            true
        }

        bufferSize?.setDefaultValue(preferences.getDefault<Float>(R.string.key_audioformat_buffersize))
        bufferSize?.setOnPreferenceChangeListener { _, newValue ->
            if((newValue as Float) <= 1024){
                requireContext().toast(R.string.audio_format_buffer_size_warning_low_value, false)
            }
            context?.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_HARD_REBOOT_CORE))
            true
        }
        encoding?.setOnPreferenceChangeListener { _, _ ->
            context?.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_HARD_REBOOT_CORE))
            true
        }
        lowLatency?.setOnPreferenceChangeListener { _, _ ->
            delayStatus?.setSummary(R.string.audio_format_delay_idle)
            context?.sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_HARD_REBOOT_CORE))
            true
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshDelay)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshDelay)
        super.onPause()
    }

    // The measured delay is the same figure with the option on or off, so the two can be compared.
    private fun showDelay() {
        val status = delayStatus ?: return
        val report = LatencyReport.current(System.nanoTime() / 1_000_000L)
        val total = report?.totalMs
        status.summary = when {
            report == null -> getString(R.string.audio_format_delay_idle)
            total != null -> getString(
                R.string.audio_format_delay_total,
                total.toInt(), report.captureMs!!.toInt(), report.outputMs!!.toInt(),
                report.outputBufferFrames, report.dropouts
            )
            report.outputMs != null -> getString(
                R.string.audio_format_delay_output_only,
                report.outputMs.toInt(), report.outputBufferFrames, report.dropouts
            )
            else -> getString(R.string.audio_format_delay_idle)
        }
    }

    override fun onDestroy() {
        try { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        catch (_: Exception) {}
        super.onDestroy()
    }

    /** After Shizuku capture was turned on: say so if it cannot work yet. */
    private fun explainShizukuState() {
        val ctx = context ?: return
        if (!ShizukuCapture.isSelected()) return
        val state = ShizukuCapture.state()
        if (state == ShizukuCapturePolicy.State.Ready) return
        val reason = ShizukuCapture.describe(ctx, state)
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(R.string.capture_shizuku_enable_title)
            .setMessage(getString(
                if (ShizukuCapture.fallbackAllowed()) R.string.capture_shizuku_enable_message
                else R.string.capture_shizuku_enable_message_no_fallback,
                reason))
            .setPositiveButton(android.R.string.ok, null)
        // Whichever Shizuku build is installed, offer to open it
        if (state == ShizukuCapturePolicy.State.NotRunning) {
            ShizukuCompat.managerToLaunch(ctx)
                ?.let { ctx.packageManager.getLaunchIntentForPackage(it) }
                ?.let { launch ->
                    dialog.setNeutralButton(R.string.capture_shizuku_open_manager) { _, _ ->
                        try { startActivity(launch) } catch (ex: Exception) { Timber.w(ex) }
                    }
                }
        }
        dialog.show()
    }

    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST = 1717

        fun newInstance(): SettingsAudioFormatFragment {
            return SettingsAudioFormatFragment()
        }
    }
}