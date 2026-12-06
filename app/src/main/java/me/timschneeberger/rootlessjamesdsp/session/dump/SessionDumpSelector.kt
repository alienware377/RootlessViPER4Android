package me.timschneeberger.rootlessjamesdsp.session.dump

import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionPolicyInfoDump
import timber.log.Timber

/** What one poll read: the sessions, and the capture allowlist log when it was asked for. */
class SessionDumps(val sessions: ISessionInfoDump?, val policy: ISessionPolicyInfoDump?)

/**
 * Picks the session dump: the preferred method first, the others when it finds nothing.
 *
 * Only the audio policy dump carries the capture allowlist log. When the policy service is read
 * on the way (as the preferred method or as a fallback), that same dump serves as the log, so a
 * poll never reads it twice.
 */
internal object SessionDumpSelector {

    fun select(
        order: List<DumpManager.Method>,
        active: DumpManager.Method,
        allowFallback: Boolean,
        wantPolicy: Boolean,
        dump: (DumpManager.Method) -> ISessionInfoDump?,
    ): SessionDumps {
        var policy: ISessionPolicyInfoDump? = null
        fun read(method: DumpManager.Method): ISessionInfoDump? {
            val result = dump(method)
            if (method == DumpManager.Method.AudioPolicyService)
                policy = result as? ISessionPolicyInfoDump
            return result
        }

        val sessions = pick(order, active, allowFallback, ::read)

        if (!wantPolicy) return SessionDumps(sessions, null)

        // The sessions themselves may be the policy dump; otherwise the policy service was
        // either read during the fallback or has not been read at all yet.
        var log = (sessions as? ISessionPolicyInfoDump) ?: policy
        if (log == null) {
            // Only AudioPolicyService contains this data
            log = try {
                dump(DumpManager.Method.AudioPolicyService) as? ISessionPolicyInfoDump
            } catch (ex: Exception) {
                Timber.e("Exception raised while dumping allowlist info using method ${DumpManager.Method.AudioPolicyService.name}")
                Timber.e(ex)
                null
            }
        }
        return SessionDumps(sessions, log)
    }

    private fun pick(
        order: List<DumpManager.Method>,
        active: DumpManager.Method,
        allowFallback: Boolean,
        read: (DumpManager.Method) -> ISessionInfoDump?,
    ): ISessionInfoDump? {
        var dump: ISessionInfoDump? = null
        try {
            dump = read(active)
        } catch (ex: Exception) {
            Timber.e("Exception raised while dumping session info using method ${active.name} (id ${active})")
            Timber.e(ex)
        }

        if (!allowFallback || (dump != null && dump.sessions.isNotEmpty()))
            return dump

        order.forEach { method ->
            Timber.d("Falling back to method: ${method.name}")

            if (method != active)
                dump = read(method)
            if (dump != null && dump!!.sessions.isNotEmpty())
                return dump
        }

        Timber.e("Failed to find session info using any method")
        return null
    }
}
