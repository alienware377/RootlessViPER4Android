package me.timschneeberger.rootlessjamesdsp.fragment

import android.animation.LayoutTransition
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Filter
import android.widget.Filterable
import android.widget.ListAdapter
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.FileProvider
import androidx.core.content.getSystemService
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.preference.DialogPreference.TargetFragment
import androidx.preference.ListPreferenceDialogFragmentCompat
import androidx.preference.Preference
import com.google.android.material.chip.Chip
import kotlinx.coroutines.*
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.LiveprogEditorActivity
import me.timschneeberger.rootlessjamesdsp.databinding.DialogFilelibraryBinding
import me.timschneeberger.rootlessjamesdsp.interop.JdspImpResToolbox
import me.timschneeberger.rootlessjamesdsp.liveprog.EelParser
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.FileLibraryLayout
import me.timschneeberger.rootlessjamesdsp.utils.LiveprogSlots
import me.timschneeberger.rootlessjamesdsp.utils.ProfilePresets
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showInputAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.storage.StorageUtils
import timber.log.Timber
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt


class FileLibraryDialogFragment : ListPreferenceDialogFragmentCompat(), TargetFragment {

    private val fileLibPreference by lazy {
        preference as FileLibraryPreference
    }

    private var clickedEntryValue: CharSequence? = null
    private lateinit var dialog: AlertDialog
    private lateinit var importLauncher: ActivityResultLauncher<Intent>
    private lateinit var binding: DialogFilelibraryBinding

    private var scriptScan: Job? = null
    private var currentTag: String? = null
    /** Multi-select is offered only by the first Liveprog card. */
    private val isSlotHost by lazy {
        fileLibPreference.isLiveprog() &&
            fileLibPreference.key == getString(R.string.key_liveprog_file)
    }
    /** Liveprog always picks several scripts at once; other libraries don't. */
    private val multiMode get() = isSlotHost
    private var currentTagScripts: List<String>? = null

    /** Convolver and DDC libraries get search, custom sorting, hiding and groups. */
    private val libEditable by lazy {
        fileLibPreference.isIrs() || fileLibPreference.isVdc() || fileLibPreference.isPreset()
    }
    private val libLayout by lazy { FileLibraryLayout(requireContext(), fileLibPreference.key) }
    private var libEditMode = false
    private var libSearch = ""
    private var revealStartY = -1f

    /** Created on first use; closed with the dialog so its pickers go with it. */
    private var downloadFlow: LibraryDownloadFlow? = null

    /** Take just the card arrangement from a preset, leaving settings alone. */
    private fun applyLayoutFrom(name: String, path: String) {
        try {
            val applied = Preset.loadLayoutOnly(
                requireContext(), java.io.FileInputStream(File(path)))
            requireContext().toast(getString(
                if (applied) R.string.filelibrary_preset_layout_applied
                else R.string.filelibrary_preset_no_layout, name))
        }
        catch (ex: Exception) {
            Timber.e(ex, "Failed to apply layout from $name")
            requireContext().showAlert(
                getString(R.string.filelibrary_corrupted_title),
                ex.localizedMessage ?: getString(R.string.filelibrary_preset_load_failed, name))
        }
    }

    /**
     * Unpack a preset over the current settings and say so.
     *
     * Failure has to be visible: the archive can be a backup rather than a
     * preset, or too new for this build, and load() signals all of that by
     * throwing. Swallowing it would look identical to a preset that simply
     * changed nothing.
     */
    private fun loadPreset(entry: Entry) {
        try {
            Preset(File(entry.value.toString()).name).load()
            requireContext().toast(getString(R.string.filelibrary_preset_loaded, entry.name))
        }
        catch (ex: Exception) {
            Timber.e(ex, "Failed to load preset ${entry.name}")
            requireContext().showAlert(
                getString(R.string.filelibrary_corrupted_title),
                ex.localizedMessage ?: getString(R.string.filelibrary_preset_load_failed, entry.name))
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        dialog = super.onCreateDialog(savedInstanceState) as AlertDialog
        // Workaround to prevent the button from closing the dialog
        dialog.setOnShowListener {
            if (multiMode)
                binding.multiSelectHint.isVisible = true

            if(fileLibPreference.isPreset() && dialog.listView.adapter.isEmpty) {
                requireContext().toast(getString(R.string.filelibrary_no_presets))
            }

            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                if(fileLibPreference.isPreset()) {
                    val popupMenu = PopupMenu(requireContext(), it)
                    popupMenu.menuInflater.inflate(R.menu.menu_filelibrary_add_context, popupMenu.menu)

                    popupMenu.setOnMenuItemClickListener { menuItem ->
                        when (menuItem.itemId) {
                            R.id.preset_import -> { import() }
                            R.id.preset_new -> {
                                showFileNamePrompt(
                                    R.string.filelibrary_context_new_preset_long,
                                    Preset("Untitled.tar").file(),
                                    autofill = false,
                                    allowOverwrite = true
                                ) { file ->
                                    val overwritten = file.exists()
                                    val success = Preset(file.name).save()
                                    if(overwritten && success)
                                        requireContext().toast(getString(R.string.filelibrary_preset_overwritten, file.nameWithoutExtension))
                                    else if(!overwritten && success)
                                        requireContext().toast(getString(R.string.filelibrary_preset_created, file.nameWithoutExtension))
                                    else
                                        requireContext().toast(getString(R.string.filelibrary_preset_save_failed))

                                    refresh()
                                }
                            }
                        }
                        true
                    }
                    popupMenu.show()
                }
                else if (libEditable && !fileLibPreference.isPreset()) {
                    val popup = PopupMenu(requireContext(), it)
                    popup.menu.add(0, 1, 0, R.string.action_import)
                    popup.menu.add(0, 2, 1, R.string.filelib_download_more)
                    popup.setOnMenuItemClickListener { mi ->
                        when (mi.itemId) { 1 -> import(); 2 -> showDownloadSources() }
                        true
                    }
                    popup.show()
                }
                else
                    import()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isVisible = false

            if (libEditable) setupLibraryBar()

            if (multiMode) {
                // Numbered badges replace the single-choice radio buttons
                dialog.listView.choiceMode = android.widget.ListView.CHOICE_MODE_NONE
            }

            // In multi mode a tap assigns/frees a slot and the dialog stays open
            dialog.listView.setOnItemClickListener { _, _, position, _ ->
                if (libEditMode) return@setOnItemClickListener
                val entry = dialog.listView.adapter.getItem(position) as Entry
                if (entry.isHeader) return@setOnItemClickListener
                if (multiMode) {
                    val assigned = LiveprogSlots.toggle(requireContext(), entry.value.toString())
                    if (assigned < 0 &&
                        LiveprogSlots.slotNumberOf(requireContext(), entry.value.toString()) == null &&
                        LiveprogSlots.read(requireContext()).none { it.isBlank() }) {
                        requireContext().toast(getString(R.string.liveprog_multi_full))
                    }
                    (dialog.listView.adapter as? ListItemAdapter)?.notifyDataSetChanged()
                    // Keep this preference in step with slot 1 so its summary
                    // doesn't keep showing the previously chosen script.
                    val slot1 = LiveprogSlots.read(requireContext())[0]
                    if (fileLibPreference.value != slot1) {
                        if (fileLibPreference.callChangeListener(slot1))
                            fileLibPreference.value = slot1
                    }
                    notifySlotsChanged()
                }
                else {
                    // Presets load from here: this listener replaces the one
                    // AlertController wires up from builder.setAdapter.
                    if (fileLibPreference.isPreset())
                        loadPreset(entry)
                    clickedEntryValue = entry.value
                    onDialogClosed(true)
                    dialog.dismiss()
                }
            }
        }

        dialog.listView.setOnItemLongClickListener {
                _, view, position, _ ->
            if (libEditMode) return@setOnItemLongClickListener true
            val item = dialog.listView.adapter.getItem(position) as Entry
            if (item.isHeader) return@setOnItemLongClickListener true
            val name = item.name
            val path = FileLibraryPreference.createFullPathCompat(requireContext(), item.value.toString())

            val popupMenu = PopupMenu(requireContext(), view)
            popupMenu.menuInflater.inflate(R.menu.menu_filelibrary_context, popupMenu.menu)
            popupMenu.menu.findItem(R.id.duplicate_selection).isVisible =
                fileLibPreference.isLiveprog() || fileLibPreference.isPreset()
            // Loading a preset deliberately leaves the card arrangement alone,
            // so taking it is offered separately and only where it exists.
            popupMenu.menu.findItem(R.id.apply_layout_selection).isVisible =
                fileLibPreference.isPreset()
            popupMenu.menu.findItem(R.id.edit_selection).isVisible = fileLibPreference.isLiveprog()
            popupMenu.menu.findItem(R.id.overwrite_selection).isVisible = fileLibPreference.isPreset()
            popupMenu.menu.findItem(R.id.resample_selection).isVisible = fileLibPreference.isIrs()

            popupMenu.setOnMenuItemClickListener { menuItem ->
                val selectedFile = File(path.toString())
                when (menuItem.itemId) {
                    R.id.resample_selection -> {
                        if(fileLibPreference.isIrs()) {
                            var targetRate = (requireActivity().application as MainApplication).engineSampleRate.roundToInt()
                            if (targetRate <= 0) {
                                targetRate = requireContext().getSystemService<AudioManager>()
                                    ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                                    ?.let { str -> Integer.parseInt(str).takeUnless { it == 0 } } ?: 48000
                                Timber.w("resample: engine sample rate is zero, using HAL rate instead")
                            }

                            Timber.d("resample: Resampling ${selectedFile.name} to ${targetRate}Hz")

                            CoroutineScope(Dispatchers.IO).launch {
                                val newName = JdspImpResToolbox.OfflineAudioResample(
                                    (selectedFile.absoluteFile.parentFile?.absolutePath + "/"),
                                    selectedFile.name,
                                    targetRate
                                )

                                withContext(Dispatchers.Main) {
                                    try {
                                        if (newName == "Invalid")
                                            requireContext().toast(getString(R.string.filelibrary_resample_failed))
                                        else
                                            requireContext().toast(getString(R.string.filelibrary_resample_complete,
                                                targetRate))
                                        refresh()
                                    }
                                    catch (_: IllegalStateException) {
                                        // Context may not be attached to fragment at this point
                                    }
                                }
                            }
                        }
                        refresh()
                    }
                    R.id.overwrite_selection -> {
                        if(fileLibPreference.isPreset()) {
                            if(Preset(selectedFile.name).save())
                                requireContext().toast(getString(R.string.filelibrary_preset_overwritten, name))
                            else
                                requireContext().toast(getString(R.string.filelibrary_preset_save_failed))
                        }
                        refresh()
                    }
                    R.id.edit_selection -> {
                        if(fileLibPreference.isLiveprog()) {
                            val intent = Intent(requireContext(), LiveprogEditorActivity::class.java)
                            intent.putExtra(LiveprogEditorActivity.EXTRA_TARGET_FILE, selectedFile.absolutePath)
                            startActivity(intent)
                        }
                        dismiss()
                    }
                    R.id.rename_selection -> {
                        showFileNamePrompt(
                            R.string.filelibrary_context_rename,
                            selectedFile,
                            autofill = true,
                            allowOverwrite = false
                        ) {
                            // Outputs linked to this preset follow it to the new name
                            if (selectedFile.renameTo(it) && fileLibPreference.isPreset())
                                ProfilePresets.renamed(selectedFile.name, it.name)
                            requireContext().toast(getString(R.string.filelibrary_renamed, it.nameWithoutExtension))
                            refresh()
                        }
                    }
                    R.id.delete_selection -> {
                        if (selectedFile.delete() && fileLibPreference.isPreset())
                            ProfilePresets.removed(requireContext(), selectedFile.name)
                        requireContext().toast(getString(R.string.filelibrary_deleted, name))
                        refresh()

                        // If this file was active, we need to reset the selection to null
                        if (fileLibPreference.callChangeListener("")) {
                            fileLibPreference.value = ""
                        }
                    }
                    R.id.duplicate_selection -> {
                        showFileNamePrompt(
                            R.string.filelibrary_context_duplicate,
                            selectedFile,
                            autofill = true,
                            allowOverwrite = false
                        ) {
                            selectedFile.copyTo(it)
                            refresh()
                        }
                    }
                    R.id.apply_layout_selection -> {
                        applyLayoutFrom(name.toString(), path)
                    }
                    R.id.share_selection -> {
                        val uri = FileProvider.getUriForFile(
                            requireContext(),
                            BuildConfig.APPLICATION_ID + ".file_library_provider",
                            selectedFile
                        )
                        val shareIntent = Intent(Intent.ACTION_SEND)
                        shareIntent.putExtra(Intent.EXTRA_STREAM, uri)
                        shareIntent.flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                        shareIntent.type = "application/octet-stream"
                        startActivity(Intent.createChooser(shareIntent, getString(R.string.filelibrary_context_share)))
                    }
                }
                true
            }
            popupMenu.show()
            true
        }

        refreshSelection()

        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        importLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK)
                return@registerForActivityResult

            result?.data?.data?.let { uri ->
                val ctx = requireContext()
                val correctType = fileLibPreference.hasCorrectExtension(
                    StorageUtils.queryName(
                        ctx,
                        uri
                    ) ?: "INVALID"
                )
                if(!correctType)
                {
                    ctx.showAlert(R.string.filelibrary_unsupported_format_title,
                        R.string.filelibrary_unsupported_format)
                    return@let
                }

                // The engine refuses a head set over this size, so do not copy one in.
                val maxBytes = if (fileLibPreference.isSofa()) FileLibraryPreference.SOFA_MAX_BYTES
                    else Long.MAX_VALUE
                if ((StorageUtils.querySize(ctx, uri) ?: 0L) > maxBytes) {
                    ctx.showAlert(R.string.filelibrary_too_big_title, R.string.filelibrary_sofa_too_big)
                    return@let
                }

                // Off the main thread: a head set can be tens of megabytes, or
                // stream from a cloud provider, and copying it there froze the
                // dialog.
                val dir = fileLibPreference.directory?.absolutePath ?: ""
                lifecycleScope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        val valid = StorageUtils.openInputStreamSafe(ctx, uri)?.use {
                            fileLibPreference.hasValidContent(it)
                        } ?: true
                        if (!valid) null
                        else StorageUtils.importFile(ctx, dir, uri, maxBytes)
                    }
                    when (outcome) {
                        null -> {
                            Timber.e("File rejected due to invalid content")
                            ctx.showAlert(R.string.filelibrary_corrupted_title,
                                R.string.filelibrary_corrupted)
                        }
                        StorageUtils.Import.TooBig ->
                            ctx.showAlert(R.string.filelibrary_too_big_title, R.string.filelibrary_sofa_too_big)
                        StorageUtils.Import.Failed -> Timber.e("Failed to import file")
                        is StorageUtils.Import.Ok -> {
                            delay(150L)
                            refresh()
                        }
                    }
                }
            }
        }

        return super.onCreateView(inflater, container, savedInstanceState)
    }

    /**
     * The bundled files can finish copying while this list is open (first
     * start after an install or update); show them when they land.
     */
    private val assetsInstalledReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (::dialog.isInitialized && dialog.isShowing && ::binding.isInitialized)
                refresh()
        }
    }

    override fun onStart() {
        super.onStart()
        requireContext().registerLocalReceiver(
            assetsInstalledReceiver,
            android.content.IntentFilter(Constants.ACTION_ASSETS_INSTALLED)
        )
    }

    override fun onStop() {
        requireContext().unregisterLocalReceiver(assetsInstalledReceiver)
        super.onStop()
    }

    // A rotation destroys the library dialog without calling onDialogClosed,
    // and the download dialogs belong to the old screen, so close them here too
    override fun onDestroy() {
        scriptScan?.cancel()
        downloadFlow?.close()
        downloadFlow = null
        super.onDestroy()
    }

    override fun onDialogClosed(positiveResult: Boolean) {
        scriptScan?.cancel()
        downloadFlow?.close()
        downloadFlow = null

        if (positiveResult && !clickedEntryValue.isNullOrEmpty()) {
            val value = clickedEntryValue.toString()

            if (fileLibPreference.callChangeListener(value)) {
                fileLibPreference.value = value
            }
        }
    }

    private fun showFileNamePrompt(
        @StringRes title: Int,
        selectedFile: File,
        autofill: Boolean,
        allowOverwrite: Boolean,
        callback: (File) -> Unit,
    ) {
        requireContext().showInputAlert(
            layoutInflater,
            title,
            R.string.filelibrary_new_file_name,
            if (autofill) selectedFile.nameWithoutExtension else "",
            false,
            null
        ) {
            if (it != null) {
                val newFile =
                    File(selectedFile.absoluteFile.parentFile!!.absolutePath + File.separator + it + "." + selectedFile.extension)
                if (newFile.exists() && !allowOverwrite) {
                    requireContext().toast(getString(R.string.filelibrary_file_exists))
                    return@showInputAlert
                }
                callback.invoke(newFile)
            }
        }
    }

    /** Tells the DSP screen to add/remove the extra Liveprog cards. */
    private fun notifySlotsChanged() {
        requireContext().sendLocalBroadcast(Intent(Constants.ACTION_LIVEPROG_SLOTS_CHANGED))
    }

    private fun refresh() {
        fileLibPreference.refresh()
        showList()
    }

    /** Builds the list again from the file list already read. */
    private fun showList() {
        dialog.listView.adapter = createAdapter()

        onTagClicked(currentTag, currentTagScripts)
        refreshSelection()
    }

    private fun refreshSelection() {
        if (fileLibPreference.isPreset())
            return

        val selectedIndex = (dialog.listView.adapter as? ListItemAdapter)?.indexOf(fileLibPreference.value) ?: -1
        if (selectedIndex >= 0) {
            dialog.listView.setItemChecked(selectedIndex, true)
            dialog.listView.setSelection(selectedIndex)
        }
        else {
            dialog.listView.setItemChecked(-1, true)
        }
    }

    private fun onTagClicked(tag: String?, scripts: List<String>?) {
        currentTag = tag
        currentTagScripts = scripts
        Timber.e(tag)
        Timber.e(scripts?.joinToString(";"))

        (dialog.listView.adapter as Filterable).filter.filter(scripts?.joinToString(";"))
    }

    private fun scanScriptMetadata() {
        if(!fileLibPreference.isLiveprog())
            return

        val ctx = context ?: return
        val paths = fileLibPreference.entryValues.map { it.toString() }
        binding.tags.removeAllViews()

        scriptScan?.cancel()
        scriptScan = lifecycleScope.launch {
            val untaggedScripts = mutableListOf<String>()
            val foundTags = mutableMapOf<String /* tag */, MutableList<String> /* scripts */>()

            // Only the file reads and the parsing run here; views are touched
            // on the main thread below.
            withContext(Dispatchers.IO) {
                val eelParser = EelParser()
                paths.forEach { path ->
                    val scripts = scriptTags(
                        eelParser, FileLibraryPreference.createFullPathCompat(ctx, path))
                    val fileName = scripts.fileName ?: return@forEach

                    if(scripts.tags.isEmpty())
                        untaggedScripts.add(fileName)
                    scripts.tags.forEach { tag ->
                        val prettyfied = tag.lowercase()
                            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
                            .run { if(length <= 3) uppercase() else this }

                        if (foundTags.containsKey(prettyfied))
                            foundTags[prettyfied]?.add(fileName)
                        else
                            foundTags[prettyfied] = mutableListOf(fileName)
                    }
                }
            }

            if(untaggedScripts.isNotEmpty())
                foundTags["Untagged"] = ((foundTags["Untagged"] ?: listOf()) + untaggedScripts).toMutableList()

            if (!::dialog.isInitialized)
                return@launch
            val sorted = foundTags.entries
                .sortedWith(compareByDescending<Map.Entry<String, List<String>>> { it.value.size }
                    .thenBy { it.key })

            for((tag, scripts) in sorted) {
                binding.tags.addView(Chip(dialog.context, null,
                    com.google.android.material.R.style.Widget_Material3_Chip_Assist_Elevated)
                    .apply {
                        text = tag
                        isCheckable = true
                        setOnClickListener { if(isChecked) onTagClicked(tag, scripts) }
                    })
            }
            binding.tags.setOnCheckedStateChangeListener { _, checkedIds ->
                if(checkedIds.isEmpty())
                    onTagClicked(null, null)
            }
        }
    }

    /** What a script is called and tagged, read again only when the file changed. */
    private fun scriptTags(parser: EelParser, fullPath: String): ScriptTags {
        val file = File(fullPath)
        val stamp = file.lastModified() to file.length()
        scriptTagCache[fullPath]?.takeIf { it.stamp == stamp }?.let { return it }

        if (!parser.load(fullPath, force = true, skipProperties = true))
            return ScriptTags(stamp, null, emptyList())
        return ScriptTags(stamp, parser.fileName, parser.tags).also {
            scriptTagCache[fullPath] = it
        }
    }

    @SuppressLint("PrivateResource")
    private fun createAdapter(): ListAdapter {
        val raw = fileLibPreference.entries.zip(fileLibPreference.entryValues) {
                a, b -> Entry(a, b)
        }
        val entries =
            if (!libEditable) raw.toTypedArray()
            else {
                libLayout.sync(raw.map { it.name.toString() })
                val byName = raw.associateBy { it.name.toString() }
                val q = libSearch.trim().lowercase(Locale.getDefault())
                val out = mutableListOf<Entry>()
                libLayout.tokens.forEach { token ->
                    if (libLayout.isHeader(token)) {
                        if (q.isEmpty()) out.add(Entry(libLayout.headerName(token), "", isHeader = true))
                    } else if (!libLayout.hidden.contains(token) &&
                        (q.isEmpty() || token.lowercase(Locale.getDefault()).contains(q))) {
                        byName[token]?.let { out.add(it) }
                    }
                }
                // Drop headers that ended up with nothing under them
                val cleaned = mutableListOf<Entry>()
                out.forEachIndexed { i, e ->
                    if (e.isHeader && (i + 1 >= out.size || out[i + 1].isHeader)) return@forEachIndexed
                    cleaned.add(e)
                }
                cleaned.toTypedArray()
            }
        return ListItemAdapter(
            requireContext(),
            if (fileLibPreference.isPreset()) R.layout.item_preset_list
            else if (multiMode) R.layout.item_liveprog_multi
            else com.google.android.material.R.layout.select_dialog_singlechoice_material,
            android.R.id.text1,
            entries,
            fileLibPreference.isLiveprog()
        ) {
            refreshSelection()
        }
    }

    override fun onPrepareDialogBuilder(builder: AlertDialog.Builder) {
        super.onPrepareDialogBuilder(builder)
        binding = DialogFilelibraryBinding.inflate(layoutInflater)
        binding.tags.isSingleSelection = true
        binding.tags.layoutTransition = LayoutTransition().apply {
            enableTransitionType(LayoutTransition.CHANGING)
        }
        binding.root.layoutTransition = LayoutTransition().apply {
            enableTransitionType(LayoutTransition.CHANGING)
        }

        builder.setView(binding.root)
        builder.setNeutralButton(getString(R.string.action_import)) { _, _ -> }

        if(fileLibPreference.isPreset()) {
            builder.setNeutralButton(getString(R.string.add)) { _, _ -> }
            builder.setNegativeButton(getString(R.string.close)) { _, _ -> }
            builder.setTitle(getString(R.string.action_presets))
        }

        builder.setAdapter(createAdapter()) { _, position ->
            // Normally unreachable, since the listener set in setOnShowListener
            // replaces this one. Shares loadPreset with it.
            val item = dialog.listView.adapter.getItem(position) as Entry

            if(fileLibPreference.isPreset())
                loadPreset(item)

            clickedEntryValue = item.value

            // Simulate positive button press and dismiss
            this.onClick(dialog, DialogInterface.BUTTON_POSITIVE)
            dialog.dismiss()
        }

        scanScriptMetadata()
    }

    private fun import() {
        try {
            importLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            })
        }
        catch(ex: Exception) {
            Timber.e("No activity found")
            Timber.i(ex)
            requireContext().toast(R.string.no_activity_found)
        }
    }


    // ================= library search / edit / download (IRS + DDC) =========

    @SuppressLint("ClickableViewAccessibility")
    private fun setupLibraryBar() {
        binding.libEditToggle.setOnClickListener { toggleLibEdit() }
        binding.libSearchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                libSearch = e?.toString() ?: ""
                // The files did not change, only what is shown of them
                if (!libEditMode) showList()
            }
        })
        binding.libHideAll.setOnClickListener {
            libLayout.setAllHidden(libLayout.tokens.filter { !libLayout.isHeader(it) }, true)
            refreshEditList()
        }
        binding.libShowAll.setOnClickListener {
            libLayout.setAllHidden(libLayout.tokens.filter { !libLayout.isHeader(it) }, false)
            refreshEditList()
        }
        binding.libAddGroup.setOnClickListener {
            requireContext().showInputAlert(
                layoutInflater, R.string.effect_group_add, R.string.effect_group_add, "", false, null
            ) { name ->
                if (!name.isNullOrBlank()) { libLayout.addGroup(name.trim()); refreshEditList() }
            }
        }
        // Pulling down while already at the top reveals the search bar,
        // matching the main page.
        dialog.listView.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> revealStartY = ev.y
                android.view.MotionEvent.ACTION_MOVE -> {
                    val atTop = dialog.listView.firstVisiblePosition == 0 &&
                        (dialog.listView.getChildAt(0)?.top ?: 0) >= 0
                    if (atTop && !binding.libSearchBar.isVisible &&
                        revealStartY >= 0 && ev.y - revealStartY > 90) {
                        binding.libSearchBar.isVisible = true
                    }
                }
            }
            false
        }
    }

    private fun toggleLibEdit() {
        libEditMode = !libEditMode
        binding.libEditToggle.setImageResource(
            if (libEditMode) R.drawable.ic_twotone_check_24dp else R.drawable.ic_twotone_edit_24dp)
        binding.libSearchBar.isVisible = true
        binding.libEditActions.isVisible = libEditMode
        binding.libSearchInput.isEnabled = !libEditMode
        if (libEditMode) {
            dialog.listView.choiceMode = android.widget.ListView.CHOICE_MODE_NONE
            refreshEditList()
        } else {
            dialog.listView.choiceMode = android.widget.ListView.CHOICE_MODE_SINGLE
            refresh()
        }
    }

    private fun refreshEditList() {
        dialog.listView.adapter = LibEditAdapter()
    }

    /** Every token (headers + files, hidden included) with move/hide/group controls. */
    private inner class LibEditAdapter : android.widget.BaseAdapter() {
        private val tokens get() = libLayout.tokens
        override fun getCount() = tokens.size
        override fun getItem(position: Int) = tokens[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView
                ?: layoutInflater.inflate(R.layout.item_filelib_edit, parent, false)
            val token = tokens[position]
            val isHeader = libLayout.isHeader(token)
            val name = row.findViewById<TextView>(R.id.edit_name)
            val eye = row.findViewById<android.widget.ImageButton>(R.id.edit_eye)
            val more = row.findViewById<android.widget.ImageButton>(R.id.edit_more)

            name.text = if (isHeader) libLayout.headerName(token) else token
            name.setTypeface(null, if (isHeader) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            val hidden = !isHeader && libLayout.hidden.contains(token)
            name.alpha = if (hidden) 0.4f else 1f

            row.findViewById<View>(R.id.edit_up).setOnClickListener {
                libLayout.move(token, up = true); notifyDataSetChanged()
            }
            row.findViewById<View>(R.id.edit_down).setOnClickListener {
                libLayout.move(token, up = false); notifyDataSetChanged()
            }
            eye.isVisible = !isHeader
            eye.setImageResource(
                if (hidden) R.drawable.ic_twotone_visibility_off_24dp
                else R.drawable.ic_twotone_visibility_24dp)
            eye.setOnClickListener {
                libLayout.setHidden(token, !libLayout.hidden.contains(token))
                notifyDataSetChanged()
            }
            more.setOnClickListener { v -> showTokenMenu(v, token, isHeader) }
            return row
        }
    }

    private fun showTokenMenu(anchor: View, token: String, isHeader: Boolean) {
        val menu = PopupMenu(requireContext(), anchor)
        if (isHeader) {
            menu.menu.add(0, 1, 0, R.string.effect_group_rename)
            menu.menu.add(0, 2, 1, R.string.effect_group_delete)
        } else {
            menu.menu.add(0, 3, 0, R.string.filelib_move_to_group)
        }
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> requireContext().showInputAlert(
                    layoutInflater, R.string.effect_group_rename, R.string.effect_group_rename,
                    libLayout.headerName(token), false, null
                ) { name ->
                    if (!name.isNullOrBlank()) { libLayout.renameGroup(token, name.trim()); refreshEditList() }
                }
                2 -> { libLayout.removeGroup(token); refreshEditList() }
                3 -> {
                    val groups = libLayout.tokens.filter { libLayout.isHeader(it) }
                    val labels = (listOf(getString(R.string.filelib_no_group)) +
                        groups.map { libLayout.headerName(it) }).toTypedArray()
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.filelib_move_to_group)
                        .setItems(labels) { _, which ->
                            libLayout.assignToGroup(token, if (which == 0) null else groups[which - 1])
                            refreshEditList()
                        }
                        .show()
                }
            }
            true
        }
        menu.show()
    }

    // ------------------------------ downloading -----------------------------

    /** "Download more...": sources, GitHub search, file picker and downloads. */
    private fun showDownloadSources() {
        val flow = downloadFlow ?: LibraryDownloadFlow(
            this, fileLibPreference.isVdc(), { fileLibPreference.directory }, { refresh() }
        ).also { downloadFlow = it }
        flow.showSources()
    }

    data class Entry(val name: CharSequence, val value: CharSequence, val isHeader: Boolean = false) {
        override fun toString() = name.toString()
    }

    private inner class ListItemAdapter(
        context: Context, resource: Int, textViewResourceId: Int, val allItems: Array<Entry>,
        val allowFilter: Boolean = false, val onFiltered: () -> Unit
    ) : ArrayAdapter<Entry>(context, resource, textViewResourceId, allItems), Filterable {
        private var items: Array<Entry> = allItems

        fun indexOf(value: String): Int {
            return items.map { it.value }.indexOf(value)
        }
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int = if (items[position].isHeader) 1 else 0
        override fun areAllItemsEnabled(): Boolean = false
        override fun isEnabled(position: Int): Boolean = !items[position].isHeader

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            if (items[position].isHeader) {
                val header = convertView
                    ?: layoutInflater.inflate(R.layout.item_filelib_header, parent, false)
                header.findViewById<TextView>(R.id.header_text).text = items[position].name
                return header
            }
            val view = if (convertView?.findViewById<TextView>(R.id.header_text) == null)
                super.getView(position, convertView, parent)
            else super.getView(position, null, parent)
            if (multiMode) {
                val badge = view.findViewById<TextView>(R.id.slot_badge)
                val slot = LiveprogSlots.slotNumberOf(context, items[position].value.toString())
                if (badge != null) {
                    badge.text = slot?.toString() ?: ""
                    badge.setBackgroundResource(
                        if (slot != null) R.drawable.bg_slot_badge
                        else R.drawable.bg_slot_badge_empty
                    )
                }
            }
            return view
        }

        override fun hasStableIds(): Boolean = true
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Entry = items[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getFilter(): Filter {
            return object : Filter() {
                @Suppress("UNCHECKED_CAST")
                override fun publishResults(charSequence: CharSequence?, filterResults: FilterResults) {
                    items = filterResults.values as Array<Entry>
                    notifyDataSetChanged()
                    onFiltered.invoke()
                }

                override fun performFiltering(charSequence: CharSequence?): FilterResults {
                    if(!allowFilter)
                        return FilterResults().apply { values = allItems }

                    val query = charSequence?.toString()?.split(";")
                    return FilterResults().apply {
                        values = if (query.isNullOrEmpty())
                            allItems
                        else
                            allItems.filter { query.contains(it.name) }.toTypedArray()
                    }
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Preference?> findPreference(key: CharSequence): T? {
        return if(key == arguments?.getString(BUNDLE_KEY))
            fileLibPreference as? T
        else
            null
    }

    private class ScriptTags(val stamp: Pair<Long, Long>, val fileName: String?, val tags: List<String>)

    companion object {
        private const val BUNDLE_KEY = "key"

        private val scriptTagCache = java.util.concurrent.ConcurrentHashMap<String, ScriptTags>()

        fun newInstance(key: String): FileLibraryDialogFragment {
            val fragment = FileLibraryDialogFragment()

            val args = Bundle()
            args.putString(BUNDLE_KEY, key)
            fragment.arguments = args
            return fragment
        }
    }
}
