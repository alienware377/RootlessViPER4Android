package me.timschneeberger.rootlessjamesdsp.utils

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption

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
 * The same goes for two outputs of a kind connected at once (buds and a car,
 * say): older versions saved them under the first one listed, while the one
 * playing now gets its own profile. That one starts from the first one's
 * settings, as long as it has none of its own.
 *
 * This only applies to settings an older version saved. On the first start
 * of this version it is settled whether "Unknown" holds any, or was the
 * output playing (older versions only saved an output's settings when
 * leaving it), and which other outputs have settings; on a fresh install
 * there are none, and nothing is ever carried. Each output is handled once.
 * All of it is kept in a file next to the profiles, so backups carry it
 * with them and a restore that replaces the profiles replaces it too.
 * Nothing here touches Android, so the rules can be tested on their own.
 */
object ProfileCarryOver {
    const val FILE_STATE = "carried_over.json"

    /**
     * [open] says whether "Unknown" held settings from an older version when
     * this one first started; null until that is looked at. [older] lists the
     * other outputs that had settings then, and [done] the outputs already
     * handled.
     */
    @Serializable
    data class State(
        val open: Boolean? = null,
        val done: Set<String> = emptySet(),
        val older: Set<String> = emptySet(),
    )

    sealed interface Step {
        /** Nothing to do and nothing to remember */
        object None : Step
        /** Nothing to carry, but the output is handled from now on */
        object MarkDone : Step
        data class Copy(val from: String) : Step
    }

    /** Where the profiles and their per-output choices are kept */
    interface Store {
        fun readState(): String?
        fun writeState(json: String)
        /** Anything saved for this output: settings, a processing choice or a linked preset */
        fun hasData(id: String): Boolean
        /** The outputs with settings saved */
        fun savedIds(): Set<String>
        /** The output whose settings are playing, as saved next to the profiles */
        fun activeId(): String?
        /** Give [to] the settings, processing choice and linked preset of [from] */
        fun copy(from: String, to: ProfileManager.Profile)
    }

    private val sharedId = RoutingObserver.DeviceGroup.OTHER.name.lowercase()

    /**
     * What to do for the output [newId] coming on. [legacyId] is the id older
     * versions gave it, and the two flags say whether anything is saved under
     * the new id and under the old one.
     *
     * The old one is only carried over when an older version saved it: the
     * shared "Unknown" profile when [State.open] says so, another output (the
     * first of two of a kind) when it is in [State.older]. It is copied, so
     * that output keeps its settings too.
     */
    fun decide(
        newId: String,
        legacyId: String?,
        state: State,
        newHasData: Boolean,
        legacyHasData: Boolean,
    ): Step = when {
        legacyId == null || legacyId == newId -> Step.None
        !savedByOlderVersion(legacyId, state) -> Step.None
        newId in state.done -> Step.None
        // Never overwrite what the output already has
        newHasData -> Step.MarkDone
        !legacyHasData -> Step.MarkDone
        else -> Step.Copy(legacyId)
    }

    private fun savedByOlderVersion(id: String, state: State): Boolean =
        if (id == sharedId) state.open == true else state.open != null && id in state.older

    /**
     * Settle [state] before any output comes on: [sharedHasData] says whether
     * "Unknown" holds anything at that point, or is the output playing, and
     * [saved] lists the outputs with settings then. Only an older version (or
     * a backup made by one) can have saved any of them.
     */
    fun settled(state: State?, sharedHasData: Boolean, saved: Set<String> = emptySet()): State =
        if (state?.open != null) state else State(sharedHasData, state?.done.orEmpty(), saved - sharedId)

    /**
     * A backup without this file was made before it existed, so the "Unknown"
     * it brings back is old again and has to be looked at anew. The outputs
     * already handled stay handled.
     */
    fun afterOldBackup(state: State?): State? = state?.copy(open = null, older = emptySet())

    /** The outputs processing is off for, once [to] has taken the choice of [from] */
    fun offAfterCopy(off: Set<String>, from: String, to: String): Set<String> =
        if (from in off) off + to else off

    /**
     * Null when nothing was saved. Unreadable text never lets anything be
     * copied, and neither does an empty file: one cut short while it was
     * written must not count as never looked at.
     */
    fun decodeState(json: String?): State? {
        if (json == null)
            return null
        if (json.isBlank())
            return State(open = false)
        return try {
            Json.decodeFromString<State>(json).let { it.copy(done = it.done.filter(String::isNotBlank).toSet()) }
        } catch (ex: Exception) {
            Timber.w(ex, "Unreadable list of carried over profiles")
            State(open = false)
        }
    }

    /** Sorted, so an unchanged state gives an unchanged backup */
    fun encodeState(state: State): String =
        Json.encodeToString(state.copy(
            done = state.done.sorted().toCollection(LinkedHashSet()),
            older = state.older.sorted().toCollection(LinkedHashSet()),
        ))

    /** What [file] holds: null when there is none, empty when it cannot be read */
    fun readStateFile(file: File): String? {
        if (!file.exists())
            return null
        return runCatching { file.readText() }.getOrDefault("")
    }

    /** Written next to [file] and moved over it, so it is never left half written */
    fun writeStateFile(file: File, json: String) {
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.writeText(json)
        try {
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (ex: AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Run once at start and after a restore, before any output comes on */
    fun settle(store: Store) {
        val old = decodeState(store.readState())
        if (old?.open != null)
            return
        val active = store.activeId()
        val state = settled(old, store.hasData(sharedId) || active == sharedId, store.savedIds() + listOfNotNull(active))
        Timber.d("Carry over from '$sharedId' is ${if (state.open == true) "open" else "closed"}, " +
            "from ${state.older.size} other outputs")
        store.writeState(encodeState(state))
    }

    /** Carry over to [profile] if it is due. The old profile is copied, never moved. */
    fun run(store: Store, profile: ProfileManager.Profile, legacyId: String?): Step {
        val state = decodeState(store.readState()) ?: State(open = false)
        val step = decide(
            profile.id, legacyId, state,
            newHasData = store.hasData(profile.id),
            legacyHasData = legacyId != null && store.hasData(legacyId)
        )
        if (step is Step.Copy) {
            Timber.i("Carrying '${step.from}' over to '${profile.id}'")
            store.copy(step.from, profile)
        }
        if (step != Step.None)
            store.writeState(encodeState(state.copy(done = state.done + profile.id)))
        return step
    }

    /** Per-output processing choices */
    interface Power {
        fun isOn(id: String): Boolean
        fun copyChoice(from: String, to: String)
    }

    /** Per-output linked presets */
    interface Links {
        fun isLinked(id: String): Boolean
        fun copyLink(from: String, to: String)
    }

    /** The profiles folder, with one folder per output */
    class Files(private val root: File, private val power: Power, private val links: Links) : Store {
        private val stateFile get() = File(root, FILE_STATE)

        override fun readState(): String? = readStateFile(stateFile)

        override fun writeState(json: String) {
            root.mkdirs()
            writeStateFile(stateFile, json)
        }

        override fun hasData(id: String): Boolean {
            val dir = File(root, id)
            return File(dir, ProfileManager.FILE_PROFILE).isFile ||
                File(dir, ProfileManager.FILE_PROFILE_PRESET).isFile ||
                !power.isOn(id) || links.isLinked(id)
        }

        override fun savedIds(): Set<String> =
            root.listFiles()
                ?.filter { dir ->
                    File(dir, ProfileManager.FILE_PROFILE).isFile || File(dir, ProfileManager.FILE_PROFILE_PRESET).isFile
                }
                ?.map { it.name }
                ?.toSet()
                .orEmpty()

        override fun activeId(): String? {
            val file = File(root, ProfileManager.FILE_PROFILE)
            return if (file.isFile) ProfileManager.Profile.from(file)?.id else null
        }

        override fun copy(from: String, to: ProfileManager.Profile) {
            val src = File(File(root, from), ProfileManager.FILE_PROFILE_PRESET)
            val destDir = File(root, to.id).apply { mkdirs() }
            if (src.isFile)
                src.copyTo(File(destDir, ProfileManager.FILE_PROFILE_PRESET), true)
            to.save(File(destDir, ProfileManager.FILE_PROFILE))
            power.copyChoice(from, to.id)
            links.copyLink(from, to.id)
        }
    }
}
