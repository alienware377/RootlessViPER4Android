package me.timschneeberger.rootlessjamesdsp.utils

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber

/**
 * Settings saved under an output's old profile id, carried to its new one.
 *
 * Older versions filed some outputs under the shared "Unknown" profile: any
 * route of no known kind (Android Auto, for one), hearing aids and LE
 * broadcast. They now get a profile of their own, which would start blank.
 * The first time such an output comes on, it starts from what "Unknown" held
 * instead: its own settings, its processing choice and its linked preset.
 * "Unknown" itself stays, since several outputs may have shared it.
 *
 * This happens once per output. The ids already handled are kept in a file
 * next to the profiles, so backups carry it with them and a restore that
 * replaces the profiles replaces it too. Nothing here touches Android, so the
 * rules can be tested on their own.
 */
object ProfileCarryOver {
    const val FILE_DONE = "carried_over.json"

    sealed interface Step {
        /** Nothing to do and nothing to remember */
        object None : Step
        /** Nothing to carry, but the output is handled from now on */
        object MarkDone : Step
        data class Copy(val from: String) : Step
    }

    private val sharedId = RoutingObserver.DeviceGroup.OTHER.name.lowercase()

    /**
     * What to do for the output [newId] coming on. [legacyId] is the id older
     * versions gave it, [done] the outputs already handled, and the two flags
     * whether anything is saved under the new id and under the old one.
     *
     * Only the shared "Unknown" profile is carried over. When an older version
     * picked another real output instead (two of a kind connected), that one's
     * settings stay its own.
     */
    fun decide(
        newId: String,
        legacyId: String?,
        done: Set<String>,
        newHasData: Boolean,
        legacyHasData: Boolean,
    ): Step = when {
        legacyId == null || legacyId == newId || legacyId != sharedId -> Step.None
        newId in done -> Step.None
        // Never overwrite what the output already has
        newHasData -> Step.MarkDone
        !legacyHasData -> Step.MarkDone
        else -> Step.Copy(legacyId)
    }

    /** The outputs processing is off for, once [to] has taken the choice of [from] */
    fun offAfterCopy(off: Set<String>, from: String, to: String): Set<String> =
        if (from in off) off + to else off

    fun decodeDone(json: String?): Set<String> {
        if (json.isNullOrBlank())
            return emptySet()
        return try {
            Json.decodeFromString<List<String>>(json).filter { it.isNotBlank() }.toSet()
        } catch (ex: Exception) {
            Timber.w(ex, "Unreadable list of carried over profiles")
            emptySet()
        }
    }

    /** Sorted, so an unchanged list gives an unchanged backup */
    fun encodeDone(done: Set<String>): String = Json.encodeToString(done.sorted())
}
