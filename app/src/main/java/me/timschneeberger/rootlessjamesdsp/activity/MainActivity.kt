package me.timschneeberger.rootlessjamesdsp.activity

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import android.view.HapticFeedbackConstants
import android.widget.CheckBox
import android.widget.LinearLayout
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.preference.DialogPreference.TargetFragment
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapture
import me.timschneeberger.rootlessjamesdsp.capture.ShizukuCapturePolicy
import me.timschneeberger.rootlessjamesdsp.databinding.ActivityDspMainBinding
import me.timschneeberger.rootlessjamesdsp.flavor.CrashlyticsImpl
import me.timschneeberger.rootlessjamesdsp.updates.GithubUpdater
import me.timschneeberger.rootlessjamesdsp.fragment.DspFragment
import me.timschneeberger.rootlessjamesdsp.fragment.FileLibraryDialogFragment
import me.timschneeberger.rootlessjamesdsp.fragment.LibraryLoadErrorFragment
import me.timschneeberger.rootlessjamesdsp.interop.EffectHal
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspRemoteEngine
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspWrapper
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.recording.PendingRecordings
import me.timschneeberger.rootlessjamesdsp.recording.RecordingMenu
import me.timschneeberger.rootlessjamesdsp.recording.RecordingState
import me.timschneeberger.rootlessjamesdsp.recording.RootRecordingFlow
import me.timschneeberger.rootlessjamesdsp.service.BaseAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.service.RootRecordingService
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.globalfx.GlobalPower
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.Result
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.hasPrivateAssetDirs
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.installPrivateAssets
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.setAssetsInstalledVersion
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AssetManagerExtensions.announceAssetsInstalled
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.check
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppName
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.requestIgnoreBatteryOptimizations
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.restoreDspSettings
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showSingleChoiceAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showYesNoAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasDumpPermission
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasProjectMediaAppOp
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasRecordPermission
import me.timschneeberger.rootlessjamesdsp.utils.isPlugin
import me.timschneeberger.rootlessjamesdsp.utils.isRoot
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import me.timschneeberger.rootlessjamesdsp.utils.storage.StorageUtils
import me.timschneeberger.rootlessjamesdsp.view.FloatingToggleButton
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File


class MainActivity : BaseActivity() {
    /* UI bindings */
    lateinit var binding: ActivityDspMainBinding
    private lateinit var dspFragment: DspFragment

    /* Rootless version */
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var capturePermissionLauncher: ActivityResultLauncher<Intent>

    /* Root version */
    private var hasLoadFailed = false
    private lateinit var runtimePermissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var recordPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var recordCaptureLauncher: ActivityResultLauncher<Intent>

    private var processorService: BaseAudioProcessorService? = null
    private var processorServiceBound: Boolean = false

    private val processorServiceConnection by lazy {
        object : ServiceConnection {
            override fun onServiceConnected(className: ComponentName, service: IBinder) {
                Timber.d("Service connected")

                processorService = (service as BaseAudioProcessorService.LocalBinder).service
                processorServiceBound = true

                if (isRootless())
                    binding.powerToggle.isToggled = true
            }

            override fun onServiceDisconnected(arg0: ComponentName) {
                Timber.d("Service disconnected")

                processorService = null
                processorServiceBound = false
            }
        }
    }

    /**
     * Set while a Shizuku start that this screen asked for is pending, so a
     * failure is only answered here, not also by the launcher activity when a
     * tile tap or broadcast started it.
     */
    private var awaitingShizukuStart = false

    private var broadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Constants.ACTION_SERVICE_STOPPED -> {
                    // Stopped before the helper connected: nobody is waiting
                    // for a failure any more
                    awaitingShizukuStart = false
                    if(isRootless())
                        binding.powerToggle.isToggled = false
                }
                Constants.ACTION_SERVICE_STARTED -> {
                    awaitingShizukuStart = false
                    if(isRootless())
                        binding.powerToggle.isToggled = true
                }
                RecordingState.ACTION_CHANGED -> RecordingMenu.refresh(binding.bar.menu)
                Constants.ACTION_SHIZUKU_CAPTURE_FAILED -> {
                    // Only a failed start that this screen asked for is handled
                    // here. A capture lost while running leaves a notification
                    // instead of a prompt.
                    val ours = awaitingShizukuStart
                    awaitingShizukuStart = false
                    if(!ours || !isRootless() || !SdkCheck.isQ ||
                        !intent.getBooleanExtra(Constants.EXTRA_SHIZUKU_FAILURE_DURING_STARTUP, false))
                        return
                    val reason = intent.getStringExtra(Constants.EXTRA_SHIZUKU_FAILURE_REASON) ?: ""
                    if (ShizukuCapture.fallbackAllowed()) {
                        toast(getString(R.string.capture_shizuku_failed_fallback_toast, reason))
                        requestCapturePermission(forceStandard = true)
                    }
                    else {
                        toast(getString(R.string.capture_shizuku_failed_toast, reason))
                        binding.powerToggle.isToggled = false
                    }
                }
            }
        }
    }

    /** Bottom-bar actions, shared with the classic layout's top-right menu. */
    @SuppressLint("BatteryLife")
    private fun handleMainMenu(itemId: Int): Boolean {
        return when (itemId) {

                R.id.action_blocklist -> {
                    if(!app.isEnhancedProcessing && isRoot()) {
                        showAlert(
                            R.string.enhanced_processing_feature_unavailable,
                            R.string.enhanced_processing_feature_unavailable_content
                        )
                    }
                    else
                        startActivity(Intent(this, BlocklistActivity::class.java))
                    true
                }
                R.id.action_presets -> {
                    if (presetDialogHost == null) {
                        Timber.d("Initialize preset dialog host")
                        presetDialogHost = FakePresetFragment.newInstance()
                        supportFragmentManager.beginTransaction()
                            .add(R.id.dsp_fragment_container, presetDialogHost!!)
                            .commitNow()
                    }
                    presetDialogHost?.pref?.refresh()

                    val dialogFragment = FileLibraryDialogFragment.newInstance("presets")
                    @Suppress("DEPRECATION")
                    dialogFragment.setTargetFragment(presetDialogHost, 0)
                    dialogFragment.show(supportFragmentManager, null)
                    true
                }
                R.id.action_record_processed -> {
                    if (SdkCheck.isQ && isRoot())
                        onRootRecordClicked()
                    else
                        RecordingMenu.onClick(this, SdkCheck.isQ && processorService is RootlessAudioProcessorService)
                    true
                }
                R.id.action_revert -> {
                    this.showYesNoAlert(
                        R.string.revert_confirmation_title,
                        R.string.revert_confirmation
                    ) {
                        if(it)
                            restoreDspSettings()
                    }
                    true
                }
                else -> false
        }
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        if (me.timschneeberger.rootlessjamesdsp.utils.V4aIconColors.isClassicLayout(this)) {
            // Inflated here, not by hand: the toolbar is the support action bar,
            // so the framework owns its menu and would wipe a manual inflate.
            menuInflater.inflate(R.menu.menu_main_classic, menu)
            return true
        }
        return super.onCreateOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java)); true
            }
            R.id.action_more -> {
                val anchorView = findViewById<android.view.View>(R.id.action_more) ?: binding.toolbar
                androidx.appcompat.widget.PopupMenu(this, anchorView).apply {
                    menuInflater.inflate(R.menu.menu_main_bottom, menu)
                    RecordingMenu.refresh(menu)
                    if (isPlugin() || (isRoot() && !app.isEnhancedProcessing))
                        menu.removeItem(R.id.action_blocklist)
                    setOnMenuItemClickListener { handleMainMenu(it.itemId) }
                }.show()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /**
     * Notified whenever power state changes. The processing service reports in
     * asynchronously (service bind, plus started/stopped broadcasts), so any UI
     * mirroring the FAB must observe rather than read once.
     */
    var onPowerStateChanged: ((Boolean) -> Unit)? = null

    /**
     * Classic layout replaces the power FAB with the master limiter switch.
     * Both drive the same code path (the switch just performs the FAB's click),
     * so permission handling and root/rootless branching stay in one place.
     */
    fun requestPowerToggle() {
        if (::binding.isInitialized) binding.powerToggle.performClick()
    }

    /**
     * Restored fragments run inside super.onCreate, before setContentView has
     * assigned [binding], so this must never assume the view exists.
     */
    val isPowerOn: Boolean
        get() = ::binding.isInitialized && binding.powerToggle.isToggled

    /**
     * Copies the bundled library files (impulse responses, DDC, scripts) when
     * this version has not done so yet. Off the main thread: it is up to
     * 494 files, and on a normal start there is nothing to do, so the
     * stored version is all that is checked. Files already there are not
     * touched unless [force] is set, so an update only adds new ones. A bundled
     * file deleted by hand therefore stays deleted until the next app update
     * or the repair button; it no longer comes back on every start.
     */
    private fun installAssetsInBackground(force: Boolean) {
        val version = BuildConfig.VERSION_CODE
        if (!force &&
            prefsVar.get<Int>(R.string.key_assets_installed_version) == version &&
            assets.hasPrivateAssetDirs(this))
            return

        val app = applicationContext
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val result = app.assets.installPrivateAssets(app, force)
            if (result.ok)
                app.setAssetsInstalledVersion(version)
            // The cards and the engine may already have read settings that
            // point at files that were not there yet (settings restored from
            // a backup or moved from another phone). Tell them to look again.
            if (result.copied > 0)
                app.announceAssetsInstalled()
        }.apply { name = "AssetInstall" }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        run {
            val crash = java.io.File(filesDir, "last_crash.txt")
            val nat = java.io.File(filesDir, "native_crash.txt")
            val crumb = java.io.File(filesDir, "breadcrumb.txt")
            if (crash.exists() || nat.exists()) {
                val txt = StringBuilder()
                if (crash.exists())
                    txt.append("=== LAST CRASH ===\n").append(crash.readText().take(6000))
                if (nat.exists())
                    txt.append("=== NATIVE CRASH ===\n").append(nat.readText().take(6000))
                if (crumb.exists())
                    txt.append("\n=== BREADCRUMBS ===\n")
                        .append(crumb.readLines().takeLast(30).joinToString("\n"))
                try {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("crashlog", txt.toString()))
                } catch (_: Exception) {}
                // Keep a durable copy before the one-shot files are cleared
                try {
                    val history = java.io.File(filesDir, "crash_history.txt")
                    if (nat.exists()) {
                        val previous = if (history.exists()) history.readText().takeLast(60000) else ""
                        history.writeText(previous + "\n===== native =====\n" + nat.readText())
                    }
                } catch (_: Exception) {}

                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Crash log (copied to clipboard)")
                    .setMessage(txt.toString().take(3500))
                    .setPositiveButton(android.R.string.ok) { _, _ -> crash.delete(); nat.delete() }
                    .setNeutralButton(R.string.crash_keep) { _, _ -> }
                    .setCancelable(true)
                    .show()
            }
        }

        savedInstanceState?.let {
            hasLoadFailed = it.getBoolean(STATE_LOAD_FAILED)
        }

        val firstBoot = prefsVar.get<Boolean>(R.string.key_first_boot)
        // The root build has no onboarding, which is what clears first_boot on
        // the rootless one. Left set, every start overwrote the bundled
        // scripts and files (edits included) and reset the translation
        // notice snooze. Nothing exists on a fresh install, so overwriting
        // only ever mattered to the rootless flow.
        if (firstBoot && isRoot())
            prefsVar.set(R.string.key_first_boot, false)
        installAssetsInBackground(force = firstBoot && !isRoot())

        mediaProjectionManager = getSystemService<MediaProjectionManager>()!!
        binding = ActivityDspMainBinding.inflate(layoutInflater)

        val check = applicationContext.check()
        if(check != 0) {
            toast("($check) Cannot launch application. Please re-download the latest version from the Google Play or the official GitHub project site.")
            Timber.e(UnsupportedOperationException("Launch error $check; package=${packageName}; app_name=${getAppName()}"))
            quitGracefully()
            return
        }

        // Setup views
        setContentView(binding.root)

        if (me.timschneeberger.rootlessjamesdsp.utils.V4aMode.isOn(this))
            title = "ViPER4Android FX"
        // Classic theme: title sits left, as in V4A and the modern RE port.
        // This must run after setContentView: binding is lateinit and is only
        // assigned during inflation, so touching it earlier crashes on launch.
        if (me.timschneeberger.rootlessjamesdsp.utils.V4aIconColors.isEnabled(this))
            binding.toolbar.isTitleCentered = false

        // Classic layout: header matches the background with a plain shadow and
        // never recolours on scroll; menus move to the top right (overflow dots
        // left of the settings cog); the bottom bar and its power FAB give way
        // to the master limiter switch, which becomes the power control.
        if (me.timschneeberger.rootlessjamesdsp.utils.V4aIconColors.isClassicLayout(this)) {
            val bg = android.util.TypedValue().also {
                theme.resolveAttribute(android.R.attr.colorBackground, it, true)
            }.data
            binding.appBarLayout.apply {
                isLiftOnScroll = false
                setBackgroundColor(bg)
                elevation = resources.displayMetrics.density * 4f
                setStateListAnimator(null)
            }
            binding.toolbar.setBackgroundColor(bg)
        }
        setSupportActionBar(binding.toolbar)

        actionBar?.setDisplayHomeAsUpEnabled(true)
        actionBar?.setHomeButtonEnabled(true)
        actionBar?.setDisplayShowTitleEnabled(true)
        binding.appBarLayout.statusBarForeground = MaterialShapeDrawable.createWithElevationOverlay(this)

        if(firstBoot) {
            // Set timer for translation notice (+30m)
            prefsVar.set(R.string.key_snooze_translation_notice, (System.currentTimeMillis() / 1000L) + 1800L)
        }

        // Load main fragment. On a recreate (theme change, returning from the
        // projection prompt, rotation) the FragmentManager already restored it -
        // replacing again would build every effect card a second time.
        val restored = supportFragmentManager
            .findFragmentById(R.id.dsp_fragment_container) as? DspFragment
        dspFragment = restored ?: DspFragment.newInstance()
        if(!hasLoadFailed) {
            if (restored == null)
                supportFragmentManager.beginTransaction()
                    .replace(R.id.dsp_fragment_container, dspFragment)
                    .commit()
        }
        else
            showLibraryLoadError()

        // Rootless: Check permissions and launch onboarding if required
        if(SdkCheck.isQ && isRootless() && (!hasDumpPermission() || !hasRecordPermission())) {
            Timber.i("Launching onboarding (first boot: $firstBoot)")

            startActivity(Intent(this, OnboardingActivity::class.java).apply {
                putExtra(OnboardingActivity.EXTRA_FIX_PERMS, !firstBoot)
            })
            this.finish()
            return
        }

        // Inflate bottom left menu
        val classicLayout = me.timschneeberger.rootlessjamesdsp.utils.V4aIconColors.isClassicLayout(this)
        if (classicLayout) {
            // Menus live in the top bar now (see onCreateOptionsMenu); the
            // bottom bar and power FAB give way to the classic footer.
            binding.bar.isVisible = false
            binding.powerToggle.isVisible = false
            binding.classicFooter.isVisible = true
            // Hosted here rather than reparented out of the scroll list:
            // moving a FragmentContainerView across hierarchies breaks on
            // recreate, which is exactly what a theme switch triggers.
            if (supportFragmentManager.findFragmentById(R.id.classic_footer) == null) {
                supportFragmentManager.beginTransaction()
                    .replace(R.id.classic_footer,
                        me.timschneeberger.rootlessjamesdsp.fragment.DeviceProfilesCardFragment.newInstance())
                    .commitAllowingStateLoss()
            }
        }
        menuInflater.inflate(R.menu.menu_main_bottom_left, binding.leftMenu.menu)
        binding.leftMenu.setOnMenuItemClickListener { arg0 ->
            if (arg0.itemId == R.id.action_settings) {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else
                false
        }

        // Inflate bottom right menu
        binding.bar.inflateMenu(R.menu.menu_main_bottom)
        RecordingMenu.refresh(binding.bar.menu)

        if(isPlugin() || (isRoot() && !app.isEnhancedProcessing))
            binding.bar.menu.removeItem(R.id.action_blocklist)

        binding.bar.setOnMenuItemClickListener { arg0 -> handleMainMenu(arg0.itemId) }


        IntentFilter(Constants.ACTION_SERVICE_STOPPED).apply {
            addAction(Constants.ACTION_SERVICE_STARTED)
            addAction(Constants.ACTION_SHIZUKU_CAPTURE_FAILED)
            addAction(Constants.ACTION_PRESET_LOADED)
            addAction(RecordingState.ACTION_CHANGED)
            registerLocalReceiver(broadcastReceiver, this)
        }
        registerLocalReceiver(processorMessageReceiver, IntentFilter(Constants.ACTION_PROCESSOR_MESSAGE))
        PendingRecordings.recoverInBackground(this)

        // Rootless: don't toggle on click, we handle that in the onClickListener
        // Every assignment to isToggled runs through the view's setter, so this
        // catches all of them, including the async service-bind and broadcast
        // paths that land after fragments have already been created.
        binding.powerToggle.setOnToggledListener(
            object : FloatingToggleButton.OnToggledListener {
                override fun onToggled(toggled: Boolean) {
                    onPowerStateChanged?.invoke(toggled)
                }
            })
        binding.powerToggle.toggleOnClick = false
        binding.powerToggle.setOnToggleClickListener(object : FloatingToggleButton.OnToggleClickListener{
            override fun onClick() {
                sdkAbove(Build.VERSION_CODES.R) {
                    binding.powerToggle.performHapticFeedback(
                        if(binding.powerToggle.isToggled)
                            HapticFeedbackConstants.CONFIRM
                        else
                            HapticFeedbackConstants.REJECT
                    )
                }

                if(SdkCheck.isQ && isRootless()) {
                    if (binding.powerToggle.isToggled) {
                        // Currently on, let's turn it off
                        awaitingShizukuStart = false
                        GlobalPower.stopRootless(this@MainActivity)
                        binding.powerToggle.isToggled = false
                    } else {
                        // Currently off, let's turn it on
                        requestCapturePermission()
                    }
                }
                else if (isRoot()) {
                    when(JamesDspRemoteEngine.isPluginInstalled()) {
                        // An older module still runs everything it knows.
                        JamesDspRemoteEngine.PluginState.Available,
                        JamesDspRemoteEngine.PluginState.Outdated -> {
                            binding.powerToggle.isToggled = !binding.powerToggle.isToggled
                            prefsApp.set(R.string.key_powered_on, binding.powerToggle.isToggled)
                        }
                        JamesDspRemoteEngine.PluginState.Unsupported -> {
                            toast(getString(R.string.version_mismatch_root_toast))
                        }
                        JamesDspRemoteEngine.PluginState.Unavailable -> {
                            toast(getString(
                                if (EffectHal.needsAidlModule(JamesDspRemoteEngine.PluginState.Unavailable, EffectHal.current))
                                    R.string.load_fail_aidl_toast
                                else
                                    R.string.load_fail_header
                            ))
                        }
                        JamesDspRemoteEngine.PluginState.Foreign -> {
                            toast(getString(R.string.foreign_engine_root_toast))
                        }
                    }
                }
                else if(isPlugin()) {
                    binding.powerToggle.isToggled = !binding.powerToggle.isToggled
                    prefsApp.set(R.string.key_powered_on, binding.powerToggle.isToggled)
                }
            }
        })

        if (SdkCheck.isQ && isRootless()) {
            capturePermissionLauncher = registerForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                if (result.resultCode == RESULT_OK && isRootless()) {
                    app.mediaProjectionStartIntent = result.data
                    binding.powerToggle.isToggled = true
                    RootlessAudioProcessorService.start(this, result.data)
                } else {
                    binding.powerToggle.isToggled = false
                }
            }
        }

        // Root: recording the processed sound takes the audio recording permission and the
        // screen capture consent, asked for when a recording is started
        if (SdkCheck.isQ && isRoot()) {
            recordPermissionLauncher = registerForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                if (granted) askRecordingCapture()
                else toast(getString(R.string.record_root_needs_microphone))
            }
            recordCaptureLauncher = registerForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                val data = result.data
                if (result.resultCode == RESULT_OK && data != null) {
                    try { RootRecordingService.start(this, data) }
                    catch (ex: Exception) {
                        Timber.e(ex, "Could not start the recording service")
                        toast(getString(R.string.record_failed_start))
                    }
                }
            }
        }

        // Rootless: request capture permission instantly, if redirected from onboarding
        if (SdkCheck.isQ && isRootless()) {
            if (intent.getBooleanExtra(EXTRA_FORCE_SHOW_CAPTURE_PROMPT, false)) {
                requestCapturePermission()
            }
        }

        // Root: show error if plugin unavailable
        if(isRoot()) {
            when(JamesDspRemoteEngine.isPluginInstalled()) {
                JamesDspRemoteEngine.PluginState.Unavailable -> showLibraryLoadError()
                // The module from before the last app update. It works, but
                // the newest cards are greyed until it is flashed again.
                JamesDspRemoteEngine.PluginState.Outdated -> toast(getString(R.string.outdated_engine_root_toast))
                // Someone else's engine sits behind our uuid, almost always
                // the stock JamesDSP module. It accepts the connection and
                // then ignores every parameter this fork adds without saying
                // so, which looks exactly like the app being broken.
                JamesDspRemoteEngine.PluginState.Foreign -> {
                    prefsApp.set(R.string.key_powered_on, false)
                    showYesNoAlert(
                        getString(R.string.foreign_engine_root),
                        getString(
                            if (EffectHal.current == EffectHal.Kind.AIDL) R.string.foreign_engine_root_description_aidl
                            else R.string.foreign_engine_root_description
                        )
                    ) {
                        if(it) {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(
                                "https://github.com/alienware377/RootlessViPER4Android/releases/latest")))
                        }
                    }
                }
                JamesDspRemoteEngine.PluginState.Unsupported -> {
                    prefsApp.set(R.string.key_powered_on, false)
                    showYesNoAlert(
                        getString(R.string.version_mismatch_root),
                        getString(R.string.version_mismatch_root_description)
                    ) {
                        if(it) {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://zackptg5.com/android.php")))
                        }
                    }
                }
                else -> {}
            }
        }

        /* Root: require battery optimizations turned off when legacy mode is disabled,
           otherwise, the service will be block from launching from background */
        if (isRoot() && !(application as MainApplication).isLegacyMode) {
            requestIgnoreBatteryOptimizations()
        }

        // Root: request notification permission on Android 13 because the onboarding is not used for root
        if (isRoot() && SdkCheck.isTiramisu) {
            runtimePermissionLauncher = registerForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { isGranted ->
                if (isGranted.all { it.value })
                    Timber.d("All requested runtime permissions granted")
            }
            runtimePermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }

        // Load initial preference states
        val initialPrefList = arrayOf(R.string.key_appearance_nav_hide, R.string.key_powered_on)
        for (pref in initialPrefList)
            this.onSharedPreferenceChanged(prefsApp.preferences, getString(pref))

        // Lets a running engine pick up anything written while no screen was open. A recreate
        // for a configuration change (rotation, theme change) has nothing new to say, and every
        // receiver scans all cards. A restore after the system dropped the screen in the
        // background does: the editors may have written settings since.
        if (!RecreationMemo.takeIsConfigChange(savedInstanceState != null))
            sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))

        if(isRoot() && app.isEnhancedProcessing) {
            if(!hasDumpPermission()) {
                Timber.e("Dump permission for enhanced processing lost")
                toast(getString(R.string.enhanced_processing_missing_perm))
                prefsApp.set(R.string.key_audioformat_enhanced_processing, false)
            }
            else {
                Timber.d("Launching service due to enhanced processing")
                RootAudioProcessorService.startServiceEnhanced(this)
            }
        }

        showAndroid15Alert()

        // New releases come from GitHub now, as a popup; the upstream update card stays hidden.
        GithubUpdater.schedule(this)

        // Handle potential incoming file intent
        if(intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { handleFileIntent(it) }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if(key == getString(R.string.key_appearance_nav_hide)) {
            binding.bar.hideOnScroll = prefsApp.get(R.string.key_appearance_nav_hide)
        }
        else if(key == getString(R.string.key_powered_on) && !hasLoadFailed && !isRootless()) {
            binding.powerToggle.isToggled = prefsApp.get(R.string.key_powered_on)
        }

        super.onSharedPreferenceChanged(sharedPreferences, key)
    }

    override fun onSaveInstanceState(outState: Bundle, outPersistentState: PersistableBundle) {
        super.onSaveInstanceState(outState, outPersistentState.apply {
            putBoolean(STATE_LOAD_FAILED, hasLoadFailed)
        })
    }

    override fun onStart() {
        super.onStart()
        bindProcessorService()
    }

    override fun onStop() {
        super.onStop()
        unbindProcessorService()
    }

    override fun onPause() {
        super.onPause()
        prefsVar.set(R.string.key_is_activity_active, false)
    }

    override fun onDestroy() {
        unregisterLocalReceiver(broadcastReceiver)
        unregisterLocalReceiver(processorMessageReceiver)

        try {
            if (processorService != null && processorServiceBound)
                unbindService(processorServiceConnection)
        }
        catch (_: Exception) {}

        processorService = null
        processorServiceBound = false

        prefsVar.set(R.string.key_is_activity_active, false)
        RecreationMemo.destroyed(isChangingConfigurations)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        prefsVar.set(R.string.key_is_activity_active, true)

        if(isRootless())
            binding.powerToggle.isToggled = processorService != null
    }

    private fun showAndroid15Alert() {
        if(!isRootless() || !SdkCheck.isVanillaIceCream)
            return

        if(!hasProjectMediaAppOp()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.android_15_screenshare_warning_title)
                .setMessage(R.string.android_15_screenshare_keyguard_warning)
                .setCancelable(false)
                .setPositiveButton(R.string.continue_action) { _, _ ->
                    startActivity(Intent(this, OnboardingActivity::class.java).apply {
                        putExtra(OnboardingActivity.EXTRA_FIX_PERMS, false)
                    })
                    this.finish()
                }
                .show()
            return
        }

        if(prefsVar.get<Boolean>(R.string.key_android15_screenrecord_restriction_seen))
            return

        val checkBox = CheckBox(this).apply {
            text = getString(R.string.never_show_warning_again)
            isChecked = false
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.android_15_screenshare_warning_title)
            .setMessage(R.string.android_15_screenshare_warning)
            .setView(
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 32, 48, 16)
                    addView(checkBox)
                }
            )
            .setPositiveButton(R.string.tutorial) { dialog, _ ->
                prefsVar.set(R.string.key_android15_screenrecord_restriction_seen, checkBox.isChecked)
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://youtu.be/rVM13aY2rwU?t=31")))
            }
            .setNegativeButton(R.string.close) { dialog, _ ->
                prefsVar.set(R.string.key_android15_screenrecord_restriction_seen, checkBox.isChecked)
                dialog.dismiss()
            }
            .show()
    }

    /** The rooted app's "Record processed audio": ask for what is missing, then start the service. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun onRootRecordClicked() {
        val engine = JamesDspRemoteEngine.isPluginInstalled()
        val processing = prefsApp.get<Boolean>(R.string.key_powered_on) &&
                (engine == JamesDspRemoteEngine.PluginState.Available || engine == JamesDspRemoteEngine.PluginState.Outdated)
        when (RootRecordingFlow.next(RecordingState.isActive, RootRecordingService.running, processing, hasRecordPermission())) {
            RootRecordingFlow.Step.STOP -> sendLocalBroadcast(Intent(RecordingState.ACTION_REQUEST_STOP))
            RootRecordingFlow.Step.WAIT -> {}
            RootRecordingFlow.Step.NEEDS_PROCESSING -> toast(getString(R.string.record_needs_processing))
            RootRecordingFlow.Step.ASK_MICROPHONE -> recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            RootRecordingFlow.Step.ASK_PROJECTION -> askRecordingCapture()
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun askRecordingCapture() {
        try {
            recordCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
        }
        catch (ex: ActivityNotFoundException) {
            toast(getString(R.string.error_projection_api_missing))
            Timber.e(ex)
        }
    }

    private fun showLibraryLoadError() {
        if(DEBUG_IGNORE_MISSING_LIBRARY)
            return

        hasLoadFailed = true

        supportFragmentManager
            .beginTransaction()
            .replace(R.id.dsp_fragment_container, LibraryLoadErrorFragment.newInstance())
            .commit()

        binding.powerToggle.isToggled = false
        binding.toolbar.isVisible = false
    }

    private fun bindProcessorService() {
        if (isRootless()) {
            sdkAbove(Build.VERSION_CODES.Q) {
                Intent(this, GlobalPower.serviceClass(this)).also { intent ->
                    val ret = bindService(intent, processorServiceConnection, 0)
                    // Service not active
                    if (!ret)
                        requestCapturePermission()
                }
            }
        }
        else if (isRoot()) {
            Intent(this, RootAudioProcessorService::class.java).also { intent ->
                bindService(intent, processorServiceConnection, 0)
            }
        }
    }

    private fun unbindProcessorService() {
        try {
            unbindService(processorServiceConnection)
        }
        catch (ex: IllegalArgumentException) {
            Timber.d("Failed to unbind service connection. Not registered?")
            Timber.i(ex)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun requestCapturePermission(forceStandard: Boolean = false) {
        if (GlobalPower.startIfGlobal(this)) return

        // Shizuku capture, if picked, needs no prompt at all
        if (!forceStandard && isRootless() && ShizukuCapture.isSelected()) {
            val state = ShizukuCapture.state()
            when (ShizukuCapturePolicy.startAction(state, ShizukuCapture.fallbackAllowed())) {
                ShizukuCapturePolicy.StartAction.UseShizuku -> {
                    binding.powerToggle.isToggled = true
                    awaitingShizukuStart = true
                    RootlessAudioProcessorService.startShizuku(this)
                    return
                }
                ShizukuCapturePolicy.StartAction.FallBackToStandard ->
                    toast(getString(R.string.capture_shizuku_failed_fallback_toast,
                        ShizukuCapture.describe(this, state)))
                ShizukuCapturePolicy.StartAction.GiveUp -> {
                    toast(getString(R.string.capture_shizuku_failed_toast,
                        ShizukuCapture.describe(this, state)))
                    binding.powerToggle.isToggled = false
                    return
                }
                ShizukuCapturePolicy.StartAction.UseStandard -> {}
            }
        }

        if(app.mediaProjectionStartIntent != null && isRootless() && !SdkCheck.isVanillaIceCream) {
            binding.powerToggle.isToggled = true
            RootlessAudioProcessorService.start(this, app.mediaProjectionStartIntent)
            return
        }
        try {
            capturePermissionLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
        }
        catch (ex: ActivityNotFoundException) {
            toast(getString(R.string.error_projection_api_missing))
            Timber.e(ex)
        }
    }

    private var processorMessageReceiver: BroadcastReceiver = object : BroadcastReceiver() {

        override fun onReceive(context: Context, intent: Intent) {
            when (ProcessorMessage.Type.fromInt(intent.getIntExtra(ProcessorMessage.TYPE, 0))) {
                ProcessorMessage.Type.VdcParseError -> {
                    makeSnackbar(getString(R.string.message_vdc_corrupt)).show()
                }
                ProcessorMessage.Type.ConvolverParseError -> {
                    when(ProcessorMessage.ConvolverErrorCode.fromInt(
                        intent.getIntExtra(ProcessorMessage.Param.ConvolverErrorCode.name, 0)
                    )) {
                        ProcessorMessage.ConvolverErrorCode.Corrupted -> R.string.message_irs_corrupt
                        ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid -> R.string.message_convolver_advimp_invalid
                        else -> null
                    }?.let {
                        makeSnackbar(getString(it)).show()
                    }
                }
                ProcessorMessage.Type.LiveprogOutput -> {}
                ProcessorMessage.Type.LiveprogExec -> {}
                ProcessorMessage.Type.LiveprogResult -> {
                    val ret = intent.getIntExtra(ProcessorMessage.Param.LiveprogResultCode.name, 1)
                    if(ret <= 0)
                    {
                        val msg = JamesDspWrapper.eelErrorCodeToString(ret)
                        // Up to four cards run scripts, so name the one that failed.
                        val file = intent.getStringExtra(ProcessorMessage.Param.LiveprogFileId.name)
                        val detail = if (file.isNullOrBlank()) msg else "$file: $msg"
                        makeSnackbar(getString(R.string.message_liveprog_compile_fail) + " ($detail)").show()
                    }
                }
                else -> {}
            }
        }
    }

    private fun handleFileIntent(uri: Uri) {
        val name = StorageUtils.queryName(this, uri)
        if (name == null) {
            toast(getString(R.string.intent_import_error_file_uri))
            return
        }

        val choices = arrayOf<CharSequence>(
            getString(R.string.intent_import_mode_add),
            getString(R.string.intent_import_mode_select)
        )

        val titleRes: Int?
        val subDir: String?
        var namespace: String? = null
        var key: Int? = null
        var keyEnable: Int? = null
        when {
            name.endsWith(".tar") -> {
                // Validate presets
                StorageUtils.openInputStreamSafe(this, uri)?.use {
                    if (!Preset.validate(it)) {
                        Timber.e("File rejected due to invalid content")
                        showAlert(R.string.filelibrary_corrupted_title,
                            R.string.filelibrary_corrupted)
                        return
                    }
                }

                titleRes = R.string.intent_import_preset
                subDir = "Presets"
            }
            name.endsWith(".eel") -> {
                titleRes = R.string.intent_import_liveprog
                subDir = "Liveprog"
                namespace = Constants.PREF_LIVEPROG
                key = R.string.key_liveprog_file
                keyEnable = R.string.key_liveprog_enable
            }
            name.endsWith(".vdc") -> {
                titleRes = R.string.intent_import_vdc
                subDir = "DDC"
                namespace = Constants.PREF_DDC
                key = R.string.key_ddc_file
                keyEnable = R.string.key_ddc_enable
            }
            name.endsWith(".irs") || name.endsWith(".wav") -> {
                titleRes = R.string.intent_import_irs
                subDir = "Convolver"
                namespace = Constants.PREF_CONVOLVER
                key = R.string.key_convolver_file
                keyEnable = R.string.key_convolver_enable
            }
            else -> return
        }

        showSingleChoiceAlert(titleRes, choices, -1) { idx ->
            idx ?: return@showSingleChoiceAlert
            if (idx < 0 || idx > 1)
                return@showSingleChoiceAlert

            val file = StorageUtils.importFile(
                this,
                File(getExternalFilesDir(null), subDir).absolutePath,
                uri
            )

            if (file == null) {
                Timber.w("Failed to import file '$uri'")
                makeSnackbar(getString(R.string.intent_import_fail, name)).show()
                return@showSingleChoiceAlert
            }

            when (idx) {
                0 -> makeSnackbar(getString(R.string.intent_import_success, name)).show()
                1 -> {
                    CoroutineScope(Dispatchers.Default).launch {
                        delay(250L)

                        if (name.endsWith(".tar")) {
                            try {
                                StorageUtils.openInputStreamSafe(this@MainActivity, uri)?.use {
                                    Preset.load(this@MainActivity, it)
                                }
                            }
                            catch (ex: Exception) {
                                showAlert(getString(R.string.filelibrary_corrupted_title), ex.localizedMessage ?: "")
                            }
                        }
                        else if (namespace != null && key != null && keyEnable != null)
                            @Suppress("DEPRECATION")
                            getSharedPreferences(namespace, MODE_MULTI_PROCESS)
                                .edit()
                                .putBoolean(getString(keyEnable), true)
                                .putString(getString(key), file.absolutePath)
                                .apply()

                        delay(250L)
                        broadcastPresetLoadEvent()

                        makeSnackbar(getString(R.string.intent_import_select_success, name)).show()
                    }
                }
            }
        }
    }

    private fun makeSnackbar(text: String, duration: Int = Snackbar.LENGTH_SHORT): Snackbar {
        return Snackbar.make(findViewById(android.R.id.content), text, duration)
    }

    private fun quitGracefully() {
        CrashlyticsImpl.sendUnsentReports()
        Handler(Looper.getMainLooper()).postDelayed({ finishAndRemoveTask() }, 2000)
    }

    class FakePresetFragment : Fragment(), TargetFragment {
        val pref by lazy {
            FileLibraryPreference(requireContext(), null).apply {
                this.type = "Presets"
                this.key = "presets"
            }
        }

        @Suppress("UNCHECKED_CAST")
        override fun <T : Preference?> findPreference(key: CharSequence): T? {
            return pref as? T
        }

        companion object {
            fun newInstance() = FakePresetFragment()
        }
    }

    private var presetDialogHost: FakePresetFragment? = null

    companion object {
        const val EXTRA_FORCE_SHOW_CAPTURE_PROMPT = "ForceShowCapturePrompt"

        private val DEBUG_IGNORE_MISSING_LIBRARY = BuildConfig.DEBUG
        private const val STATE_LOAD_FAILED = "LoadFailed"
    }
}