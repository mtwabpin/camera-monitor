package dev.mtwabpin.cameramonitor.ptp

import java.io.IOException

/** What went wrong with the camera, sorted by what the owner can do about it. */
sealed class CameraException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    /** Cable out, camera off or asleep. */
    class Gone(cause: Throwable? = null) : CameraException("the camera is gone", cause)

    /** Connected, but silent. */
    class NoAnswer(val operation: Int, cause: Throwable? = null) : CameraException("no answer to %04x".format(operation), cause)

    /** The camera answered with an error code, for example because it isn't in PC Remote mode. */
    class Refused(val operation: Int, val response: Int) : CameraException("%04x answered %04x".format(operation, response))

    /** The answer makes no sense. */
    class BadAnswer(message: String) : CameraException(message)
}

enum class LiveResult {
    /** The frame holds a picture that is different from the one before. */
    NEW,

    /** The camera sent the same picture again. */
    REPEATED,

    /** The camera has no new picture yet (0x200f). */
    TOO_EARLY,

    /** The answer held no usable JPEG. */
    BROKEN,
}

/** A Sony camera in PC Remote mode. All calls block and belong on one thread. */
class SonyCamera(
    private val transport: PtpTransport,
    private val log: EventLog,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    /** The start sequence of tools/lv.c. Afterwards [nextPicture] works. */
    @Throws(CameraException::class)
    fun connect(): Unit = TODO()

    /** All properties (0x9209). */
    @Throws(CameraException::class)
    fun properties(): List<SonyProperty> = TODO()

    /** Asks once for the live picture and puts it into [into]. */
    @Throws(CameraException::class)
    fun nextPicture(into: JpegFrame): LiveResult = TODO()

    /** Closes the session when the camera still answers, and the transport. Never throws. */
    override fun close(): Unit = TODO()
}

/** Asks for pictures at the camera's pace and publishes each new one. */
class LivePictureLoop(
    private val camera: SonyCamera,
    private val mailbox: FrameMailbox,
    private val log: EventLog,
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
) {
    /** Runs until [isActive] says no. Broken pictures are counted and skipped. */
    @Throws(CameraException::class)
    fun run(isActive: () -> Boolean): Unit = TODO()
}

/** One property as the camera reports it. [current] and the values in [allowed] are the raw numbers. */
data class SonyProperty(
    val code: Int,
    val dataType: Int,
    val writable: Boolean,
    val enabled: Boolean,
    val current: Long,
    val allowed: Allowed,
) {
    sealed interface Allowed {
        data object Anything : Allowed
        data class Range(val min: Long, val max: Long, val step: Long) : Allowed
        data class Choices(val values: List<Long>) : Allowed
    }
}
