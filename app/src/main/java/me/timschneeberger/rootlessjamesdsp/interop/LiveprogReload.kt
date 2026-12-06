package me.timschneeberger.rootlessjamesdsp.interop

import android.content.Context
import android.content.Intent
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import java.io.File

/**
 * Which Liveprog slots a "script changed" notice concerns.
 *
 * Recompiling a script resets its state and takes the effect lock, so a
 * parameter tweak on one script should not restart the other three. The
 * notice names the file that changed; the slots that run that file are sent
 * again, and when the file is not named, or no slot runs it, all four are.
 */
object LiveprogReload {
    private val slots = listOf(
        Constants.PREF_LIVEPROG to R.string.key_liveprog_file,
        Constants.PREF_LIVEPROG2 to R.string.key_liveprog2_file,
        Constants.PREF_LIVEPROG3 to R.string.key_liveprog3_file,
        Constants.PREF_LIVEPROG4 to R.string.key_liveprog4_file,
    )

    /** The notice a screen sends after it changed [file]. */
    fun intent(file: String?): Intent =
        Intent(Constants.ACTION_SERVICE_RELOAD_LIVEPROG).apply {
            if (file != null) putExtra(Constants.EXTRA_LIVEPROG_FILE, file)
        }

    fun namespaces(context: Context, file: String?, keyName: (Int) -> String): Array<String> {
        if (file == null) return slots.map { it.first }.toTypedArray()
        val running = slots.map { (ns, key) ->
            val value = PreferenceCache.getPreferences(context, ns).getString(keyName(key), "") ?: ""
            ns to if (value.isBlank()) "" else FileLibraryPreference.createFullPathCompat(context, value)
        }
        return pick(file, running)
    }

    /** [running] is each slot's namespace with the full path of the script it holds. */
    internal fun pick(file: String?, running: List<Pair<String, String>>): Array<String> {
        val all = slots.map { it.first }.toTypedArray()
        if (file == null) return all
        val wanted = normal(file)
        val matches = running.filter { it.second.isNotEmpty() && normal(it.second) == wanted }
        return if (matches.isEmpty()) all else matches.map { it.first }.toTypedArray()
    }

    private fun normal(path: String) = File(path).absoluteFile.normalize().path
}
