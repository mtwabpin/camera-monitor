package dev.mtwabpin.cameramonitor.picture

import android.view.Surface
import dev.mtwabpin.cameramonitor.ptp.EventLog
import dev.mtwabpin.cameramonitor.ptp.FrameMailbox
import kotlinx.coroutines.flow.StateFlow

/** Numbers of the last second. Zero sizes mean that no picture has arrived yet. */
data class PictureStats(
    val width: Int = 0,
    val height: Int = 0,
    val picturesPerSecond: Float = 0f,

    /** Pictures replaced by a newer one before they were drawn, since the start. */
    val skipped: Long = 0,

    /** Damaged JPEGs since the start. */
    val broken: Long = 0,

    /** Median time from the last byte of a picture until it was handed to the screen. */
    val drawMillis: Float = 0f,

    /** System.nanoTime() of the newest picture, 0 before the first. */
    val lastArrivalNanos: Long = 0,
)

/**
 * Takes the newest picture from [mailbox], decodes it and draws it with OpenGL ES on the screen and, while recording, on the encoder's surface.
 * Own thread; all functions can be called from any thread.
 */
class LivePicture(private val mailbox: FrameMailbox, private val log: EventLog) : AutoCloseable {
    val stats: StateFlow<PictureStats> get() = TODO()

    /** The screen's surface, or null. When this returns, the old surface isn't used any more. Letterboxes the picture. */
    fun setScreen(surface: Surface?, width: Int = 0, height: Int = 0): Unit = TODO()

    /**
     * From now on also draws every picture on [surface], which is [width] x [height], with [presentationNanos] (arrival time in, time in the
     * file out) as its time stamp; null from it leaves the picture out. A picture of another shape is letterboxed.
     */
    fun startEncoder(surface: Surface, width: Int, height: Int, presentationNanos: (Long) -> Long?): Unit = TODO()

    /** When this returns, the encoder's surface isn't used any more. */
    fun stopEncoder(): Unit = TODO()

    /** Shows black until the next picture. */
    fun clear(): Unit = TODO()

    override fun close(): Unit = TODO()
}
