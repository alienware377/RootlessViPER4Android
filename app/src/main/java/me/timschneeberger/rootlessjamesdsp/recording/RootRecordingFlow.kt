package me.timschneeberger.rootlessjamesdsp.recording

/** What a tap on "Record processed audio" does in the rooted app. */
internal object RootRecordingFlow {
    enum class Step {
        /** A recording is going: end it. */
        STOP,
        /** The last one is still being set up or closed; a second request would only start a second prompt. */
        WAIT,
        /** Nothing is being changed by the effect, so there is nothing to record. */
        NEEDS_PROCESSING,
        ASK_MICROPHONE,
        ASK_PROJECTION,
    }

    fun next(recording: Boolean, serviceBusy: Boolean, processing: Boolean, hasMicrophone: Boolean) = when {
        recording -> Step.STOP
        serviceBusy -> Step.WAIT
        !processing -> Step.NEEDS_PROCESSING
        !hasMicrophone -> Step.ASK_MICROPHONE
        else -> Step.ASK_PROJECTION
    }
}
