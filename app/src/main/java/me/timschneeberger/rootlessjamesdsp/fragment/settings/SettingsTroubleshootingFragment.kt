package me.timschneeberger.rootlessjamesdsp.fragment.settings

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import androidx.core.content.FileProvider
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.preference.MaterialSwitchPreference
import me.timschneeberger.rootlessjamesdsp.receiver.CaptureBlockedReceiver
import me.timschneeberger.rootlessjamesdsp.service.NotificationListenerService
import me.timschneeberger.rootlessjamesdsp.session.dump.DumpManager
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import org.koin.android.ext.android.inject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

class SettingsTroubleshootingFragment : SettingsBaseFragment() {

    private val dumpManager: DumpManager by inject()
    private val preferences: Preferences.App by inject()
    private val captureBlockedReset by lazy {
        findPreference<Preference>(getString(R.string.key_troubleshooting_capture_blocked_reset))
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenceManager.sharedPreferencesName = Constants.PREF_APP
        setPreferencesFromResource(R.xml.app_troubleshooting_preferences, rootKey)

        // Only the rootless build plays the processed audio itself.
        findPreference<Preference>(getString(R.string.key_output_category))?.isVisible = isRootless()

        findPreference<Preference>(getString(R.string.key_troubleshooting_crashlog))?.setOnPreferenceClickListener {
            val history = java.io.File(requireContext().filesDir, "crash_history.txt")
            val text = if (history.exists()) history.readText().trim() else ""
            if (text.isEmpty()) {
                androidx.appcompat.app.AlertDialog.Builder(requireContext())
                    .setTitle(R.string.crash_log_title)
                    .setMessage(R.string.crash_log_empty)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } else {
                try {
                    val cm = requireContext()
                        .getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("crashlog", text))
                } catch (_: Exception) {}
                androidx.appcompat.app.AlertDialog.Builder(requireContext())
                    .setTitle(R.string.crash_log_title)
                    .setMessage(text.takeLast(3500))
                    .setPositiveButton(android.R.string.ok, null)
                    .setNegativeButton(R.string.crash_clear) { _, _ -> history.delete() }
                    .show()
            }
            true
        }

        findPreference<Preference>(getString(R.string.key_troubleshooting_dump))?.setOnPreferenceClickListener {
            val debug = dumpManager.collectDebugDumps()
            val path = File(requireContext().filesDir, "dump.txt")
            val output = FileOutputStream(path)
            val writer = OutputStreamWriter(output)
            // Lines are written by a background thread; wait for the ones logged so far
            me.timschneeberger.rootlessjamesdsp.utils.logging.AppLogTree.flush()
            val log = File(requireContext().cacheDir, "application.log")

            writer.write(debug)
            writer.write("==================> Application log\n")
            writer.flush()

            if (log.exists()) {
                try {
                    log.inputStream().use { input ->
                        val buffer = ByteArray(8192)
                        var read: Int
                        while (input.read(buffer, 0, 8192)
                                .also { read = it } >= 0
                        ) {
                            output.write(buffer, 0, read)
                            output.flush()
                        }
                    }
                }
                catch (ex: Exception) {
                    writer.write("NOTE: Failed to append log file.\n$ex\n")
                }
            }
            else {
                writer.write("NOTE: Log file does not exist\n")
            }
            writer.close()
            output.close()

            val uri = FileProvider.getUriForFile(requireContext(), BuildConfig.APPLICATION_ID + ".dump_provider", path)
            val shareIntent = Intent(Intent.ACTION_SEND)
            shareIntent.putExtra(Intent.EXTRA_STREAM, uri)
            shareIntent.flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            shareIntent.type = "text/plain"
            startActivity(Intent.createChooser(shareIntent, getString(R.string.troubleshooting_dump_share_title)))
            true
        }
        findPreference<Preference>(getString(R.string.key_troubleshooting_notification_access))?.setOnPreferenceClickListener {
            val serviceClassName = NotificationListenerService::class.java.name
            val intent = sdkAbove(Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(requireContext().packageName, serviceClassName).flattenToString())
            }.below {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    .apply {
                        val value = "${requireContext().packageName}/$serviceClassName"
                        val key = ":settings:fragment_args_key"
                        putExtra(":settings:show_fragment_args", Bundle().also { it.putString(key, value) })
                        putExtra(":settings:fragment_args_key", "${requireContext().packageName}/$serviceClassName")
                    }
            }

            // TVs, smart-watches and some other weird devices do not have these settings
            try {
                requireActivity().startActivity(intent)
            }
            catch(_: Exception) {
                requireContext().toast(R.string.no_activity_found)
            }
            true
        }
        findPreference<MaterialSwitchPreference>(getString(R.string.key_session_loss_ignore))?.setOnPreferenceChangeListener { _, newValue ->
            if((newValue as? Boolean) == true)
            {
                requireContext().showAlert(
                    R.string.warning,
                    R.string.session_loss_ignore_warning
                )
            }
            true
        }
        findPreference<EditTextPreference>(getString(R.string.key_session_continuous_polling_rate))?.setOnBindEditTextListener { editText ->
            editText.inputType = InputType.TYPE_CLASS_NUMBER
        }

        // Only the rootless app tells about apps that block audio capture
        captureBlockedReset?.isVisible = isRootless()
        captureBlockedReset?.setOnPreferenceClickListener {
            CaptureBlockedReceiver.clearDismissed(requireContext(), preferences)
            requireContext().toast(R.string.capture_blocked_reset_done)
            updateCaptureBlockedReset()
            true
        }
        updateCaptureBlockedReset()
    }

    override fun onResume() {
        super.onResume()
        // A notice may have been turned off while this screen was in the background
        updateCaptureBlockedReset()
    }

    private fun updateCaptureBlockedReset() {
        val pref = captureBlockedReset ?: return
        val any = CaptureBlockedReceiver.dismissed(requireContext(), preferences).isNotEmpty()
        pref.isEnabled = any
        pref.setSummary(if (any) R.string.capture_blocked_reset_summary else R.string.capture_blocked_reset_summary_none)
    }

    companion object {
        fun newInstance(): SettingsTroubleshootingFragment {
            return SettingsTroubleshootingFragment()
        }
    }
}