package me.timschneeberger.rootlessjamesdsp.recording

import android.content.Context
import android.content.Intent
import android.view.Menu
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.globalfx.GlobalMode
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.isRoot
import me.timschneeberger.rootlessjamesdsp.utils.isRootless

/** What the screens and the notification need to know about a recording, without loading the recorder. */
object RecordingState {
    /** True from the moment a recording has started until it has been stopped. */
    @Volatile var isActive = false

    /** Sent by the screens; the service listens. */
    const val ACTION_REQUEST_START = BuildConfig.APPLICATION_ID + ".action.recording.REQUEST_START"
    const val ACTION_REQUEST_STOP = BuildConfig.APPLICATION_ID + ".action.recording.REQUEST_STOP"

    /** Sent by the service whenever [isActive] changes. */
    const val ACTION_CHANGED = BuildConfig.APPLICATION_ID + ".action.recording.CHANGED"

    /** Intent action of the notification's Stop recording button. */
    const val ACTION_NOTIFICATION_STOP = BuildConfig.APPLICATION_ID + ".rootless.service.STOP_RECORDING"
}

/** The "Record processed audio" entry of the main screen's more menu. */
object RecordingMenu {
    /** Drops the entry where it cannot work, and names it for what a tap does now. */
    fun refresh(menu: Menu) {
        val item = menu.findItem(R.id.action_record_processed) ?: return
        // The rooted app records through screen capture, which starts at Android 10
        if (!isRootless() && !(isRoot() && SdkCheck.isQ)) {
            menu.removeItem(item.itemId)
            return
        }
        item.setTitle(
            if (RecordingState.isActive) R.string.action_stop_recording
            else R.string.action_record_processed
        )
    }

    /** [capturing]: the service that processes the audio in this app is running. */
    fun onClick(context: Context, capturing: Boolean) {
        when {
            RecordingState.isActive -> context.sendLocalBroadcast(Intent(RecordingState.ACTION_REQUEST_STOP))
            GlobalMode.isOn(context) -> context.toast(R.string.record_unavailable_global)
            !capturing -> context.toast(R.string.record_needs_processing)
            else -> context.sendLocalBroadcast(Intent(RecordingState.ACTION_REQUEST_START))
        }
    }
}
