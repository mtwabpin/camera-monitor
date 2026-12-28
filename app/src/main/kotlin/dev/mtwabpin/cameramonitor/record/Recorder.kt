package dev.mtwabpin.cameramonitor.record

import android.content.Context
import android.net.Uri
import dev.mtwabpin.cameramonitor.picture.LivePicture
import dev.mtwabpin.cameramonitor.ptp.EventLog
import kotlinx.coroutines.flow.StateFlow

data class RecordingOptions(
    /** False when the microphone wasn't allowed or isn't wanted. */
    val sound: Boolean,

    /** Moves the sound: positive is later, negative is earlier. */
    val soundShiftMillis: Int,
)

data class SavedRecording(val uri: Uri, val name: String, val durationMillis: Long, val pictures: Long, val sound: Boolean)

sealed interface RecordingState {
    data class Idle(val lastSaved: SavedRecording? = null, val problem: RecordingProblem? = null) : RecordingState

    /** [sound] is false when the microphone couldn't be opened; the picture is recorded anyway. */
    data class Recording(val startedNanos: Long, val sound: Boolean) : RecordingState
    data object Saving : RecordingState
}

enum class RecordingProblem { NO_PICTURE, NO_ENCODER, NO_SPACE, WRITE_FAILED }

/**
 * Records what [picture] draws to an MP4 in the gallery (Movies/Camera Monitor): H.264 with the real arrival times, AAC from the microphone.
 * The file is playable up to about the last second even when the process is killed.
 */
class Recorder(private val context: Context, private val picture: LivePicture, private val log: EventLog) {
    val state: StateFlow<RecordingState> get() = TODO()

    /** Returns at once; [state] tells how it went. Does nothing unless idle. */
    fun start(options: RecordingOptions): Unit = TODO()

    /** Returns at once; the state goes to Saving and then to Idle. Does nothing unless recording. */
    fun stop(): Unit = TODO()

    /** Waits until nothing is being written any more, at most [timeoutMillis]. For leaving the app. */
    fun awaitIdle(timeoutMillis: Long): Boolean = TODO()

    /** At app start: publishes files that a killed app left behind unfinished. Blocks; call it from a background thread. */
    fun recoverUnfinished(): Unit = TODO()
}
