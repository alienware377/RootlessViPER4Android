package me.timschneeberger.rootlessjamesdsp.session.rootless

import android.content.*
import me.timschneeberger.rootlessjamesdsp.session.dump.DumpManager
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionInfoDump
import me.timschneeberger.rootlessjamesdsp.session.dump.data.ISessionPolicyInfoDump
import me.timschneeberger.rootlessjamesdsp.session.shared.BaseSessionManager


class RootlessSessionManager(context: Context) : BaseSessionManager(context)
{
    // Session database
    val sessionDatabase: RootlessSessionDatabase = RootlessSessionDatabase(context)
    // Session policy database
    val sessionPolicyDatabase: SessionRecordingPolicyManager = SessionRecordingPolicyManager(context)

    override fun destroy()
    {
        super.destroy()
        sessionDatabase.destroy()
        sessionPolicyDatabase.destroy()
    }

    override val wantsPolicyDump: Boolean
        get() = true

    override fun handlePolicyDump(policyDump: ISessionPolicyInfoDump?) {
        policyDump?.let { sessionPolicyDatabase.update(it) }
    }

    /**
     * Called on the main thread after each poll, once the policy and the
     * session dump have both been handled, with the sessions it read.
     */
    var onPollHandled: ((ISessionInfoDump?) -> Unit)? = null

    override fun handleSessionDump(sessionDump: ISessionInfoDump?) {
        sessionDump?.let { sessionDatabase.update(it) }
        onPollHandled?.invoke(sessionDump)
    }

    override fun onDumpMethodChange(method: DumpManager.Method) {
        sessionDatabase.clearSessions()
        sessionPolicyDatabase.clearSessions()
        super.onDumpMethodChange(method)
    }
}