package dev.mtwabpin.cameramonitor.record

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.mtwabpin.cameramonitor.picture.LivePicture
import dev.mtwabpin.cameramonitor.ptp.EventLog
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
 * The file is playable up to about the last second even when the process is killed, for about the first hour (see openMuxer).
 */
class Recorder(private val context: Context, private val picture: LivePicture, private val log: EventLog) {
    private val currentState = MutableStateFlow<RecordingState>(RecordingState.Idle())
    val state: StateFlow<RecordingState> = currentState.asStateFlow()

    private val gallery = Gallery(context, log)

    /** Starting and stopping happen here, one after the other. */
    private val control = Executors.newSingleThreadExecutor { Thread(it, "Recorder") }
    private val lock = ReentrantLock()
    private val nowIdle = lock.newCondition()
    private var busy = false

    /** Only for the control thread. */
    private var session: Session? = null

    /** Returns at once; [state] tells how it went. Does nothing unless idle. */
    fun start(options: RecordingOptions) {
        lock.withLock {
            if (busy) return
            busy = true
        }
        control.execute { begin(options) }
    }

    /** Returns at once; the state goes to Saving and then to Idle. Does nothing unless recording. */
    fun stop() {
        control.execute { session?.let { end(it, null) } }
    }

    /** Waits until nothing is being written any more, at most [timeoutMillis]. For leaving the app. */
    fun awaitIdle(timeoutMillis: Long): Boolean = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (busy) {
            if (left <= 0) return false
            left = nowIdle.awaitNanos(left)
        }
        true
    }

    /** At app start: publishes files that a killed app left behind unfinished. Blocks; call it from a background thread. */
    fun recoverUnfinished() {
        try {
            gallery.recover()
        } catch (e: RuntimeException) { // no storage, or the gallery refuses
            log.line("recording: looking for unfinished ones: $e")
        }
    }

    private class Session(val uri: Uri, val output: ParcelFileDescriptor, val file: Mp4File, val times: PictureTimes) {
        var video: VideoEncoder? = null
        var sound: SoundRecorder? = null
    }

    /** From arrival times to times in the file. The first picture is at 0. */
    private class PictureTimes {
        /** Arrival of the first picture; null before it. */
        @Volatile var zero: Long? = null
            private set
        private var last = -1L

        /** For the drawing thread. */
        fun inFile(arrivalNanos: Long): Long {
            val start = zero ?: arrivalNanos.also { zero = it }
            last = maxOf(arrivalNanos - start, last + 100_000) // the file counts in 1/90000 s
            return last
        }
    }

    private fun becomeIdle(saved: SavedRecording?, problem: RecordingProblem?) {
        currentState.value = RecordingState.Idle(saved, problem)
        lock.withLock {
            busy = false
            nowIdle.signalAll()
        }
    }

    private fun begin(options: RecordingOptions) {
        val live = picture.stats.value
        if (live.width == 0 || live.height == 0) return becomeIdle(null, RecordingProblem.NO_PICTURE)
        val started = System.nanoTime()
        val session = try {
            openSession()
        } catch (e: Exception) { // IOException, or whatever the gallery's provider throws
            log.line("recording: no file: $e")
            return becomeIdle(null, if (isNoSpace(e)) RecordingProblem.NO_SPACE else RecordingProblem.WRITE_FAILED)
        }
        this.session = session
        try {
            val rate = if (live.picturesPerSecond > 0) live.picturesPerSecond.roundToInt().coerceIn(10, 60) else 30
            val video = VideoEncoder(live.width, live.height, rate, session.file, log) { endLater(session, RecordingProblem.NO_ENCODER) }
            session.video = video
            picture.startEncoder(video.surface, video.width, video.height, session.times::inFile)
        } catch (e: Exception) { // IOException, IllegalArgumentException, IllegalStateException, or from EGL
            log.line("recording: no encoder: $e")
            return end(session, RecordingProblem.NO_ENCODER)
        }
        if (options.sound) {
            session.sound = SoundRecorder.open(context, options.soundShiftMillis, session.times::zero, session.file, log) {
                control.execute { if (this.session === session) currentState.value = RecordingState.Recording(started, sound = false) }
            }
        }
        currentState.value = RecordingState.Recording(started, session.sound != null)
    }

    private fun openSession(): Session {
        val uri = gallery.create()
        var output: ParcelFileDescriptor? = null
        try {
            output = gallery.open(uri)
            if (output.spaceLeft() < LEAST_SPACE) throw IOException("No space left: ${output.spaceLeft()} bytes")
            var session: Session? = null
            // The callback only ever comes after a sample, so after this function.
            val file = Mp4File(output, log) { problem -> session?.let { endLater(it, problem) } }
            return Session(uri, output, file, PictureTimes()).also { session = it }
        } catch (e: Exception) {
            output?.close()
            discard(uri)
            throw e
        }
    }

    private fun endLater(session: Session, problem: RecordingProblem) = control.execute { if (this.session === session) end(session, problem) }

    /** Ends everything in order; each step has a time limit, so that a hanging part doesn't take the others with it. */
    private fun end(session: Session, problem: RecordingProblem?) {
        currentState.value = RecordingState.Saving
        picture.stopEncoder()
        val now = System.nanoTime()
        session.sound?.endAt(now)
        session.video?.finish(3_000)
        session.sound?.finish(3_000)
        // The last picture stays until the moment of the stop, like the sound.
        val length = session.times.zero?.let { now - it } ?: 0
        val written = session.file.finish(length / 1_000, 30_000)
        session.video?.release()
        var saved: SavedRecording? = null
        var trouble = problem
        try {
            saved = if (written) save(session, length / 1_000_000) else null
            if (saved == null && trouble == null) trouble = if (written) RecordingProblem.NO_PICTURE else RecordingProblem.WRITE_FAILED
        } catch (e: Exception) { // from the gallery's provider; recoverUnfinished tries again at the next start
            log.line("recording: not saved: $e")
            if (trouble == null) trouble = RecordingProblem.WRITE_FAILED
            gallery.done(session.uri)
        }
        this.session = null
        saved?.let { log.line("recording: saved ${it.durationMillis} ms, ${it.pictures} pictures, sound: ${it.sound}") }
        becomeIdle(saved, trouble)
    }

    /** Null when there is nothing in it worth keeping; then the entry is gone. */
    private fun save(session: Session, lengthMillis: Long): SavedRecording? {
        val file = session.file
        val content = session.output.use {
            when {
                file.pictures == 0L -> null
                file.isBroken -> {
                    mendMdat(it)
                    gallery.contentOf(it)
                }
                else -> Gallery.Content(lengthMillis, file.pictures, file.soundPieces > 0)
            }
        }
        if (content == null) {
            gallery.delete(session.uri)
            return null
        }
        return SavedRecording(session.uri, gallery.publish(session.uri), content.durationMillis, content.pictures, content.sound)
    }

    private fun discard(uri: Uri) = try {
        gallery.delete(uri)
    } catch (e: RuntimeException) {
        log.line("recording: the empty entry stays: $e")
        gallery.done(uri)
    }

    private companion object {
        /** About a minute. */
        const val LEAST_SPACE = 100L shl 20
    }
}
