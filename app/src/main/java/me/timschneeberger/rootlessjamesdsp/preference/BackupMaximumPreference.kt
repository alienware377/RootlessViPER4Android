package me.timschneeberger.rootlessjamesdsp.preference

import android.content.Context
import android.content.res.TypedArray
import android.text.InputType
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.databinding.DialogTextinputBinding

/**
 * How many automatic backups to keep: a slider from 1 to 100 with "unlimited"
 * past the end, and any whole number by tapping the value.
 *
 * Stored as a string, like the list it replaced, so existing choices still
 * read the same; "0" means unlimited.
 */
class BackupMaximumPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : Preference(context, attrs) {

    private var count = DEFAULT

    init {
        layoutResource = R.layout.preference_materialslider
    }

    override fun onGetDefaultValue(a: TypedArray, index: Int): Any = a.getString(index) ?: DEFAULT.toString()

    override fun onSetInitialValue(defaultValue: Any?) {
        count = parse(getPersistedString(defaultValue as? String ?: DEFAULT.toString()))
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val slider = holder.findViewById(R.id.seekbar) as Slider
        val label = holder.findViewById(R.id.seekbar_value) as TextView
        label.visibility = View.VISIBLE
        label.text = describe(count)

        slider.clearOnChangeListeners()
        slider.clearOnSliderTouchListeners()
        slider.valueFrom = 1f
        slider.valueTo = UNLIMITED_STOP.toFloat()
        slider.stepSize = 1f
        // A hundred tick marks would only blur into a line
        slider.isTickVisible = false
        slider.value = sliderPosition(count).toFloat()
        slider.setLabelFormatter { describe(fromSlider(it.toInt())) }
        slider.isEnabled = isEnabled
        slider.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            label.text = describe(fromSlider(value.toInt()))
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                save(fromSlider(slider.value.toInt()))
            }
        })

        setOnPreferenceClickListener {
            askForNumber()
            true
        }
    }

    /** Picks up a value written elsewhere, such as by a restore. */
    fun reload() {
        val stored = parse(getPersistedString(count.toString()))
        if (stored != count) {
            count = stored
            notifyChanged()
        }
    }

    private fun askForNumber() {
        val content = DialogTextinputBinding.inflate(LayoutInflater.from(context))
        content.textInputLayout.hint = context.getString(R.string.backup_maximum_input_hint)
        content.text1.inputType = InputType.TYPE_CLASS_NUMBER
        content.text1.setText(count.toString())
        content.text1.setSelectAllOnFocus(true)
        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(content.root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                content.text1.text?.toString()?.trim()?.toIntOrNull()?.takeIf { it >= 0 }?.let { save(it) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        content.text1.requestFocus()
    }

    private fun save(value: Int) {
        if (!callChangeListener(value.toString())) {
            notifyChanged()
            return
        }
        count = value
        persistString(value.toString())
        notifyChanged()
    }

    private fun describe(value: Int): String =
        if (value <= 0) INFINITY else value.toString()

    companion object {
        private const val DEFAULT = 2
        private const val INFINITY = "∞"
        /** The slider's top stop, past 100, which stands for unlimited. */
        private const val UNLIMITED_STOP = 101

        fun parse(value: String?): Int = value?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: DEFAULT

        /** Where [count] sits on the slider: a typed number above 100 rests at 100. */
        fun sliderPosition(count: Int): Int = if (count <= 0) UNLIMITED_STOP else count.coerceIn(1, 100)

        fun fromSlider(position: Int): Int = if (position >= UNLIMITED_STOP) 0 else position.coerceIn(1, 100)
    }
}
